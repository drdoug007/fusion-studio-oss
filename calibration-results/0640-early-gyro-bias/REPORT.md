# Clip 0640: expanded early-motion gyro-bias test

Previous diagnostics were committed as `7194c11` before this experiment.
**No stabilization or calibration correction was applied.** The expanded bias
estimate passes local source-motion validation and stability checks, but still
fails the frozen full-orientation comparison against Fusion Studio.

![Bias-corrected diagnostic versus unchanged production](trajectory/trajectory.png)

## Independent data and frozen choices

Seven additional original Front/Back timestamps were reviewed for static rock,
tree and unoccupied-ground regions. `regions.jpg` shows the masks. The new
training anchors are **10, 45, 90 and 150 s**; new validation anchors are
**20, 60 and 120 s**. This split was fixed before fitting. Prior anchors and
their split are preserved. No live MCP mutation or saved-preset edit occurred.

The expanded collection has 39 candidate intervals over 13 anchors, using
3-, 15- and 30-frame baselines. Twenty-three intervals pass the existing
essential/planar-motion and cross-lens checks: **13 training intervals over
seven epochs and 10 validation intervals over five epochs**. Low-feature or
ambiguous intervals remain rejected; no acceptance threshold was loosened.

Gyro axes `(2, −3, −1)`, sampling shift **−40 ms**, metadata projection,
accelerometer mapping `(−2, 3, 1)` and reference checkpoints **0/180/375 s** are
unchanged. The new `--frozen-selection` option explicitly prevents axes/timing
reselection. Planar branches continue to use source-only cross-lens geometry,
never gyro or reference errors.

The bias fit gives each training epoch equal robust-loss weight across its
correlated baselines. Reported RMS values below use the original unweighted
interval metric for comparison. Epoch removal is repeated with the same rule.

## Local results

Estimated raw-sensor bias to subtract, in rad/s:

```text
(-0.00924255295, -0.00199228520, +0.00785591287)
```

| Source-motion score | Without bias | With bias |
|---|---:|---:|
| Training rotation RMS | 0.516° | 0.292° |
| Validation rotation RMS | 0.465° | 0.331° |

The largest bias-vector change when removing a training epoch is **0.00219
rad/s**, below the unchanged 0.005 rad/s stability screen (previously 0.00810
rad/s). The estimate therefore passes the local promotion screen. Not every
interval improves: the short 375 s interval worsens from 0.232° to 0.276°.
Epoch stability is a diagnostic, not a calibrated long-duration uncertainty
bound or a guarantee of other-footage validity.

## Full-reference result: rejected

The frozen local estimate is subtracted from raw gyro channels before the
diagnostic filter. The production gain/algorithm and previously tested
axes/timing are preserved. One initial heading is aligned; no per-frame
heading correction or reference-based parameter search is performed.

| Time | Production full orientation error | Earlier axes/timing candidate | Bias-corrected candidate |
|---|---:|---:|---:|
| 0 s | 11.565° | 6.800° | 6.800° |
| 180 s | 71.174° | 113.258° | 91.870° |
| 375 s | 39.606° | 110.178° | 61.172° |

The bias reduces error relative to the rejected axes/timing candidate, but it
is **still worse than unchanged production at 180 and 375 s**. The all-checkpoint
acceptance gate is false. Horizon/up errors reach 1.936° and 2.048° at those
times, but tilt-only improvement does not satisfy the gate.

The 18-point trajectory reuses the already measured optical observations and
unchanged frozen poses. Biased heading residual grows to +91.85° at 180 s and
ends at +63.43° at 400 s. A constant gyro bias estimated from these source
rotations is insufficient to match the factory trajectory. This does not
identify whether the remainder is caused by filter feedback, another sensor
convention or Fusion Studio's heading behavior.

The next controlled experiment should compare gyro-only integration with
gravity-feedback integration using the **same frozen axes, timing, bias and
initial orientation**. That isolates feedback from raw integration before
trying another correction. Keep the existing reference gate intact.

## Artifacts and reproduction

