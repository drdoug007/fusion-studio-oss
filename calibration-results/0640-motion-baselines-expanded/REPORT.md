# Clip 0640: static scenery, multiple baselines and reference gate

**No stabilization correction was applied.** The stronger local-motion evidence
supports gyro axes `(2, −3, −1)` and a −40 ms sampling shift, but the resulting
full-orientation comparison against Fusion Studio fails at 180 and 375 seconds.
Metadata lens projection, source synchronization, color and saved calibration
remain unchanged. No live MCP mutation was needed.

## Stronger independent motion evidence

The original Front/Back frames were reviewed at 1, 30, 180, 330 and 375 seconds.
Explicit polygons select rocks, trees and unoccupied ground while excluding
visible foreground people, large shadows and glare. The overlay for these
anchors is `../0640-motion-baselines/regions.jpg`. Spatial corner quotas prevent
one small textured patch dominating the fit. Forward/backward optical flow
and photometric checks reject poor tracks.

Each anchor is tested at 3, 15 and 30 source frames: 0.1001, 0.5005 and 1.001 s.
Points are converted to unit bearings through the unchanged absolute metadata
projection. The existing independent essential fits, positive-depth checks,
held-out-track tests and subset stability checks remain intact.

Planar scenes additionally retain all stable, positive-depth homography motion
solutions. Front and Back must have a solution pair agreeing within 0.5°.
If multiple agreeing pairs imply rotation modes more than 0.25° apart, the
interval remains ambiguous. No gyro or reference scores select a planar branch.
After this selection, cross-lens agreement is a selection constraint rather
than an independent accuracy score. Held-out points and separated temporal
validation remain necessary.

The initial five-anchor run still lacked sufficient training coverage because
the Front view at 30 seconds contains mostly sky, people and a narrow strip of
static scenery. A new **training** anchor at 260 seconds was therefore reviewed
and collected. Its overlay is `regions.jpg` in this directory. The frozen
reference checkpoints at 0, 180 and 375 s were not changed or used to select
the gyro axes/timing.

Across the expanded six-anchor collection, seven intervals are supported:

| Anchor | Supported frame baselines | Role |
|---|---|---|
| 1 s | 15 | Training |
| 30 s | none | Training, rejected |
| 180 s | 15, 30 | Validation |
| 260 s | 3 | Training |
| 330 s | 3, 15 | Training |
| 375 s | 3 | Validation |

This gives three separated training epochs and two validation epochs.
Baselines sharing an anchor are correlated and are not counted as independent
epochs. The training-ranked candidate is:

| Quantity | Value |
|---|---:|
| Raw signed gyro axes | `(2, −3, −1)` |
| Gyro sampling shift relative to media time | −0.040 s |
| Local training rotation RMS | 0.250° |
| Local validation rotation RMS | 0.339° |

All 48 signed permutations and shifts from −200 to +200 ms in 20 ms steps are
recorded in `resolved.json`. The adjacent −20 and −60 ms candidates have higher
training errors. This grid optimum is not a calibrated timing confidence
interval and is not a Front/Back sync adjustment. Static-region labels remain
candidate labels; individual moving features can survive a polygon mask.

## Full reference comparison: rejected

The diagnostic Madgwick run uses the selected gyro axes and timing plus the
previously investigated accelerometer mapping `(−2, 3, 1)`. It preserves the
production filter gain and algorithm. The optional CLI path changes diagnostic
sample timestamps only: sampling gyro at `mediaTime + shift` is equivalent to
assigning its samples `originalTime − shift`. The negative shift puts the first
available shifted gyro sample at 0.04 s; no earlier gyro data is invented.

One initial heading is aligned at time zero. No per-frame heading correction,
reference-based reselection or lens retuning is performed.

| Reference time | Production full orientation error | Candidate full orientation error | Production up error | Candidate up error |
|---|---:|---:|---:|---:|
| 0 s | 11.565° | 6.800° | 11.565° | 6.800° |
| 180 s | 71.174° | 113.258° | 37.084° | 2.302° |
| 375 s | 39.606° | 110.178° | 39.134° | 2.272° |

