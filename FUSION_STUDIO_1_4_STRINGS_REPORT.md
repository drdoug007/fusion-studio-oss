# Fusion Studio 1.4 strings: findings and feature gaps

Date: 25 December 2026  
Source: `/Users/doug/Downloads/fs_strings.txt` — 124,214 lines  
Reported extraction: `strings /Applications/Fusion\ Studio\ 1.4.app/Contents/MacOS/FusionStudio`  
Embedded version: `1.4.0.302`, build identifier `(a5ab95f)` (lines 109–110).

## Main finding

Yes. The most useful evidence concerns **per-camera optical calibration, local parallax correction, multiband blending, and sensor/video timing**. These are substantial differences from our current global FOV/rotation adjustments and feather blending. They are more relevant to the troublesome shoreline seams than adding further color controls.

The dump also exposes help strings for a command-line interface, including a manual synchronization option. It does **not** establish the correct synchronization offset for our footage. The earlier conclusion that a 28-frame correction was visually proven should not be treated as settled.

**Follow-up, 26 December 2026:** direct inspection of the original MP4s found static `moov/udta/GPMF` calibration containing separate Front/Back polynomial and center values plus shared geometry and IMU calibration. See [Camera calibration inspection](MP4_CAMERA_CALIBRATION_INSPECTION.md) for decoded values, cross-chapter verification, and the remaining coordinate-convention questions. This confirms metadata presence; it does not yet prove rendering improvement.

## Scope and confidence

This report compares the supplied text with the current working tree, including the independent Front/Back timing controls just added. It does not execute the original application, inspect additional application resources, or change rendering behavior.

References such as **S:133** mean line 133 of `fs_strings.txt`, not a binary address or source-code line. A strings dump can contain live features, unused code, bundled libraries, help text, shader text, and old identifiers. Nearby lines are not necessarily one continuous declaration.

- **Strong evidence:** explicit application help or application-specific settings and diagnostics.
- **Supporting evidence:** application-specific class names, shader resource names, and parameter names.
- **Unconfirmed:** exact algorithms, parameter units, enum mappings, file formats, active UI availability, and compatibility until separately checked.

## Prioritized comparison

| Area | Evidence in the dump | Current project | Recommendation |
| --- | --- | --- | --- |
| Lens calibration | `Geometry Calibrations`, Front/Back lens labels; separate focal, distortion, center, and rotation uniforms | Adjustable centers/radii and Back rotation; shared FOV; nominal equidistant lens projection | Highest priority: inspect calibration metadata in our own recordings and support independently calibrated lenses |
| Local parallax correction | Explicit disabled and discrete/continuous modes; cost-map and warp-processing names | Global geometry fit and subject-distance presets; no local disparity warp | Highest priority after timing/calibration: optional local seam warp with an Off mode |
| Synchronization | `synchro`, “synchronization shift between back and front videos,” integer validation | Independent Front/Back source advances, frame-step controls, diagnostic `tmcd` counters | Verify against shared moving features across multiple times; keep metadata and applied correction distinct |
| Blending | Explicit multiband default; spherical Laplacian shader names | Smooth feather blend | Add optional multiband blending after correspondence is correct |
| IMU/video timing and calibration | Calibration-file options, timestamp diagnostics, shutter data, ERS/readout identifiers | GYRO/ACCL extraction and Madgwick orientation; simplified sample timing | Audit sensor timing, axis mapping, bias/scale, and camera-to-IMU calibration |
| Spatial audio | Stereo, ACN, and FuMa output choices | Finds four-channel WAV; exports a stereo downmix | Add a verified spatial-audio preservation option and explicit channel convention |
| Chaptered recordings | `<chaptered>`, `<chaptered_mp4>`, Separate Video Chapters setting | Pairs chapter files, exposes them as separate clips | Add logical multi-chapter recordings and continuous export |
| Editing/export formats | Application-specific CineForm, ProRes, H.264 and H.265 names and presets | HEVC VideoToolbox export | ProRes editing output is a useful next format |
| Photos and image sequences | Photo/Multishot, JPEG/TIFF, numbered output names | MP4-oriented scan and export | Useful later; lower priority than reliable stitching |
| Queue controls | Pause/resume/cancel queue labels | Sequential batch operations and cancellation between clips | Consider resumable jobs and clearer in-flight cancellation |

## 1. Optical calibration is a more promising next step than more FOV presets

**Evidence:** S:377 references `getGeocalData`; S:385–388 name Geometry Calibrations, Back Lens, Front Lens, and IMU Calibrations. S:859–868 include separate `master_R`, `master_focal`, `master_k1k2k3`, `master_uvp0`, and corresponding slave values. S:3156 contains a calibration diagnostic header with camera position, quaternion, focal/center parameters, and distortion terms.