`tracks.json` contains the merged source tracks; `measurements.json` and
`resolved.json` preserve geometry checks and planar alternatives.
`visual-bias.json` contains the fit, validation and epoch-removal estimates.
`candidate-orientations.json` records biased diagnostic quaternions.
`reference-comparison.json` is the authoritative failed reference gate.
`trajectory/` contains the full trace and PNG/SVG plots. The reference gate in
`resolved.json` belongs to the preceding local-motion stage and is unevaluated
there by design.

From the repository root, using the existing telemetry dump and Python environment:

```sh
/tmp/fusion-calibration-validation-venv/bin/python -W error \
  tools/calibration/collect_motion_tracks.py \
  --front /Users/doug/2018-12-28/100GFRNT/GPFR0640.MP4 \
  --back /Users/doug/2018-12-28/100GBACK/GPBK0640.MP4 \
  --times 10 20 45 60 90 120 150 --training-times 10 45 90 150 \
  --regions tools/calibration/data/0640-early-motion-regions.json \
  --merge-tracks calibration-results/0640-motion-baselines-expanded/tracks.json \
  --out calibration-results/0640-early-gyro-bias

/tmp/fusion-calibration-validation-venv/bin/python -W error \
  tools/calibration/validate_bearing_motion.py \
  --tracks calibration-results/0640-early-gyro-bias/tracks.json \
  --telemetry /tmp/fusion-0640-motion-telemetry.json \
  --out calibration-results/0640-early-gyro-bias/measurements.json \
  --frozen-selection calibration-results/0640-motion-baselines-expanded/resolved.json

/tmp/fusion-calibration-validation-venv/bin/python -W error \
  tools/calibration/resolve_planar_motion.py \
  --tracks calibration-results/0640-early-gyro-bias/tracks.json \
  --measurements calibration-results/0640-early-gyro-bias/measurements.json \
  --telemetry /tmp/fusion-0640-motion-telemetry.json \
  --out calibration-results/0640-early-gyro-bias/resolved.json \
  --frozen-selection calibration-results/0640-motion-baselines-expanded/resolved.json

/tmp/fusion-calibration-validation-venv/bin/python -W error \
  tools/calibration/fit_visual_gyro_bias.py \
  --selection calibration-results/0640-early-gyro-bias/resolved.json \
  --telemetry /tmp/fusion-0640-motion-telemetry.json \
  --out calibration-results/0640-early-gyro-bias/visual-bias.json --balance-epochs

java -cp sidecar-java/target/classes \
  com.fusionstudio.sidecar.gpmf.MotionConventionValidation \
  /Users/doug/2018-12-28/100GFRNT/GPFR0640.MP4 \
  calibration-results/0640-early-gyro-bias/candidate-orientations.json \
  -2,3,1 -0.04 2,-3,-1 \
  0,10,20,30,45,60,90,120,150,180,210,240,260,300,330,350,375,400 \
  -0.009242552949914946,-0.0019922852015852367,0.007855912867323171

/tmp/fusion-calibration-validation-venv/bin/python -W error \
  tools/calibration/validate_motion_conventions.py \
  calibration-results/0640-early-gyro-bias/candidate-orientations.json \
  calibration-results/0640-early-gyro-bias/reference-comparison.json \
  --selection calibration-results/0640-early-gyro-bias/resolved.json \
  --bias-report calibration-results/0640-early-gyro-bias/visual-bias.json
```

For the plot, run `measure_heading_trajectory.py` as documented in the previous
heading report, with the candidate dump and selection above, the matching
`--bias-report`, `--observations calibration-results/0640-heading-trajectory/observations.json`
and `--out calibration-results/0640-early-gyro-bias/trajectory`.

Nonzero diagnostic biases require a matching locally supported bias report;
unsupported or mismatched values fail before comparison. Raw samples are not
mutated. No panorama rendering or full-size Java-heap frame decoding occurs.

Verification: 41 standalone Python tests and 37 Java tests passed. The native
Maven package command succeeded and the executable was copied to
`src-tauri/binaries/`. Only the standalone Java diagnostic CLI was extended;
production filtering/rendering code remains unchanged.
