from __future__ import annotations

from dataclasses import asdict, dataclass, field


@dataclass
class Config:
    # common time grid all streams are resampled onto
    grid_fs: float = 50.0
    # sEMG filtering (raw is 500 Hz -> Nyquist 250 Hz)
    semg_band: tuple[float, float] = (20.0, 200.0)
    mains_hz: float = 50.0                # Egypt mains; notch at 50 and 100 Hz
    envelope_win_s: float = 0.1           # moving-RMS window for the sEMG envelope
    # amplitude normalisation of sEMG per take: "none" or "rest" (divide by the take's own quiet level,
    # which absorbs electrode placement / skin contact changes between takes)
    semg_norm: str = "rest"
    rest_win_s: float = 0.5               # length of the quietest window used as the rest level
    # activity segmentation: a frame is active if the sEMG envelope is `seg_emg_ratio` x its quiet level
    # or the XIAO gyro magnitude exceeds `seg_gyro_dps`; the active span is padded by `seg_pad_s`
    seg_emg_ratio: float = 2.0
    seg_gyro_dps: float = 20.0
    seg_smooth_s: float = 0.3
    seg_pad_s: float = 0.3
    seg_min_s: float = 0.5
    # which streams feed the model
    streams: tuple[str, ...] = ("semg", "xiao", "armband")
    # fixed length (frames) of a segment for the sequence model / shape features
    seq_len: int = 100
    shape_points: int = 8
    # model: "rf", "logreg", "svm" or "cnn"
    model: str = "logreg"
    seed: int = 0
    cnn: dict = field(default_factory=lambda: dict(epochs=150, lr=3e-3, batch=16, width=32, dropout=0.3))

    def to_dict(self):
        return asdict(self)

    @classmethod
    def from_dict(cls, d):
        d = dict(d)
        for k in ("semg_band", "streams"):
            if k in d:
                d[k] = tuple(d[k])
        return cls(**d)
