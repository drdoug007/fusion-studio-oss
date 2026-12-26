# Clip 0640 reference and stabilization comparison

Inspected 26 December 2026.

## Reference footage

User-supplied reference: `/Volumes/External/rendered/VIDEO_0640.mp4`.
It is 3840 × 1920 H.264 equirectangular video, 29.97 fps, duration
2298.295972 seconds, with PCM audio and a GoPro `gpmd` metadata track.
Its spherical mapping header reports zero yaw/pitch/roll.

The first frame shows the same beach, people, trees and stairs as the currently
selected `0640` pair:

- `/Users/doug/2018-12-28/100GFRNT/GPFR0640.MP4`
- `/Users/doug/2018-12-28/100GBACK/GPBK0640.MP4`

This supports using it as a reference. Exact frame correspondence, any original
trim, and chapter joins are not yet established. Do not equate its timeline to
the entire six-chapter source recording solely from the filename.

The exported file has **no supported static `moov/udta/GPMF` lens block**.
The original Front file has the same camera calibration fingerprint as clip
0641: `79c121b6eb68989b1c25ebe980102283999b05b309b87d25cf480ce082ff2029`.
The first exported timed-metadata packet retains accelerometer, gyroscope and
exposure-related streams; no `CORI`/`IORI` orientation record was found in that
packet. This does not establish their absence from every packet in the export.

## Stabilization correction

The MCP capture at source time zero showed a strongly rotated panorama, while
the reference horizon was level. A code-level mismatch explained this:
Madgwick aligns gravity to world +Z, while the shader's vertical is +Y.

The filter now left-composes `Rx(-90°)` onto gravity-referenced orientations
before returning camera-to-world quaternions. The filter's internal math remains
Z-up; all consumers receive the same Y-up output. Gyro-only recordings without a
gravity reference preserve their initial camera frame instead of receiving an
unjustified fixed rotation. Antiparallel initial gravity is handled explicitly.

The 360 export conversion now reflects the shader's inverse-quaternion sampling
into FFmpeg's Y-down coordinates and extracts YXZ (`rorder=ypr`) Euler angles.
The named filter is correctly written as `v360@stab=…`, and `sendcmd` is placed
before it so commands affect frame zero. OverCapture's combined camera/gyro
rotation now follows the shader's matrix signs and the same FFmpeg sampling
convention.

Evidence:

- Synthetic upright, tilted and inverted gravity vectors map to renderer +Y.
- Clip 0640's initial measured gravity maps to renderer +Y within test tolerance.
- Matrix tests compare FFmpeg Euler ray rotation against shader inverse-quaternion
  rotation, including a gimbal-lock case.
- An FFmpeg integration test confirms first-frame command output is byte-identical
  to equivalent static rotation options.
- The rebuilt native sidecar successfully exported source range `[0, 0.1)` at
  2560 × 1280 with stabilization enabled. Its first frame is broadly level rather
  than sideways, consistent with the direction of the reference correction.

This fixes a coordinate boundary; it does not establish GoPro-equivalent dynamic
stabilization, IMU calibration, initial heading or row-dependent readout correction.

## Lens comparison after leveling

Two short native exports used identical original source files, source range,
stabilization and default geometry, varying only `lensMode`:

- nominal equidistant (`0`);
- experimental normalized metadata radial (`1`).

The metadata curve substantially changes the appearance of the cliff/stairs and
nearby people. Some structures that smear in the nominal output become more
recognizable, but ghosting remains, especially near the people. Neither output
matches the reference's seam quality, color processing or initial heading.
These are visual observations, not a measured reduction in correspondence error
or confirmation of the manufacturer's exact polynomial.

The later [original-source baseline investigation](calibration-results/0640-reference-baseline/REPORT.md)
supersedes any implication that stabilization is now factory-equivalent. It
isolates preparation and color signaling and measures a large, time-varying
global pose residual at 0, 180 and 375 seconds. Further optical tuning should
wait for validation of the distinct recorded gyro/accelerometer axis conventions.

Lens centers, crop origins, axis conventions and extrinsics still require
validation. No clip preset or lens-model default was changed during this isolated
export comparison. The running app must restart to load the new sidecar; no
preprocessing rerun is needed.

## Preprocessing and metadata

Preprocessing currently denoises, sharpens, resizes and optionally balances the
lens images; it preserves their original clocks and strips metadata from its
outputs. Keep extracting optical and IMU metadata from the **originals**. Preview
and export already retain those original paths separately from prepared image
paths. Do not bake geometric projection, guessed calibration centers or a fixed
stabilization rotation into prepared footage.

If future preparation crops or rotates pixels, it must record that pixel transform
so the original calibration can be transformed consistently. The current
aspect-preserving resize does not justify replacing calibration metadata with
values guessed from proxy dimensions.

Verification: frontend build passed; 10 frontend tests and 23 Java tests passed;
GraalVM native binary rebuilt and copied. Native short exports exercised both
lens modes, and their first frames were decoded and inspected without the GUI.

## Live MCP lens-model comparison

After restarting with MCP lens-mode selection, both models were captured at
Front/Back source time `0.0 s`. The starting mode was nominal; FOV was 195°,
feather 12°, Back yaw/pitch/roll zero, both source offsets zero, and both exposure
gains one. Only the lens mode changed during this comparison. MCP confirmed that
metadata radial was both selected and effective before its capture.

Enlarged crops show a mixed result. The stairs are more recognizable in metadata
radial mode, but nearby people remain ghosted/doubled at the other seam. Neither
model reproduces the reference's continuous geometry. This is not sufficient
evidence of an alignment improvement at both seams, so nominal mode was restored.
No FOV, rotation, timing, feather, or color changes were retained.

This comparison is visual at 1280×640 preview resolution. The reference's first
frame shows the same scene, but exact subframe timing and global orientation
registration remain unverified. No numerical correspondence-error reduction is
claimed. Further work should validate the polynomial, capture-to-video crop and
principal centers against stationary features rather than adopt the experimental
mode solely because one structure looks clearer.
