# Clip 0640: short-interval visual rotation check

No production changes were applied. Metadata projection, stabilization, sync,
color and saved calibration remain unchanged. No MCP mutations were needed.

## Method

The diagnostic reads bounded 1352-pixel-wide original Front and Back frames.
It uses the frozen absolute metadata projection only for point-to-ray conversion;
it does not render or warp a panorama. Fifteen source-frame intervals (0.5005 s
at 30000/1001 fps) begin near 0, 0.5, 1, 30, 30.5, 31, 180, 180.5, 181, 330,
330.5, 331, 375, 375.5 and 376 seconds. Both lenses use the same frame grid.

Corners are restricted to 45-pixel neighbourhoods of previously reference-matched
landmarks. These are scene regions, **not verified distant-only masks**.
Forward/backward Lucas–Kanade tracking rejects discrepancies above 0.6 pixels.
Each lens independently fits a ray rotation with a 0.35° RANSAC inlier threshold
and at least 16 tracks. Agreement between the independent lens rotations must
be within 0.5°. The interval at zero is excluded from gyro scoring for every
time-offset candidate, allowing an equal-support search over ±200 ms.

Gyro integration right-multiplies body-rate increments at 200 Hz, interpolating
the existing packet-timed raw samples. It tests all 48 signed axis permutations
and offsets in 20 ms steps. Training windows are near 0, 30 and 330 s; validation
windows are near 180 and 375 s. Selection requires at least six training and
four validation lens measurements. These minimum counts are a support screen,
not evidence of statistically independent observations.

## Findings

Fourteen of fifteen intervals produced independent rigid fits in both lenses.
The Back fit near 375.008 s lacked a rigid consensus. Only two scored intervals
passed the 0.5° cross-lens agreement screen:

| Actual interval start | Front/Back rotation disagreement |
|---|---:|
| 1.001 s | 0.422° |
| 180.0132 s | 0.481° |

Other paired intervals disagreed by approximately 1.03–15.28°. The zero-time
pair agreed to 0.274° but cannot enter the equal-support offset search. Small
within-lens residuals do not establish true camera rotation: local translation,
nearby rocks, moving water or subjects, weak angular coverage and optical-flow
errors can produce a convincing but biased local rotation fit. This experiment
does not identify which factor dominates each interval, nor prove a sync error.

There is **insufficient temporal support to select axes or a timing correction**.
`ranking` is therefore empty and `selectionSupported` is false in the saved
measurements. The separate `insufficientSupportDiagnostics` field preserves
descriptive scores, not accepted candidates:

| Convention | Gyro sampling shift | Training RMS | Validation RMS |
|---|---:|---:|---:|
| Production gyro axes (2,1,3) | 0 ms | 23.076° | 2.105° |
| Lowest training diagnostic, axes (2,−3,−1) | −40 ms | 0.598° | 0.681° |

Each RMS above is based on just one interval and its two lens fits. The apparent
−40 ms optimum has neither sufficient coverage nor a timing confidence interval.
It must not be used as a new sync value. The signed-axis candidate agrees with
the earlier IMU-only candidate, but that candidate already failed the full
reference-orientation gate at 0, 180 and 375 s. Short-term agreement cannot
override that failure or establish Fusion Studio's heading behavior.

## Next experiment

Fit a translation-aware calibrated bearing model to the stored ray tracks, and
validate its recovered rotation against both lenses. Explicitly check geometric
degeneracy and distant-scene support; otherwise collect a controlled stationary
and rotating-camera sequence. Once short-term rotation is reliable, compare
integrated horizon and heading trajectories separately against the factory
render, keeping the frozen full-orientation checkpoints as acceptance tests.
Do not tune gyro bias, magnetometer fusion or smoothing against these two
intervals alone.

## Reproduction and verification

First generate the telemetry dump using the Java CLI documented in
`../0640-sensor-audit/REPORT.md`, then run:

```sh
/tmp/fusion-calibration-validation-venv/bin/python \
  tools/calibration/validate_visual_motion.py \
  --front /Users/doug/2018-12-28/100GFRNT/GPFR0640.MP4 \
  --back /Users/doug/2018-12-28/100GBACK/GPBK0640.MP4 \
  --telemetry /tmp/fusion-0640-motion-telemetry.json \
  --out calibration-results/0640-visual-motion
```

Add `--reuse-measurements` to re-score saved tracks without decoding frames.
`measurements.json` includes image-space tracks, inlier masks, per-lens rotation
matrices, support decisions and descriptive gyro comparisons.

All 20 standalone Python tests passed. New tests cover inverse feature-motion
versus camera-motion conventions, robust outlier rejection, signed-channel gyro
integration, actual frame intervals, insufficient support and invalid-ray index
preservation. No frontend or Java runtime changes were made, so no native
rebuild was needed.
