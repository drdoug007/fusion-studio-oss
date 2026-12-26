# Clip 0640: heading trajectory and independent bias test

**No calibration or stabilization correction was applied.** The denser
comparison shows the candidate's heading difference accumulating during the
first three minutes, rather than a single jump at a measured checkpoint.
A constant gyro-bias estimate improves average local validation error but is
unstable when training epochs are removed, so it was rejected as well.

The live MCP state was read successfully: clip 0640, Metadata absolute,
Adaptive Seams off, paused at zero. No MCP mutation was sent. Credentials are
not stored in this report or its artifacts.

![Heading, horizon and full-orientation comparison](trajectory.png)

## Measurements

The diagnostic compares 18 times through the first source chapter:
0, 10, 20, 30, 45, 60, 90, 120, 150, 180, 210, 240, 260, 300, 330, 350,
375 and 400 seconds. It uses original Front/Back frames and `VIDEO_0640.mp4`,
with the metadata projection frozen throughout.

Eleven new source/reference feature measurements supplement saved observations.
The original frozen poses at 0, 30, 180, 330 and 375 seconds are reused exactly;
the other poses use balanced Front/Back training landmarks with point holdout.
Every time passes the quality screen: held-out angular P90 ranges from 0.196°
to 0.425°, and independently fitted lens-pose disagreement from 0.144° to
0.557°. These are measurement-consistency checks, not a claim of independent
physical ground truth or manufacturer equivalence.

The legacy and candidate orientation streams each receive one heading alignment
at time zero. No per-frame heading correction or reference-based model
reselection is performed. The candidate remains the independent visual-motion
selection: gyro `(2, −3, −1)`, sampling shift −40 ms, with the previously
investigated accelerometer mapping `(−2, 3, 1)`.

| Time | Candidate heading residual | Candidate up/horizon error |
|---|---:|---:|
| 0 s | 0.00° | 6.80° |
| 10 s | +6.83° | 2.51° |
| 30 s | +19.73° | 2.31° |
| 60 s | +45.82° | 3.18° |
| 120 s | +74.55° | 2.63° |
| 180 s | +113.24° | 2.30° |
| 210 s | +119.75° | 2.65° |
| 300 s | +105.00° | 4.60° |
| 375 s | +110.16° | 2.27° |
| 400 s | +115.64° | 1.63° |

The average heading-residual growth over 0–180 s is about 0.63°/s, followed by
variation around 100–120°. This is consistent with integration drift but does
not prove a constant sensor bias: Fusion Studio's heading behavior, feedback
effects or remaining sensor conventions can also contribute. Sparse samples
cannot rule out unobserved events between them. Heading is wrapped to ±180°;
plot lines break across wrapping boundaries and cannot establish turn counts.

The frozen full-orientation gate still fails:

| Time | Production full error | Candidate full error |
|---|---:|---:|
| 0 s | 11.565° | 6.800° |
| 180 s | 71.174° | 113.258° |
| 375 s | 39.606° | 110.178° |

Improved horizon tilt is insufficient to enable this correction.

## Constant gyro-bias hypothesis

The additional bias fit uses **only source-to-source local visual rotations**
from the previous static-region experiment. It does not use this reference
heading curve as a target. Axes, timing and planar branches remain fixed.
Front/Back poses are averaged within each interval rather than counted as two
independent measurements. There are four training intervals over three epochs
and three validation intervals over two epochs, with correlated baselines.

A bounded robust least-squares fit subtracts a constant raw-sensor bias before
gyro integration. The estimated raw bias is approximately
`(-0.004676, -0.002656, +0.004156)` rad/s. These values are diagnostic results,
not a camera calibration to reuse.

| Local rotation score | Without bias | With fitted bias |
|---|---:|---:|
| Training RMS | 0.228° | 0.178° |
| Validation RMS | 0.319° | 0.170° |
| 375-second validation interval | 0.232° | 0.249° |