Candidate signed heading residuals are +113.243° at 180 s and +110.163° at
375 s. The improved horizon does not compensate for those heading differences.
The all-checkpoint full-orientation acceptance test is false, so **the candidate
was not enabled in preview or export**.

`reference-comparison.json` is the authoritative final gate result.
`resolved.json` records the preceding local-selection stage, whose reference
gate is intentionally unevaluated at that stage. `candidate-orientations.json`
preserves the diagnostic quaternions. The prior baseline is
`../0640-motion/legacy.json`.

This does not prove that the remaining error is gyro bias or a particular
Fusion Studio heading policy. The next useful experiment is a denser,
independently measured heading trajectory against the reference: locate when
the roughly 110° discrepancy develops, then distinguish integration drift from
heading-follow/smoothing or a remaining orientation convention. Keep the
current lens model fixed and continue to require improvement at the frozen
full-orientation checkpoints before changing production.

## Reproduction

Run from the repository root with the documented diagnostic Python environment.
Generate `/tmp/fusion-0640-motion-telemetry.json` using the Java CLI in
`../0640-sensor-audit/REPORT.md` first.

```sh
/tmp/fusion-calibration-validation-venv/bin/python -W error \
  tools/calibration/collect_motion_tracks.py \
  --front /Users/doug/2018-12-28/100GFRNT/GPFR0640.MP4 \
  --back /Users/doug/2018-12-28/100GBACK/GPBK0640.MP4 \
  --regions tools/calibration/data/0640-static-motion-regions.json \
  --out calibration-results/0640-motion-baselines

/tmp/fusion-calibration-validation-venv/bin/python -W error \
  tools/calibration/collect_motion_tracks.py \
  --front /Users/doug/2018-12-28/100GFRNT/GPFR0640.MP4 \
  --back /Users/doug/2018-12-28/100GBACK/GPBK0640.MP4 \
  --regions tools/calibration/data/0640-static-motion-regions.json \
  --times 260 --training-times 260 \
  --merge-tracks calibration-results/0640-motion-baselines/tracks.json \
  --out calibration-results/0640-motion-baselines-expanded

/tmp/fusion-calibration-validation-venv/bin/python -W error \
  tools/calibration/validate_bearing_motion.py \
  --tracks calibration-results/0640-motion-baselines-expanded/tracks.json \
  --telemetry /tmp/fusion-0640-motion-telemetry.json \
  --out calibration-results/0640-motion-baselines-expanded/measurements.json

/tmp/fusion-calibration-validation-venv/bin/python -W error \
  tools/calibration/resolve_planar_motion.py \
  --tracks calibration-results/0640-motion-baselines-expanded/tracks.json \
  --measurements calibration-results/0640-motion-baselines-expanded/measurements.json \
  --telemetry /tmp/fusion-0640-motion-telemetry.json \
  --out calibration-results/0640-motion-baselines-expanded/resolved.json

java -cp sidecar-java/target/classes \
  com.fusionstudio.sidecar.gpmf.MotionConventionValidation \
  /Users/doug/2018-12-28/100GFRNT/GPFR0640.MP4 \
  calibration-results/0640-motion-baselines-expanded/candidate-orientations.json \
  -2,3,1 -0.04 2,-3,-1

/tmp/fusion-calibration-validation-venv/bin/python -W error \
  tools/calibration/validate_motion_conventions.py \
  calibration-results/0640-motion-baselines-expanded/candidate-orientations.json \
  calibration-results/0640-motion-baselines-expanded/reference-comparison.json \
  --selection calibration-results/0640-motion-baselines-expanded/resolved.json
```

The collector also supports `--contact-sheet` for region review. Compatible
track merges reject different sources, dimensions, metadata or duplicate frame
intervals. Numerical ray conversion and motion fitting do not render panoramas.
Only bounded grayscale frames are decoded by external FFmpeg; no full-size
frames enter the Java heap.

## Verification

All 35 standalone Python tests passed with warnings treated as errors. All 35
Java tests passed, including diagnostic timing direction and unchanged source
data. The exact native Maven package command completed successfully and its
single executable was copied to `src-tauri/binaries/`. Runtime stabilization
logic was not edited; the Java change only extends the standalone diagnostic
CLI with bounded timing offsets and single-candidate evaluation.
