"""The phone export and golden vectors: what the Android port is checked against."""
import json

import numpy as np
import pytest
from scipy.special import expit, softmax

from esl.config import Config
from esl.features import extract_features
from esl.mobile import export_mobile, golden_vector, synthetic_packets, take_from_packets, write_golden
from esl.models import make_model
from esl.preprocess import prepare
from esl.wire import GRID_HZ, SEMG_HZ, payload_from_prepared, prepared_from_payload


def _prepared(sign, seed, cfg):
    return prepare(take_from_packets(synthetic_packets(sign, seed)), cfg)


def test_payload_covers_the_grid_span():
    cfg = Config()
    semg, grid = payload_from_prepared(_prepared("FIST", 1, cfg))
    assert grid.shape[1] == 23 and semg.shape[1] == 8
    assert abs(len(semg) / SEMG_HZ - len(grid) / GRID_HZ) <= 0.02


def test_payload_round_trip_keeps_the_segment():
    cfg = Config()
    p = _prepared("WAVE", 2, cfg)
    q = prepared_from_payload(*payload_from_prepared(p), cfg)
    assert q.seg_found and q.seg == p.seg


@pytest.mark.parametrize("classes", [["FIST", "WAVE"], ["FIST", "WAVE", "REST"]])
def test_exported_logreg_reproduces_predict_proba(classes):
    cfg = Config(model="logreg")
    rng = np.random.default_rng(0)
    signs = [classes[i % len(classes)] for i in range(4 * len(classes))]
    # The third label reuses FIST-like windows: the labels need not be learnable, only the maths exact.
    prepared = [_prepared("WAVE" if s == "WAVE" else "FIST", int(rng.integers(1000)), cfg) for s in signs]
    model = make_model(cfg).fit(prepared, np.array(signs))
    m = export_mobile(model, cfg, "v")
    p = prepared[0]
    x = np.array([extract_features(p, cfg)[n] for n in m["featureNames"]])
    z = (x - np.array(m["scalerMean"])) / np.array(m["scalerScale"])
    d = np.array(m["coef"]) @ z + np.array(m["intercept"])
    proba = np.r_[1 - expit(d[0]), expit(d[0])] if len(m["classes"]) == 2 else softmax(d)
    np.testing.assert_allclose(proba, model.predict_proba([p])[0], rtol=1e-12)


def test_export_refuses_non_logreg_models():
    with pytest.raises(ValueError, match="only logreg"):
        export_mobile(object(), Config(model="rf"), "v")


def test_golden_files_are_deterministic(tmp_path):
    a = [f.read_bytes() for f in write_golden(tmp_path / "a", n_train=2)]
    b = [f.read_bytes() for f in write_golden(tmp_path / "b", n_train=2)]
    assert a == b
    vec = json.loads((tmp_path / "a" / "fist.json").read_text(encoding="utf-8"))
    assert max(vec["expected"]["probabilities"], key=vec["expected"]["probabilities"].get) == "FIST"


def test_golden_vector_without_model_has_no_probabilities():
    vec = golden_vector(synthetic_packets("FIST", 3), Config())
    assert "probabilities" not in vec["expected"] and vec["expected"]["segmentFound"]