Removing a training epoch changes the bias vector by as much as **0.00810
rad/s**, exceeding the preselected 0.005 rad/s stability limit. The raw third
component changes sign across these fits. The average improvement therefore
does not justify a long-duration correction. `visual-bias.json` records
`locallySupported: false`. No biased full-reference candidate was promoted or
applied after this failed local check.

## What this narrows down

Short-term rotation and horizon alignment are now much better understood; the
remaining candidate mismatch is mainly accumulated heading. The next useful
test is to collect more independent local visual-motion intervals, especially
through the first 180 seconds, before estimating any gyro bias. A controlled
stationary/rotation recording would provide a stronger check. If a stable bias
cannot explain the trajectory, compare Fusion Studio's heading-follow or
smoothing behavior separately. Do not fit a time-dependent yaw curve directly
to these validation/reference points and call that a sensor correction.

## Artifacts and reproduction

- `observations.json`: bounded source/reference landmark measurements.
- `pose-support.json`: optical pose matrices and quality checks.
- `legacy-orientations.json`, `candidate-orientations.json`: diagnostic gyro
  orientations, with actual sample times.
- `trajectory.json`: all 18 comparisons and the unpassed reference gate.
- `trajectory.png`, `trajectory.svg`: standalone plots.
- `visual-bias.json`: training-only bias estimate, validation and epoch removal.

Install the offline requirements into the existing diagnostic environment.
The Java diagnostic is run from compiled JVM classes, not through an app
calibration endpoint. From the repository root:

```sh
java -cp sidecar-java/target/classes \
  com.fusionstudio.sidecar.gpmf.MotionConventionValidation \
  /Users/doug/2018-12-28/100GFRNT/GPFR0640.MP4 \
  calibration-results/0640-heading-trajectory/candidate-orientations.json \
  -2,3,1 -0.04 2,-3,-1 \
  0,10,20,30,45,60,90,120,150,180,210,240,260,300,330,350,375,400

java -cp sidecar-java/target/classes \
  com.fusionstudio.sidecar.gpmf.MotionConventionValidation \
  /Users/doug/2018-12-28/100GFRNT/GPFR0640.MP4 \
  calibration-results/0640-heading-trajectory/legacy-orientations.json \
  2,1,3 0 2,1,3 \
  0,10,20,30,45,60,90,120,150,180,210,240,260,300,330,350,375,400

XDG_CACHE_HOME=/tmp/fusion-font-cache \
MPLCONFIGDIR=/tmp/fusion-matplotlib-cache \
/tmp/fusion-calibration-validation-venv/bin/python -W error \
  tools/calibration/measure_heading_trajectory.py \
  --front /Users/doug/2018-12-28/100GFRNT/GPFR0640.MP4 \
  --back /Users/doug/2018-12-28/100GBACK/GPBK0640.MP4 \
  --reference /Volumes/External/rendered/VIDEO_0640.mp4 \
  --out calibration-results/0640-heading-trajectory \
  --work-dir /tmp/fusion-heading-trajectory-frames \
  --legacy-motion calibration-results/0640-heading-trajectory/legacy-orientations.json \
  --candidate-motion calibration-results/0640-heading-trajectory/candidate-orientations.json

/tmp/fusion-calibration-validation-venv/bin/python -W error \
  tools/calibration/fit_visual_gyro_bias.py \
  --selection calibration-results/0640-motion-baselines-expanded/resolved.json \
  --telemetry /tmp/fusion-0640-motion-telemetry.json \
  --out calibration-results/0640-heading-trajectory/visual-bias.json
```

The heading CLI checkpoints observations and reuses them on repeated runs. Add
`--collect-only` to gather measurements without requiring motion dumps or
plotting. The large raw gyro dump is generated with the existing sensor-audit
CLI and remains outside the repository. No panorama is rendered or warped by
these tools, and no full video frames enter the Java heap.

Verification: 38 standalone Python tests passed with warnings treated as
errors; 36 Java tests passed. The native Maven package command succeeded and
the single executable was copied to `src-tauri/binaries/`. Only the standalone
diagnostic CLI changed in Java; production filtering/rendering logic did not.
