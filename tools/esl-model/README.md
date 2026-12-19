# Sawt ESL model (`tools/esl-model`)

Trains, evaluates and runs the Egyptian Sign Language sign recogniser on recordings from the
**SEMG PRO 8-channel armband** (BLE `BT-11`) and the **Seeed XIAO MG24 Sense** IMU. It reads the take
folders written by the BLE collector (`tools/ble-collector`): `index.csv` +
`<sign>/<P01>/take-NN_.../` (or `P01/<sign>/...`), and it runs live inside the collector GUI.

## Install

From this folder (Python 3.10+):

```powershell
pip install -e ".[dev]"
```
Add `.[dev,cnn]` for the optional 1D-CNN (needs PyTorch). This installs the `sawt-esl` command
(`python -m esl` does the same).

## Train and test

Pass the folder that holds `index.csv` with `--data` (default: `./sessions`). Run these in order:

```powershell
sawt-esl split --data ..\ble-collector\sessions
```
```powershell
sawt-esl evaluate --data ..\ble-collector\sessions
```
```powershell
sawt-esl train --data ..\ble-collector\sessions
```
```powershell
sawt-esl test --data ..\ble-collector\sessions
```

| command | what it does |
|---|---|
| `split` | **once, first.** Sets aside a fixed test set: the last 5 recorded takes of each sign, per participant. Saved to `splits/split.json`. It refuses to overwrite the file unless you pass `--force`. Use `--mode random` to spread the test takes over the session instead. |
| `evaluate` | cross-validates `rf`, `logreg`, `svm`, `cnn` on the **training takes only**, to choose a model; writes `reports/summary.json` and per-take `predictions_<model>_<split>.csv` |
| `train` | trains on the **training takes only** and saves `models/esl_model.joblib` (config + features + model together, plus the list of takes it was trained on). This file is what the collector loads. |
| `test` | scores the saved model on the held-out test takes (`reports/test_summary.json`, `test_predictions.csv`); it refuses a model that was trained on any test take |
| `predict` | classifies any take folders (globs allowed), including new recordings not in `index.csv`; marks each one `[in training set]` or `[unseen]` |
| `export-mobile` | writes a trained **logreg** bundle as plain JSON (`models/esl_model.mobile.json`) for the Android app's on-device model |
| `golden` | regenerates the `esl-prep-v1` golden vectors and synthetic demo model in `contracts/golden/esl-prep-v1`; run it after changing preprocessing or features, then run the Android tests |
| `live-replay` | plays take folders through the **live** recogniser as one continuous stream, with real rest between them, and prints what it detected and when (see below) |
| `inspect` | `reports/segmentation.png`: where the gesture was detected in every take; check this after each new recording session |

Run `test` only after you've chosen a model. If you keep changing things until the test score goes up,
the test set stops being a fair test. Once testing is done, `train --all-takes` builds a final model from
every take. New recordings added later count as training takes automatically; the test set stays the same.

Takes marked **Discard** in the collector (`quality_status` `discarded`, `rejected` or `invalid`) are never
loaded; `pending` and `valid` takes are.

Useful options: `--classes FIST WAVE`, `--streams semg xiao armband`, `--semg-norm rest|none`,
`--models logreg cnn`, `--splits kfold chrono participant`, `--config my.json` (any field of
`esl/config.py`), `-v` for loading logs.

## What happens to a take

1. **Load & clean** (`esl/data.py`): drops empty / simulated / discarded rows. When a take number was
   recorded twice, it keeps the later recording.
2. **Clock alignment**: sEMG samples get times from the armband's device clock (10 samples per 20 ms
   frame), mapped to the host clock using the least-delayed packet. The XIAO has no device clock, so it
   uses host receive times. Both streams start from the same t=0.
3. **Preprocess** (`esl/preprocess.py`): sEMG 20–200 Hz band-pass, 50/100 Hz notch, 100 ms moving-RMS
   envelope. Everything is resampled onto one 50 Hz grid (PCHIP for the 10 Hz IMU).
   - **Rest normalisation:** each take's sEMG is divided by its quietest 0.5 s, per channel. This absorbs
     electrode placement and skin contact changes between takes.
4. **Segmentation**: a frame is active if the sEMG is 2× rest **or** the gyro is above 20 dps. This
   catches both static signs, like FIST (muscle with no motion), and movement signs, like WAVE (motion
   with little muscle). The span from first to last activity, padded by 0.3 s, is the gesture.
   Duration is never used as a feature.