These names support separate lens models and extrinsic calibration. They do not disclose the coefficients for this camera, their storage layout, or the exact distortion equation. The diagnostic camera-position fields also do not prove how translation is used in the active stitcher.

Our [preview shader](frontend/src/shaders/fusionStitch.frag.glsl) maps angle to radius with a nominal equidistant model. [StitchMapGenerator](sidecar-java/src/main/java/com/fusionstudio/sidecar/render/StitchMapGenerator.java) uses matching nominal geometry for export. The adjustable center/radius fields help, but they do not represent a full independently calibrated lens-distortion model.

**Useful work:** inventory metadata in the original MP4s for optical and IMU calibration; validate any interpretation against public format documentation and known correspondences. Keep the existing defaults as a fallback. Apply any supported lens model consistently to preview, export, synthetic-pattern generation, and marker fitting.

**Expected benefit:** distant shoreline features should align more consistently across the image instead of requiring a compromise that fixes one seam location and worsens another.

## 2. Real parallax compensation differs from our distance presets

**Evidence:** S:133–140 contains the synchronization description followed by parallax modes, including `0 Disabled`, `1 Discrete+Continuous`, `2 Discrete`, and `D.WARP`. S:953–969 names discrete/continuous cost-map diagnostics, overlap images, disparity limits, and descriptors. S:118585–118688 includes cost-map, band-reprojection, discrete-solver, and continuous-solver types.

This strongly supports local image-correspondence/warping machinery. It is not enough to reconstruct the precise solver or conclude that it is conventional optical flow. The nearby mode lists have conflicting/repeated numbers, so they should not be copied as a definitive enum specification.

Our distance presets alter global FOV, Back yaw, and feather width. Numerical marker fitting optimizes global geometry. Neither can align objects at several depths simultaneously when the lenses have different optical centers.

**Useful work:** add an optional, bounded local seam correction with confidence checks and temporal consistency. Provide an actual **Off** mode for comparison. Keep reprojection and warp application on the GPU under the project architecture rules.

**Important distinction:** physical parallax cannot be switched off, but a software parallax-compensation stage can. The current UI message “Parallax cannot be disabled” should eventually explain that distinction.

## 3. The sync strings do not resolve our timing dispute

**Evidence:** S:105 says the synchronization shift must be an integer. S:132–133 names `synchro` and describes a shift between Back and Front. S:128–131 provides `firstFrame` and `lastFrame` controls. Sensor-processing diagnostics also mention inconsistent or non-overlapping timestamps (S:3090–3168).

Together, these suggest a frame-oriented synchronization workflow. They do **not** state the shift's sign, prove its unit, prove that `tmcd` represents exposure time, or explain whether chapter boundaries and thumbnails share one time origin.

Our current controls independently advance each original source by 0–1 second, with 29.97-fps frame-step buttons. They save per clip and feed preview/export timing; prepared media retain their original clocks. The `tmcd` difference is diagnostic rather than an automatic correction. Preview proxies now come from the MP4 masters rather than LRVs.

**Useful work, in order:**

1. Compare the same moving feature in overlapping lens regions at several positions in the clip, using original decoded frame numbers.
2. Record the selected frame pair, relative difference, source PTS, and actual frame rate. Avoid treating a 29.97-fps step as universal: the dump also lists 25/50/60-fps modes (S:513–520).
3. Distinguish a constant offset from drift, chapter discontinuities, lens distortion, and depth parallax.
4. Validate any LRV-to-master frame mapping independently before restoring LRV acceleration.

**Acceptance criterion:** one chosen correction must improve shared motion at multiple times. A matching shoreline or matching timestamp labels alone is insufficient.

## 4. Multiband blending could reduce visible exposure seams

**Evidence:** S:75–78 explicitly lists Multiband as the default blending mode and Master/Slave-only alternatives. S:808 names `nbMultibandLevelsBelowMax`. S:1169–1181 names spherical Laplacian rescale/meld shader resources.

Our preview uses a smooth angular feather, and `stitchFilterChain` in [Main.java](sidecar-java/src/main/java/com/fusionstudio/sidecar/Main.java) uses remapping and an alpha overlay. This is not a multiband blend.

**Useful work:** retain feathering as the fast baseline and evaluate an optional GPU multiband path. Low-frequency exposure transitions may improve while preserving detail, but blending will not fix wrongly timed subjects or incorrect geometry. Front-only, Back-only, and difference views would also make diagnosis easier.

