# Clip 0640 motion-axis validation

**No candidate correction was enabled.** None of the tested conventions reduced
full orientation error at all three required reference times. Production
stabilization retains its original `(v1,v0,v2)` mapping for both streams.
Lens geometry, projection, gains, source sync and saved presets are unchanged.

## Method

The original front MP4 supplies the gyro and accelerometer samples. Raw channel
indices below are signed and **one-based**: `(2,-3,-1)` means `(v1,-v2,-v0)`.
The recorded labels are Gyroscope `(z,x,y)` and Accelerometer
`(up/down, right/left, forward/back)`. These labels alone do not prove a direct
camera-ray mapping or its handedness.

The frozen absolute lens model and saved source/reference correspondences give
body-to-reference poses without using the gyro filter. The optical coefficients
are never refitted here. Accelerometer order/sign candidates are ranked on
up-direction agreement at existing training times **0, 30 and 330 s**. The first
90 s of IMU data rank gyro signed permutations using the rotating-vector relation
`d(up)/dt = -gyro × up`, low-pass filtering, and a low-acceleration mask. There are
7,599 retained kinematic samples. This criterion does not observe absolute yaw.

For each fixed accelerometer case, 48 explicit gyro order/sign combinations are
evaluated by the same Java Madgwick implementation, with beta fixed at 0.05.
Reference errors do not rank the gyro mappings. The two best accelerometer
families have small training RMS separation (5.93° versus 6.80°), so the
handedness alternative was also examined and is explicitly recorded. This was
an iterative convention investigation, not a blind statistical experiment.

Full orientation and up-direction errors are then checked at **0, 180 and
375 s**. Only a **single constant yaw alignment at time zero** removes arbitrary
initial heading. There is no per-frame alignment at the later times. Applying a
correction requires lower full orientation error at every required time; an
improvement in horizon tilt alone does not pass.

## Full orientation error after one initial heading alignment

| Convention | Gyro axes | Accel axes | 0 s | 180 s | 375 s | Decision |
| --- | --- | --- | ---: | ---: | ---: | --- |
| Production baseline | (2,1,3) | (2,1,3) | 11.57° | 71.17° | 39.61° | Retained |
| Gyro-only direct ZXY | (2,3,1) | (2,1,3) | 11.56° | 105.33° | 57.03° | Rejected |
| Both streams direct ZXY | (2,3,1) | (2,3,1) | 5.65° | 85.65° | 36.90° | Rejected |
| Camera-handedness alternative, IMU-selected gyro | (2,-3,-1) | (-2,3,1) | 6.80° | 113.73° | 110.07° | Rejected |

The handedness case improves up-direction error from baseline
**11.57° / 37.08° / 39.13°** to **6.80° / 2.32° / 2.51°**, but its heading
disagrees substantially with GoPro. Adopting it as a complete stabilization fix
would therefore violate the acceptance condition.

## What this rules out and what remains

- Changing only the gyro index order to `(2,3,1)` is not a validated fix.
- The accelerometer-to-camera convention materially affects the horizon.
- Different stream descriptions do not by themselves prove different physical
  axis order: sensor-frame axes, lens-ray axes and axial-vector handedness must
  be considered together.
- The existing six-axis filter cannot obtain absolute heading from acceleration.
  Available `MAGN` metadata, its coordinate/calibration convention, gyro bias,
  sensor timestamps and GoPro's heading policy remain separate hypotheses to
  validate. This investigation does **not** establish which causes the remaining
  heading mismatch or prove that adding a magnetometer will reproduce GoPro.
- The optical-reference up direction itself and instantaneous specific force can
  disagree during motion. Small accelerometer averaging windows were diagnosed,
  recorded, and were not enabled as a production change or chosen to fit a frame.

`legacy.json` records the true unchanged baseline and the failed gyro-only test.
In `zxy.json` and `handedness.json`, `referenceComparisons.legacy` means the legacy
**gyro** with that file's explicitly recorded accelerometer mapping, not the
production baseline. Their `acceptance` blocks compare the IMU-selected candidate
against `legacy.json` and record failure. All raw up-direction checks and signed
permutation scores are preserved.

## Implementation and verification

`MadgwickAHRS.SensorAxes` provides a validated signed channel permutation and an
explicit diagnostic overload. The production overload always passes the legacy
mapping, and a regression test verifies that running another mapping cannot
change subsequent production results. There is no new GUI or MCP mode and no
automatic selection of a convention from the reference.

Java tests also compare signed gyro-only integration against independent
constant-angular-velocity quaternions. Python tests recover a known signed
mapping from independently generated rotating-gravity data and prove that the
reference check cannot hide a later tilt by refitting its heading.

All **33 Java tests** and **15 Python tests** passed. The native build succeeded
and its executable was copied. This is diagnostic work; no visual improvement
or factory-equivalent stabilization is claimed.

## Reproduce

After the Maven build, dump numerical conventions without launching the GUI:

```sh
java -cp sidecar-java/target/classes \
  com.fusionstudio.sidecar.gpmf.MotionConventionValidation \
  /Users/doug/2018-12-28/100GFRNT/GPFR0640.MP4 /tmp/motion-legacy.json
tools/calibration/.venv/bin/python tools/calibration/validate_motion_conventions.py \
  /tmp/motion-legacy.json /tmp/legacy-validation.json

java -cp sidecar-java/target/classes \
  com.fusionstudio.sidecar.gpmf.MotionConventionValidation \
  /Users/doug/2018-12-28/100GFRNT/GPFR0640.MP4 /tmp/motion-zxy.json 2,3,1
tools/calibration/.venv/bin/python tools/calibration/validate_motion_conventions.py \
  /tmp/motion-zxy.json /tmp/zxy-validation.json --baseline-report /tmp/legacy-validation.json
```

Repeat the second pair with accelerometer axes `-2,3,1` to reproduce the
handedness case. Raw metadata dumps remain temporary; the compact reports retain
the measured scores and sampled quaternions' reference errors.