5. **Features** (`esl/features.py`):
   - sEMG per channel: log-RMS, waveform length, zero crossings, slope sign changes, and the share of
     total muscle activity on each channel.
   - sEMG envelope over the first, middle and last third of the gesture.
   - IMU (XIAO and armband): mean, std, min, max and roughness, plus an 8-point time-normalised shape.
   - The CNN instead sees the whole gesture resampled to 100 frames (23 channels).
6. **Models** (`esl/models.py`): logistic regression (default), random forest, SVM, small 1D-CNN with
   time-warp / gain / noise augmentation.

## Live recognition (`esl/live.py`)

`LiveRecognizer` takes raw packets as they arrive (`push_imu`, `push_semg_frame`) and is stepped a few
times a second (`step()`), returning `GestureStarted` and `GesturePrediction` events. The collector GUI
uses it through `sawt_ble_collector/inference.py`; see the collector README for the user side.

How it decides where a sign is:

- It keeps the last 20 s of packets and runs the **same preprocessing as training** on them.
- A frame is active when the sEMG is **3×** the rest level or the gyro is above 20 dps. The rest level
  is the quietest 0.5 s of the last 15 s, so it follows slow drift (sweat, electrode contact) over a
  long session. The threshold is 3× rather than training's 2× because between recording sittings the
  resting signal was up to 2.3× an earlier quiet moment; a fist squeeze reaches at least 4.4×, and
  open-hand signs are caught by the gyro.
- A sign is **over after 2.2 s with no activity**. It is then classified on the window from 1 s before
  it started to 1 s after it ended, exactly as a recorded take would be.

**Latency:** the result appears about 2.3 s after the hand stops. That wait is needed because
FLAT_RAISE holds the forearm still for up to 2.0 s mid-sign, with almost no muscle or rotation signal;
a shorter wait splits it in two. Lower `LiveConfig.end_quiet_s` once the vocabulary has no long holds.
Signs longer than 15 s are classified anyway. A prediction under 60% confidence is flagged uncertain.

Check it on recorded takes without hardware:

```powershell
sawt-esl live-replay "..\ble-collector\sessions\FIST\P01\take-2*" "..\ble-collector\sessions\WAVE\P01\take-25*"
```

Results on the 20 held-out test takes (model trained on the other 80), replayed with 1.5–3 s of rest
between takes: **20/20** in recording order, 18–20/20 when shuffled across sittings. The misses in
shuffled order follow FIST takes whose resting signal sits ~2.3× above the other sittings, as if the
armband had shifted mid-use: the recogniser then never sees rest and classifies after 15 s. Re-seating
the armband (or pausing a few seconds) clears it.

## Splits: which number to trust

- `kfold`: shuffled 5-fold. Optimistic, because neighbouring takes land in both train and test.
- `chrono`: within each participant and class, trains on the earlier half and tests on the later half
  (both directions). This shows whether the model survives drift within a session.
- `participant`: leave-one-participant-out, the real target. It runs automatically once a second
  participant (P02…) is recorded.

## Results on the first batch (P01, 4 signs, 100 takes, 2026-12-02)

Split: 80 training takes (takes 1–20 of each sign) and 20 test takes (takes 21–25 of each sign).

Cross-validation on the 80 training takes:

| model | kfold | chrono |
|---|---|---|
| logreg | 1.00 | 1.00 |
| rf | 1.00 | 1.00 |
| svm | 1.00 | 1.00 |
| cnn | 1.00 | 1.00 |

**Held-out test (logreg trained on the 80 takes, tested on the 20 it never saw): 20/20 correct**, lowest
confidence 0.94 (FIST_RAISE take-23, second guess FIST).

These four signs are easy and come from one person in one sitting, so 100% says the pipeline works,
not that the system works. Expect lower numbers with a second signer, real ESL signs (similar hand
shapes) and a new armband placement.

## Known data limits (fix in the recorder / firmware)

- **XIAO IMU is ~10 Hz with 120–300 ms gaps and no sequence number.** Batch several samples per BLE
  notification (100 Hz+) and add a counter + device timestamp.
- **sEMG is 8-bit** and signs with little muscle effort sit near the noise floor.
- Classes were recorded in blocks. Interleave the classes in the next sessions so drift can't stand in
  for the label.

## Tests

```powershell
python -m pytest -q
```
Synthetic takes in the collector's exact file format, so no real data is needed. They cover loading,
segmentation, the models, the split/train/test commands, and live recognition (a stream of takes
replayed through `LiveRecognizer` must give exactly one correct prediction per take, and a quiet
stream none).
