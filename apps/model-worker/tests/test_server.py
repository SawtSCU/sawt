import pytest
from fastapi.testclient import TestClient

from model_worker.config import Settings
from model_worker.server import create_app
from model_worker.streaming import StubStreamingModel
from model_worker.tts import StubTtsSynthesizer

PHRASES = {"FIST": "استنى لحظة"}


def test_healthz_reports_versions():
    app = create_app(Settings(), stream_model=StubStreamingModel(PHRASES))
    health = TestClient(app).get("/healthz").json()
    assert health == {
        "status": "ok",
        "modelVersion": "stub-stream",
        "ttsEngine": "stub-tone",
    }


def test_sse_endpoint_is_removed():
    app = create_app(Settings(), stream_model=StubStreamingModel(PHRASES))
    res = TestClient(app).post("/internal/v1/translate", json={})
    assert res.status_code == 404


@pytest.mark.parametrize("text,expected_chunks", [("ab", 3), ("x" * 40, 24), ("x" * 100, 30)])
def test_stub_tone_length_follows_text(text, expected_chunks):
    pcm = StubTtsSynthesizer().render(text)
    assert len(pcm) == expected_chunks * 3200
