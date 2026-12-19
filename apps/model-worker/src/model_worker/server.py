"""FastAPI app: WS /internal/v1/translate (stream-v1) and GET /healthz.

Signals, translated words, and audio bytes are never logged.
"""

from __future__ import annotations

import asyncio
import json
import logging
import time
import uuid
from contextlib import suppress

from fastapi import FastAPI, WebSocket, WebSocketDisconnect

from .config import Settings
from .stream_protocol import (
    StreamProtocolError,
    encode_tts_frame,
    parse_binary_chunk,
    parse_start_message,
)
from .streaming import (
    EslBundleStreamingModel,
    StreamingWordModel,
    StubStreamingModel,
    WordStabilizer,
    load_phrases,
)
from .tts import StubTtsSynthesizer, TtsSynthesizer

log = logging.getLogger("model_worker")


def _ms(since: float) -> int:
    return round((time.perf_counter() - since) * 1000)


def create_app(
    settings: Settings | None = None,
    tts: TtsSynthesizer | None = None,
    stream_model: StreamingWordModel | None = None,
) -> FastAPI:
    """Build the app. Pass tts/stream_model to override the ones chosen from settings (tests)."""
    settings = settings or Settings.from_env()
    if stream_model is None:
        phrases = load_phrases(settings.phrases_path)
        stream_model = (
            EslBundleStreamingModel(settings.model_bundle_path, phrases)
            if settings.model_bundle_path
            else StubStreamingModel(phrases, settings.stub_translate_delay_ms)
        )
    tts = tts or StubTtsSynthesizer(settings.stub_tts_first_chunk_delay_ms)

    app = FastAPI(title="Sawt model worker", docs_url=None, redoc_url=None, openapi_url=None)

    @app.get("/healthz")
    async def healthz() -> dict:
        return {
            "status": "ok",
            "modelVersion": stream_model.model_version,
            "ttsEngine": tts.engine,
        }

    @app.websocket("/internal/v1/translate")
    async def stream_translate(ws: WebSocket) -> None:
        await ws.accept()
        request_id = ws.headers.get("x-request-id", "-")
        session_id = f"sess-{uuid.uuid4().hex[:12]}"
        started_at = time.perf_counter()
        close_reason = "client_close"

        # 1. Handshake
        try:
            raw_start = await asyncio.wait_for(ws.receive_text(), timeout=10.0)
            spec = parse_start_message(raw_start)
        except TimeoutError:
            await ws.send_json({"type": "error", "code": "SESSION_TIMEOUT",
                                "message": "Timed out waiting for start handshake.", "requestId": request_id})
            await ws.close(code=1008)
            return
        except WebSocketDisconnect:
            return
        except StreamProtocolError as e:
            await ws.send_json({"type": "error", "code": "INVALID_FRAME",
                                "message": str(e), "requestId": request_id})
            await ws.close(code=1008)
            return

        ok, reason = stream_model.accepts(spec)
        if not ok:
            await ws.send_json({"type": "error", "code": "UNSUPPORTED_STREAM_SPEC",
                                "message": reason or "Unsupported stream spec.", "requestId": request_id})
            await ws.close(code=1008)
            return

        state = stream_model.create_session_state(spec)
        stabilizer = WordStabilizer()
        has_new_data = asyncio.Event()
        stop_event = asyncio.Event()
        tts_tasks: set[asyncio.Task[None]] = set()
        send_lock = asyncio.Lock()
        infer_times_ms: list[int] = []
        words_finalized = 0

        async def send_json_safe(payload: dict) -> None:
            async with send_lock:
                await ws.send_json(payload)

        async def send_bytes_safe(payload: bytes) -> None:
            async with send_lock:
                await ws.send_bytes(payload)

        async def run_tts(word_id: int, text: str) -> None:
            seq = 0
            try:
                async for pcm in tts.synthesize(text):
                    await send_bytes_safe(encode_tts_frame(word_id, seq, pcm))
                    seq += 1
                await send_json_safe({"type": "tts_done", "wordId": word_id, "chunkCount": seq})
            except Exception as e:
                log.error("stream tts failed request_id=%s session=%s error=%s",
                          request_id, session_id, type(e).__name__)
                with suppress(Exception):
                    await send_json_safe({"type": "error", "code": "TTS_FAILED",
                                          "message": "Speech synthesis failed.", "requestId": request_id})

        await send_json_safe({
            "type": "ready",
            "sessionId": session_id,
            "modelVersion": stream_model.model_version,
            "chunkTargetMs": 100,
            "ttsAudio": tts.audio_format.to_json() if spec.tts else None,
        })

        async def inference_loop() -> None:
            nonlocal words_finalized
            while not stop_event.is_set():
                await has_new_data.wait()
                has_new_data.clear()
                if stop_event.is_set():
                    break
                t0 = time.perf_counter()
                try:
                    pred = await asyncio.to_thread(stream_model.infer_step, state)
                except Exception as e:
                    log.error("stream infer failed request_id=%s session=%s error=%s",
                              request_id, session_id, type(e).__name__)
                    with suppress(Exception):
                        await send_json_safe({"type": "error", "code": "INFERENCE_FAILED",
                                              "message": "Streaming model failed.", "requestId": request_id})
                    continue
                infer_times_ms.append(_ms(t0))
                ev = stabilizer.update(pred)
                if ev is None:
                    continue
                await send_json_safe({
                    "type": ev.event_type,
                    "wordId": ev.word_id,
                    "word": ev.word,
                    "gloss": ev.gloss,
                    "confidence": ev.confidence,
                    "seq": state.last_seq,
                })
                if ev.event_type == "final":
                    words_finalized += 1
                    if spec.tts:
                        task = asyncio.create_task(run_tts(ev.word_id, ev.word))
                        tts_tasks.add(task)
                        task.add_done_callback(tts_tasks.discard)

        infer_task = asyncio.create_task(inference_loop())
        try:
            while True:
                msg = await asyncio.wait_for(ws.receive(), timeout=30.0)
                if msg["type"] == "websocket.disconnect":
                    break
                if msg.get("text") is not None:
                    try:
                        ctrl = json.loads(msg["text"])
                    except ValueError:
                        await send_json_safe({
                            "type": "error",
                            "code": "INVALID_FRAME",
                            "message": "Invalid JSON control frame.",
                            "requestId": request_id,
                        })
                        continue
                    if ctrl.get("type") == "end":
                        with suppress(Exception):
                            await send_json_safe({"type": "ended", "wordsFinalized": words_finalized})
                        break
                    continue
                raw = msg.get("bytes")
                if raw is None:
                    continue
                try:
                    chunk = parse_binary_chunk(raw, spec)
                except StreamProtocolError as e:
                    await send_json_safe({"type": "error", "code": "INVALID_FRAME",
                                          "message": str(e), "requestId": request_id})
                    continue
                if state.last_seq >= 0 and chunk.seq > state.last_seq + 1:
                    state.dropped_chunks += chunk.seq - state.last_seq - 1
                state.last_seq = max(state.last_seq, chunk.seq)
                state.chunks_received += 1
                state.semg.append(chunk.semg)
                state.imu.append(chunk.imu)
                has_new_data.set()
        except TimeoutError:
            close_reason = "idle_timeout"
            with suppress(Exception):
                await send_json_safe({"type": "error", "code": "SESSION_TIMEOUT",
                                      "message": "Stream idle timeout.", "requestId": request_id})
                await ws.close(code=1000)
        except WebSocketDisconnect:
            close_reason = "client_disconnect"
        finally:
            stop_event.set()
            has_new_data.set()
            infer_task.cancel()
            for task in list(tts_tasks):
                task.cancel()
            with suppress(asyncio.CancelledError):
                await infer_task
            for task in list(tts_tasks):
                with suppress(asyncio.CancelledError):
                    await task
            duration_ms = _ms(started_at)
            p50 = sorted(infer_times_ms)[len(infer_times_ms) // 2] if infer_times_ms else 0
            p95 = sorted(infer_times_ms)[int(len(infer_times_ms) * 0.95)] if infer_times_ms else 0
            log.info(
                "stream closed request_id=%s session=%s reason=%s duration_ms=%d chunks=%d "
                "dropped=%d words=%d p50_ms=%d p95_ms=%d",
                request_id, session_id, close_reason, duration_ms,
                state.chunks_received, state.dropped_chunks, words_finalized, p50, p95,
            )

    return app
