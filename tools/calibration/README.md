# Read-only Fusion projection validation

The expanded early-motion bias test is in
`calibration-results/0640-early-gyro-bias/REPORT.md`. It adds seven reviewed
source-motion anchors, freezes axes/timing through `--frozen-selection`, and
fits bias with `--balance-epochs` so correlated baselines cannot dominate.
Local validation and stability improve, but the full-reference gate still
fails; production stabilization remains unchanged. Nonzero diagnostic biases
require a matching, locally supported bias report before reference comparison.

The 18-point heading/horizon comparison is documented in
`calibration-results/0640-heading-trajectory/REPORT.md`, with PNG/SVG plots and
checkpointed optical observations. `measure_heading_trajectory.py` preserves
the previously frozen reference poses and removes only one initial heading.
`fit_visual_gyro_bias.py` tests constant raw gyro bias from independent local
source-motion intervals; its estimate failed training-epoch stability and was
not applied. Matplotlib is an offline analysis dependency only.

The expanded static-scene/multiple-baseline experiment is documented in
`calibration-results/0640-motion-baselines-expanded/REPORT.md`. Its persistent
collector (`collect_motion_tracks.py`) uses reviewed source-region polygons and
spatially distributed corners. `resolve_planar_motion.py` retains alternative
planar motions and resolves only unique cross-lens rotation families. Local
motion supports a signed-axis/timing candidate, but its frozen full-reference
comparison fails on heading; no runtime stabilization correction is enabled.

`validate_bearing_motion.py` separates rotation from translation direction using
the saved source tracks, without decoding footage or rendering panoramas. It
fits calibrated essential geometry directly to unit bearings, checks positive
ray depths across the full sphere, and rejects weak-parallax, homography-dominated
or unstable fits. Training and held-out tracks remain separate. See
`calibration-results/0640-bearing-motion/REPORT.md` for the experiment, limitations
and exact command. Improved local geometry alone never enables stabilization.

Short-interval visual/gyro rotation validation is available in
`validate_visual_motion.py`. It tracks source-image corners with forward/backward
Lucas–Kanade flow inside previously reference-matched scene regions, converts
only point coordinates through the frozen metadata projection, and independently
fits Front and Back rotations. It requires agreement before ranking signed gyro
axes and a bounded time offset. Regions are not assumed to be distant merely
because they match the reference; parallax and moving subjects can invalidate
them. No application calibration or stabilization is changed. Results and
reproduction commands are in `calibration-results/0640-visual-motion/REPORT.md`.

Motion-axis validation is documented in
`calibration-results/0640-motion/REPORT.md`. Its Java CLI evaluates explicit
sensor conventions without video decoding; `validate_motion_conventions.py`
ranks IMU consistency and checks fixed optical reference poses. These commands
never select an app calibration or rewrite footage. The tested axis corrections
failed the full-orientation gate and were not enabled.

The neutral original/prepared/factory comparison is reproducible with
`capture_reference_baseline.py`, which uses an isolated private instance of the
existing native exporter and never changes the live app. Its output can be
measured with `measure_baseline_pose.py` without image reprojection or lens
retuning. Exact commands, artifacts, export color-signaling findings and limits
are in `calibration-results/0640-reference-baseline/REPORT.md`.

This diagnostic compares fixed interpretations of original Fusion calibration
metadata against a rendered equirectangular reference. It does not open an app
control connection, write presets, or modify source footage. Dependencies are
isolated analysis tools; none are added to the Java/Tauri runtime.

## Install and test

```sh
uv venv --python python3 tools/calibration/.venv
uv pip install --python tools/calibration/.venv/bin/python -r tools/calibration/requirements.txt
tools/calibration/.venv/bin/python -m unittest discover -s tools/calibration -p 'test_*.py'
```

The tests cover coordinate axes/pixel centers, selected-radius domain limits,
absolute polynomial inversion, rotation registration, descriptor orientation
duplicates, training/validation separation, and rejection of missing/worse seam
support. They establish numerical behavior, not the manufacturer's conventions.

## Reproduce the final 0640 experiment

```sh
tools/calibration/.venv/bin/python tools/calibration/validate_projection.py \
  --front /Users/doug/2018-12-28/100GFRNT/GPFR0640.MP4 \
  --back /Users/doug/2018-12-28/100GBACK/GPBK0640.MP4 \
  --reference /Volumes/External/rendered/VIDEO_0640.mp4 \
  --out /tmp/fusion-calibration-0640-validation \
  --times 0 30 315 330 375 --training-times 0 30 330 \
  --roi-file tools/calibration/data/0640-rois.json --affine-seams
```

Defaults use the installed `/opt/homebrew/bin/ffmpeg` and the built sidecar's
`--inspect-calibration` command. The source pair must contain matching static
calibration fingerprints. Frames are bounded to 1352 pixels wide for each lens
and 1920 for the reference; this tool does not decode video on the Java heap.
There is no spherical image rendering or panorama warping in the validator.
Only point/ray calculations, image scaling and feature measurements run on CPU.

The region manifest contains additional pilot timestamps. Only timestamps in
`--times` are used. Training selects a hypothesis; held-out times evaluate it.
The final 315/375-second regions were inspected for stationary rocks before the
final fit. Earlier pilot runs explored masks, descriptor consistency and feature
coverage; those pilot scores are not the final acceptance result.

Summary and persistent audit bundle:

```sh
tools/calibration/.venv/bin/python tools/calibration/validate_projection.py \
  --summarize /tmp/fusion-calibration-0640-validation/validation.json \
  calibration-results/0640
```