## 5. Stabilization includes more than integrating gyro samples

**Evidence:** S:61 mentions fallback when IMU calibration is absent; S:84–85 and S:157–162 expose stabilization input/calibration/dump paths. S:66 says `Compute ERS track`; S:813–815 names quaternions and `readoutTimeFraction`. S:3156 lists gyro bias, accelerometer bias/scale, and camera calibration fields. S:3160–3168 references sensor/video CSVs, missing shutter data, and non-overlapping GPMF/video timestamps.

ERS/readout terminology suggests electronic rolling-shutter compensation, but the strings alone do not prove the implementation or that every mode uses it.

Our [GpmfExtractor](sidecar-java/src/main/java/com/fusionstudio/sidecar/gpmf/GpmfExtractor.java) distributes sensor samples within metadata-sample durations and primarily decodes GYRO/ACCL plus scale. [MadgwickAHRS](sidecar-java/src/main/java/com/fusionstudio/sidecar/gpmf/MadgwickAHRS.java) uses fixed axis remapping and a basic accelerometer/gyro filter. It has no comparable camera-specific calibration loader or row-dependent readout correction.

**Useful work:** validate timestamps and coordinate conventions before adding smoothing; inspect available sensor calibration and shutter/readout metadata. Treat rolling-shutter correction as a separate later feature.

## 6. Other useful gaps

- **Spatial audio:** S:94–97 explicitly offers Stereo, ACN, and FuMa. Our export currently downmixes with `pan=stereo` and loudness normalization. Preserving four channels requires verified channel order, normalization, container metadata, and playback tests; merely keeping four channels is insufficient.
- **Chapters:** S:339–340 and S:598/607 support chapter-aware input and an export preference. `handleScan` currently pairs chapter names without joining the complete recording. A logical-recording layer should check missing/mismatched chapters, audio continuity, and sensor time continuity.
- **Editing codecs:** S:557–560 names full-resolution CineForm 422 High and ProRes 422 presets. A selectable ProRes MOV export is a practical enhancement; the dump does not establish available encoder licensing or performance on this Mac.
- **Photos/multishot:** S:481–520 and S:530–532 support photo/multishot workflows and numbered PNG/TIFF/JPEG output names. This is a broader product feature rather than a fix for current video alignment.
- **Color pipeline:** S:86–92 separates pre/post-stitch IQ processing; S:227–234 lists temperature, tint, global/local contrast, flat mode, and AWB. S:1190–1248 includes AWB diagnostics and temporal-smoothing parameter names. Our lens gains, saturation, median matching, denoise, and sharpening cover part of this, but do not establish parity with the original GoPro Look.
- **Diagnostics:** S:172–178 exposes `exportGpmf`, extra debug images, profiling, and benchmarks. Our diagnostic bundles are already useful; adding frame IDs, PTS, sync settings, sensor timing summaries, and calibration provenance would make them substantially better for this investigation.
- **Command-line comparison:** S:111–180 contains application-specific help strings. A separately verified, non-destructive invocation of the original app could provide reference renders. This report does not assume a working invocation syntax or run the app.

## Recommended implementation order

1. **Establish timing ground truth** with moving features, actual FPS, and repeatable original-frame comparisons. Preserve manual overrides.
2. **Inspect camera calibration metadata** and improve independent lens geometry. Verify preview/export agreement before further fitting.
3. **Evaluate optional local parallax compensation** with an Off mode and temporal checks.
4. **Add multiband blending** once timing and correspondence are reliable.
5. **Improve calibrated sensor timing/stabilization**, then consider rolling-shutter correction.
6. **Add spatial-audio preservation, chapter grouping, and ProRes export** as separate product improvements.

## Documentation corrections identified

The implementation has moved ahead of [README.md](README.md) and [TODO.md](TODO.md). Both still describe automatic `tmcd`/`-itsoffset` synchronization and preferred LRV proxy generation. Those statements no longer describe the current manual, independent Front/Back source offsets and master-derived proxies. Some source comments are stale for the same reason.

The roadmap should distinguish **global subject-distance presets** from **local parallax compensation**. They are not equivalent capabilities. These documentation issues are recorded here; the existing files were not edited as part of this report.

## What this file cannot tell us

It supplies no validated optical coefficients for Doug's camera, no established GPMF calibration schema, no reliable synchronization sign convention, and no proof that every listed feature is active in the shipped UI. Generic codec/library names are weaker evidence than application-specific help and presets. Most of the dump is library/runtime material and is not a useful feature backlog.

No application code was changed for this review. Verification consisted of checking the cited text and comparing the relevant current source paths; no application build was needed for this Markdown-only report.
