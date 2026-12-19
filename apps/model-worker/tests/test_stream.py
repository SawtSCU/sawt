import json
import time

import numpy as np
from fastapi.testclient import TestClient

from model_worker.config import Settings
from model_worker.server import create_app
from model_worker.stream_protocol import (
    HEADER_STRUCT,
    TTS_HEADER_STRUCT,
    encode_binary_chunk,
)
from model_worker.streaming import (
    RingBuffer2D,
    StepPrediction,
    StubStreamingModel,
    WordStabilizer,
)

PHRASES = {"WAVE": "أهلاً", "FIST": "استنى لحظة"}
START_MSG = json.dumps({
    "type": "start",
    "protocol": "stream-v1",
    "semg": {"hz": 500, "channels": 8, "dtype": "f16"},
    "imu": {"hz": 50, "channels": 15, "dtype": "f16"},
    "tts": False,
})


def _chunk(seq: int, t_ms: int, semg_n: int = 50, imu_n: int = 5, imu_ch: int = 15) -> bytes:
    semg = np.zeros((semg_n, 8), dtype=np.float32)
    imu = np.zeros((imu_n, imu_ch), dtype=np.float32)
    return encode_binary_chunk(seq, t_ms, semg, imu)


def test_ring_buffer_wraps_and_preserves_order():
    buf = RingBuffer2D(capacity=5, channels=2)
    buf.append(np.array([[1, 1], [2, 2], [3, 3]], dtype=np.float32))
    buf.append(np.array([[4, 4], [5, 5], [6, 6], [7, 7]], dtype=np.float32))
    snap = buf.snapshot()
    assert snap.shape == (5, 2)
    assert snap[:, 0].tolist() == [3, 4, 5, 6, 7]
    assert buf.total_rows == 7


def test_stabilizer_emits_partial_then_final_and_deduplicates():
    s = WordStabilizer(min_partial_conf=0.55, min_final_conf=0.85, confirm_hops=2, cooldown_s=0.5)
    e1 = s.update(StepPrediction("WAVE", "أهلاً", 0.72), now=0.0)
    assert e1 is not None and e1.event_type == "partial" and e1.word == "أهلاً"

    e2 = s.update(StepPrediction("WAVE", "أهلاً", 0.91), now=0.1)
    assert e2 is not None and e2.event_type == "final" and e2.word_id == 1

    # Duplicate suppressed while holding same sign
    assert s.update(StepPrediction("WAVE", "أهلاً", 0.95), now=0.2) is None
    assert s.update(StepPrediction("WAVE", "أهلاً", 0.95), now=1.0) is None

    # Rest resets state so next sign commits as word_id 2
    assert s.update(StepPrediction("REST", None, 0.99), now=1.1) is None
    e3 = s.update(StepPrediction("WAVE", "أهلاً", 0.90), now=1.2)
    e4 = s.update(StepPrediction("WAVE", "أهلاً", 0.92), now=1.3)
    assert e3 is not None and e3.event_type == "partial"
    assert e4 is not None and e4.event_type == "final" and e4.word_id == 2


def test_ws_rejects_bad_handshake():
    app = create_app(Settings(), stream_model=StubStreamingModel(PHRASES))
    with TestClient(app) as client, client.websocket_connect("/internal/v1/translate") as ws:
        ws.send_text(json.dumps({"type": "wrong"}))
        err = ws.receive_json()
        assert err["type"] == "error"
        assert err["code"] == "INVALID_FRAME"


def test_ws_streams_partial_and_final_words():
    app = create_app(Settings(), stream_model=StubStreamingModel(PHRASES))
    with TestClient(app) as client, client.websocket_connect("/internal/v1/translate") as ws:
        ws.send_text(START_MSG)
        ready = ws.receive_json()
        assert ready["type"] == "ready"
        assert ready["modelVersion"] == "stub-stream"
        assert ready["ttsAudio"] is None

        events = []
        for seq in range(4):
            ws.send_bytes(_chunk(seq, seq * 100))
            time.sleep(0.02)
        ws.send_text(json.dumps({"type": "end"}))
        while True:
            ev = ws.receive_json()
            events.append(ev)
            if ev["type"] == "ended":
                break
        types = [e["type"] for e in events]
        assert "partial" in types
        assert "final" in types
        final = next(e for e in events if e["type"] == "final")
        assert final["word"] == PHRASES["WAVE"]
        assert final["gloss"] == "WAVE"


def test_ws_rejects_nan_binary_chunk():
    app = create_app(Settings(), stream_model=StubStreamingModel(PHRASES))
    with TestClient(app) as client, client.websocket_connect("/internal/v1/translate") as ws:
        ws.send_text(START_MSG)
        assert ws.receive_json()["type"] == "ready"

        bad_semg = np.full((50, 8), np.nan, dtype="<f2")
        bad_imu = np.zeros((5, 15), dtype="<f2")
        raw = HEADER_STRUCT.pack(0, 0, 50, 5) + bad_semg.tobytes() + bad_imu.tobytes()
        ws.send_bytes(raw)
        err = ws.receive_json()
        assert err["type"] == "error"
        assert err["code"] == "INVALID_FRAME"
        ws.send_text(json.dumps({"type": "end"}))


def test_ws_optional_tts_streams_binary_pcm():
    app = create_app(Settings(), stream_model=StubStreamingModel(PHRASES))
    start_tts = json.dumps({
        "type": "start",
        "protocol": "stream-v1",
        "semg": {"hz": 500, "channels": 8, "dtype": "f16"},
        "imu": {"hz": 50, "channels": 15, "dtype": "f16"},
        "tts": True,
    })
    with TestClient(app) as client, client.websocket_connect("/internal/v1/translate") as ws:
        ws.send_text(start_tts)
        ready = ws.receive_json()
        assert ready["ttsAudio"] == {"encoding": "pcm_s16le", "sampleRateHz": 16000, "channels": 1}

        for seq in range(3):
            ws.send_bytes(_chunk(seq, seq * 100))
            time.sleep(0.03)

        got_final = False
        got_tts_bytes = False
        got_tts_done = False
        deadline = time.monotonic() + 2.0
        while time.monotonic() < deadline and not (got_final and got_tts_bytes and got_tts_done):
            msg = ws.receive()
            if msg.get("text"):
                data = json.loads(msg["text"])
                if data["type"] == "final":
                    got_final = True
                elif data["type"] == "tts_done":
                    got_tts_done = True
            elif msg.get("bytes"):
                word_id, chunk_seq = TTS_HEADER_STRUCT.unpack_from(msg["bytes"], 0)
                assert word_id == 1 and chunk_seq >= 0
                got_tts_bytes = True
        ws.send_text(json.dumps({"type": "end"}))
        assert got_final and got_tts_bytes and got_tts_done