The bundle includes `REPORT.md`, compact `metrics.json`, and `landmarks.json`.
The full temporary output also includes every candidate's error rows and
annotated match images. To repeat only the numerical evaluation, pass the saved
`landmarks.json` with `--observations` and the same frame times/training split.
Image extraction and feature matching are then skipped. Version-1 observations
from this tool's development are migrated from `x/width` to correct pixel-center
UVs using the supplied diagnostic width; current observations use schema 2.

## What is measured

- RootSIFT matching uses contrast-normalized grayscale images, mutual Lowe ratio
  matching, and distinct physical corners for the ratio's alternative neighbour.
- Optional ASIFT measurements augment distorted fisheye-border descriptors.
  This is feature detection, not a dual-fisheye panorama projection.
- A leave-one-out local affine fit rejects isolated descriptor mismatches. It
  uses measured pixel locations, never a calibration candidate's error.
- A shared source-to-reference rotation is registered per frame using landmarks
  outside the seam evaluation sectors. Per-lens pose mismatch is diagnostic only.
- Error is the geodesic angle between the predicted and observed reference rays.
  It is **reference angular correspondence error**, not pure Front/Back marker RMS
  or the distance between blended edges in a screenshot.
- Seam sectors are fixed by the nominal camera-body geometry, within ±20° of
  each seam plane, and remain common across hypotheses. They move on screen when
  the camera/stabilization rotates.
- The acceptance comparison uses identical baseline-supported landmarks. A
  candidate cannot improve its score by dropping difficult baseline points.
  Uninvertible source points are counted as unsupported, never as zero error.

Hypotheses test the nominal and normalized controls plus absolute quartic scale
in capture/calibration pixels, isotropic versus separate-axis scale, several
explicit principal-center/crop interpretations, and all XYZ Euler orders in both
transform directions. The recorded coefficients are fixed throughout; they are
not freely fitted to the held-out frames. An odd-power interpretation is checked
for invertibility over the 100° half-angle domain and reported separately.

Acceptance needs ≥10% RMS reduction at both seams, improved medians with no worse
90th percentiles, complete baseline support, ≥6 observations from each lens at
each seam, and support on at least two held-out frames per seam. A lower aggregate
RMS alone is insufficient. The command always remains read-only, even if a future
experiment passes; GPU preview/export/marker consistency still needs checking
before integrating a new rendering mode.

## Timeline cross-checks

The first original and reference GPMF packets were byte-identical with matching
PTS/duration. To inspect the reference scene before choosing stationary regions:

```sh
tools/calibration/.venv/bin/python tools/calibration/validate_projection.py \
  --front /Users/doug/2018-12-28/100GFRNT/GPFR0640.MP4 \
  --back /Users/doug/2018-12-28/100GBACK/GPBK0640.MP4 \
  --reference /Volumes/External/rendered/VIDEO_0640.mp4 \
  --out /tmp/fusion-reference-scan --times 315 375 --contact-sheet
```

`--audio-check --audio-source /path/to/GPBK0640.WAV --times 0 240` produces a
bounded audio correlation cross-check. It reports null offsets for silent or
uncorrelated tracks. Encoder delays and ambisonic processing mean audio alone
cannot establish exact video-frame correspondence; the validator never changes
source sync offsets based on this check.

## Limits

The rendered reference may contain local parallax correction and blending.
Nearby rocks can therefore disagree with a global optical projection even with
correct intrinsics. No depth map is available. Strong scale evidence does not
establish every crop origin, center axis, Euler order, or transform direction.
Closely related rotation conventions can predict nearly identical rays for this
camera's near-180° lens rotation. Treat insufficient support as a failed
validation rather than enabling a model from one attractive image.

## Frozen-candidate follow-up (0640)

The selected hypothesis in `calibration-results/0640/metrics.json` was frozen;
no parameter search or retuning occurred. Additional rock regions at 180, 260,
and 350 seconds filled the weak Front/right support. They were combined with
the original held-out 315/375-second measurements, excluding the training frames.
The combined numerical gate passed. No manual suggestions were approved or
added: the heavily distorted review patches were not confident visual matches.

Reproduce the combined evaluation from its saved measurements:

```sh
tools/calibration/.venv/bin/python tools/calibration/validate_projection.py \
  --front /Users/doug/2018-12-28/100GFRNT/GPFR0640.MP4 \
  --back /Users/doug/2018-12-28/100GBACK/GPBK0640.MP4 \
  --reference /Volumes/External/rendered/VIDEO_0640.mp4 \
  --out /tmp/fusion-calibration-0640-fixed \
  --times 180 260 315 350 375 --training-times \
  --observations calibration-results/0640-fixed/landmarks.json \
  --fixed-candidate calibration-results/0640/metrics.json --affine-seams
```

To regenerate only the additional measurements, omit `--observations`, use
`--times 180 260 350 --roi-file tools/calibration/data/0640-rois.json`, and keep
`--fixed-candidate` and the empty `--training-times`. To combine independent
schema-2 measurement files, supply `--observations <first>` and
`--additional-observations <second> ...`. Only requested times are selected;
conflicting duplicate frames or metadata fingerprints fail explicitly.

`--write-ray-fixtures tools/calibration/data/0640-absolute-rays.json` records
bounded source-point inverse rays from the frozen candidate. Java export-map
and frontend marker/preview-math tests consume this shared SciPy-derived fixture.
Run `npm --prefix frontend run test:alignment` and the Maven native build for
those regressions. They verify projection math and correction composition;
they do not constitute a visual inspection of a running GPU viewport.
