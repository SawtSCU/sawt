"""Worker settings, read once from the environment."""

from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path

# Shared with the Android app: sign label -> Egyptian Arabic text.
DEFAULT_PHRASES = Path(__file__).resolve().parents[4] / "contracts" / "esl" / "phrases.json"


@dataclass(frozen=True)
class Settings:
    host: str = "0.0.0.0"
    port: int = 8000
    # esl_model.joblib from `sawt-esl train`; unset -> StubTranslator
    model_bundle_path: str | None = None
    phrases_path: Path = DEFAULT_PHRASES
    # Artificial delays for exercising the gateway's timeout paths; 0 in normal use.
    stub_translate_delay_ms: int = 0
    stub_tts_first_chunk_delay_ms: int = 0

    @classmethod
    def from_env(cls) -> Settings:
        env = os.environ
        return cls(
            host=env.get("WORKER_HOST", cls.host),
            port=int(env.get("WORKER_PORT", cls.port)),
            model_bundle_path=env.get("MODEL_BUNDLE_PATH") or None,
            phrases_path=Path(env.get("PHRASES_PATH", str(DEFAULT_PHRASES))),
            stub_translate_delay_ms=int(env.get("STUB_TRANSLATE_DELAY_MS", 0)),
            stub_tts_first_chunk_delay_ms=int(env.get("STUB_TTS_FIRST_CHUNK_DELAY_MS", 0)),
        )
