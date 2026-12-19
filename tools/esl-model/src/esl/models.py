"""Gesture classifiers. Every model takes a list of `Prepared` takes, so feature extraction and the
model are saved and loaded together and cannot drift apart."""
from __future__ import annotations

import numpy as np
from sklearn.calibration import CalibratedClassifierCV
from sklearn.ensemble import RandomForestClassifier
from sklearn.linear_model import LogisticRegression
from sklearn.pipeline import make_pipeline
from sklearn.preprocessing import StandardScaler
from sklearn.svm import SVC

from .config import Config
from .features import build_matrix, extract_features, sequence


class FeatureModel:
    """Hand-crafted sEMG + IMU features -> scikit-learn classifier."""

    def __init__(self, cfg: Config):
        self.cfg = cfg
        if cfg.model == "rf":
            self.clf = RandomForestClassifier(n_estimators=400, min_samples_leaf=1, random_state=cfg.seed, n_jobs=-1)
        elif cfg.model == "logreg":
            # alpha = 1/C: the same model as the former C=0.5 (C is deprecated in scikit-learn 1.10)
            self.clf = make_pipeline(StandardScaler(), LogisticRegression(alpha=2.0, max_iter=5000))
        elif cfg.model == "svm":
            self.clf = make_pipeline(StandardScaler(), CalibratedClassifierCV(SVC(C=3.0), cv=3, ensemble=False))
        else:
            raise ValueError(cfg.model)
        self.feature_names = None

    def fit(self, prepared, y):
        X, self.feature_names = build_matrix(prepared, self.cfg)
        self.clf.fit(X, y)
        self.classes_ = self.clf.classes_
        return self

    def _X(self, prepared):
        rows = [extract_features(p, self.cfg) for p in prepared]
        return np.array([[r[n] for n in self.feature_names] for r in rows], dtype=float)

    def predict_proba(self, prepared):
        return self.clf.predict_proba(self._X(prepared))

    def predict(self, prepared):
        return self.classes_[self.predict_proba(prepared).argmax(1)]

    def feature_importance(self, top=20):
        clf = self.clf
        if hasattr(clf, "feature_importances_"):
            imp = clf.feature_importances_
        elif hasattr(clf, "steps") and hasattr(clf.steps[-1][1], "coef_"):
            imp = np.abs(clf.steps[-1][1].coef_).mean(0)
        else:
            return []
        order = np.argsort(imp)[::-1][:top]
        return [(self.feature_names[i], float(imp[i])) for i in order]


class CNNModel:
    """Small 1-D CNN over the time-normalised gesture (sEMG envelopes + IMU channels)."""

    def __init__(self, cfg: Config):
        self.cfg = cfg
        self.state = None

    def _net(self, n_in, n_out):
        import torch.nn as nn
        w, p = self.cfg.cnn["width"], self.cfg.cnn["dropout"]
        return nn.Sequential(
            nn.Conv1d(n_in, w, 7, padding=3), nn.BatchNorm1d(w), nn.ReLU(), nn.MaxPool1d(2),
            nn.Conv1d(w, 2 * w, 5, padding=2), nn.BatchNorm1d(2 * w), nn.ReLU(), nn.MaxPool1d(2),
            nn.Conv1d(2 * w, 2 * w, 3, padding=1), nn.BatchNorm1d(2 * w), nn.ReLU(),
            nn.AdaptiveAvgPool1d(1), nn.Flatten(), nn.Dropout(p), nn.Linear(2 * w, n_out))

    def _seq(self, prepared):
        X = np.stack([sequence(p, self.cfg) for p in prepared])
        return (X - self.mu) / self.sd

    def fit(self, prepared, y):
        import torch
        torch.manual_seed(self.cfg.seed)
        rng = np.random.default_rng(self.cfg.seed)
        self.classes_ = np.array(sorted(set(y)))
        yi = np.searchsorted(self.classes_, y)
        raw = np.stack([sequence(p, self.cfg) for p in prepared])
        self.mu = raw.mean((0, 2), keepdims=True)[0]
        self.sd = raw.std((0, 2), keepdims=True)[0] + 1e-6
        X = (raw - self.mu) / self.sd
        self.n_in = X.shape[1]
        net = self._net(self.n_in, len(self.classes_))
        opt = torch.optim.AdamW(net.parameters(), lr=self.cfg.cnn["lr"], weight_decay=1e-3)
        sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, self.cfg.cnn["epochs"])
        lossf = torch.nn.CrossEntropyLoss(label_smoothing=0.05)
        bs = self.cfg.cnn["batch"]
        for _ in range(self.cfg.cnn["epochs"]):
            net.train()
            for b in np.array_split(rng.permutation(len(X)), max(1, len(X) // bs)):
                xb = self._augment(X[b], rng)
                opt.zero_grad()
                loss = lossf(net(torch.from_numpy(xb)), torch.from_numpy(yi[b]))
                loss.backward()
                opt.step()
            sched.step()
        self.state = {k: v.detach().clone() for k, v in net.state_dict().items()}
        return self

    @staticmethod
    def _augment(x, rng):
        x = x.copy()
        n, c, t = x.shape
        # random time warp: stretch/shift by resampling a random sub-window back to full length
        for i in range(n):
            a = rng.uniform(0, 0.1) * t
            b = t - 1 - rng.uniform(0, 0.1) * t
            src = np.linspace(a, b, t)
            x[i] = np.stack([np.interp(src, np.arange(t), ch) for ch in x[i]])
        x *= rng.uniform(0.85, 1.15, size=(n, c, 1))          # per-channel gain
        x += rng.normal(0, 0.05, size=x.shape)                  # noise
        return x.astype(np.float32)

    def predict_proba(self, prepared):
        import torch
        net = self._net(self.n_in, len(self.classes_))
        net.load_state_dict(self.state)
        net.eval()
        with torch.no_grad():
            logits = net(torch.from_numpy(self._seq(prepared).astype(np.float32)))
        return torch.softmax(logits, 1).numpy()

    def predict(self, prepared):
        return self.classes_[self.predict_proba(prepared).argmax(1)]

    def feature_importance(self, top=20):
        return []


def make_model(cfg: Config):
    return CNNModel(cfg) if cfg.model == "cnn" else FeatureModel(cfg)
