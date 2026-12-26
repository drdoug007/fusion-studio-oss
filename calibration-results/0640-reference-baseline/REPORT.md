# Clip 0640 — original-source factory-reference baseline

The baseline is isolated, but it does **not** yet reproduce Fusion Studio.
Do not tune the optical polynomial to compensate for the remaining global
orientation or color-look differences.

The subsequent [motion-axis validation](../0640-motion/REPORT.md) tested gyro and
accelerometer conventions. It found tilt improvements but heading regressions;
no candidate passed all three full-orientation checks, so no correction was enabled.

[Opening-frame comparison](comparison.jpg) · [Both seam regions](seams.jpg)

Rows are the existing GoPro reference MP4, our neutral original-source output,
neutral prepared output, and prepared output with the previously saved
Front 0.90 / Back 1.20 gains. Our rows have an exact half-width cyclic shift to
align the gross 180° heading difference. That shift changes no lens mapping.
These pictures are **not** fully pose-registered.

## Controlled baseline

- Original `GPFR0640.MP4` / `GPBK0640.MP4`, source time 0 s; no preparation.
- Experimental absolute metadata lens projection, 195° cutoff, 12° feather.
- Default centers/radii; no manual Back rotation or source-time offsets.
- Unity exposure, channel gains and saturation; no edge lift or adaptive seams.
- Existing Madgwick/export stabilization enabled; its residual is measured below.
- Exported three frames at 2560×1280, inspected at 1280×640.
- Reference is `/Volumes/External/rendered/VIDEO_0640.mp4`; supplied F1–F5
  screenshots corroborate the opening scene and available viewing settings.

`manifest.json` records actual source paths, metadata, parameters and sidecar hash.
The original media, prepared cache and live clip preset were not changed.

## What the comparison establishes

1. The original decoded lens frames already have a muted, flat-looking appearance.
   Bypassing preparation does not reproduce the saturated GoPro result. This is
   not evidence for a particular proprietary log curve or LUT.
2. The prepared pair introduces a much larger brightness discontinuity near the
   sun at this opening frame. Applying 0.90/1.20 partly compensates it, but that
   should not define the original-source baseline. Cached preparation was not
   overwritten or retrospectively removed.
3. Nearby people remain ghosted in the neutral original-source stitch. This
   demonstrates a remaining blending/parallax problem independent of preparation.
4. The global orientation still differs from the factory reference and changes
   over time. A fixed opening-frame rotation is not justified for the whole clip.

GoPro F1/F4/F5 show an equirectangular view. F2 is a virtual GoPro Wide view;
F3 is a Little Planet view with a 260° virtual FOV. That value is not a sensor
FOV and must not be substituted for the fisheye lens cutoff. GoPro groups six
chapters into 38:18, whereas these source files and the selected app preview
cover the first 420.42 seconds only.

## Global pose measurement

Mutual RootSIFT correspondences and a local affine consistency check match the
two rendered panoramas. A single proper 3D rotation is registered using two
fixed non-seam reference regions. The remaining regions do not enter that fit.
No images are warped, no lens coefficients are fitted, and no correction is
applied to the app. This diagnoses orientation; the aggregate errors are not
direct Front/Back seam-edge gaps and are not a new held-out optical-model test.

| Source time | All pairs | Pose-region pairs | Global rotation magnitude | RMS before | RMS after rotation, numerical only | Non-fit-region RMS after |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 0 s | 2569 | 446 | 11.59° | 9.01° | 0.266° | 0.287° |
| 180 s | 2034 | 582 | 69.91° | 61.82° | 0.301° | 0.298° |
| 375 s | 1436 | 450 | 39.20° | 29.12° | 0.323° | 0.284° |

Observations and rotation matrices are in `pose.json`, `180/pose.json` and
`375/pose.json`; later comparisons are in the corresponding directories.
Same-time decoded content matches strongly, although these measurements do not
establish exact subframe synchronization or eliminate near-field parallax.

A concrete convention issue needs investigation: the first timed GPMF packet
labels `STNM` as **Gyroscope (z,x,y)**, while the accelerometer label is
**Accelerometer (up/down, right/left, forward/back)**. `MadgwickAHRS` currently
uses the same `(v1,v0,v2)` swap for both. The labels differ, so that shared mapping
must be validated, including signs and handedness, before applying another
stabilization fix. The correct camera-body transform cannot be asserted solely
by relabeling these channels. No speculative gyro change was applied here.

## Verified export color-signaling correction

Before this change, the YUV420 VideoToolbox export carried a **GBR** matrix and
full-range flag. The final RGB processing stages reached the encoder through
implicit conversion, inheriting incompatible frame metadata. Both 360° and
OverCapture exports now explicitly convert RGB working pixels to limited-range
BT.709 YUV420 and set matching matrix, transfer, primaries and range metadata.
This is not a creative GoPro grade.

The real-clip outputs now probe as `yuv420p`, `color_range=tv`, and BT.709 matrix,
transfer and primaries. `ExportColorTest` also encodes actual VideoToolbox color
bars, verifies those tags, decodes them and checks RGB preservation away from
chroma-subsampling edges. All 30 Java tests passed; the frontend build passed,
and the native executable was rebuilt and copied.

The originals have conflicting stream/frame range indications: stream-level
probing reports `tv`, while decoded first frames report full-range `pc` and
`yuvj420p`. Evidence is saved in `decoded-color-tags.json`. Input range was not
forcibly overridden to guess a look. The selected prepared files report
full-range BT.709, recorded in `prepared-color-tags.json`.

## Product changes and limits

The **Using Prepared / Using Raw** header badge is now a button that toggles
the existing source preference. Its tooltip explicitly states that this affects
preview **and exports**. No preference or calibration was automatically changed.
The original preprocess toggle remains available.

This work did not fix the live WKWebView pending-seek issue. Isolated native
exports successfully sought to 180 and 375 s, allowing this comparison to proceed.
No claim of live adaptive-seam playback or flicker validation is made.

## Next validation

Keep the original neutral source path as the diagnostic baseline. Validate gyro
channel order/signs and camera-body coordinates against the reference over time
before changing optics. To isolate the separate color-look difference, a matching
opening-second Fusion Studio render using **Color → Flat**, neutral color sliders
and **Full Stabilization** would be useful alongside the existing GoPro-color
reference. A screenshot is not enough to recover the manufacturer's color LUT.

## Reproduce

Use the isolated Python environment documented in `tools/calibration/README.md`:

```sh
tools/calibration/.venv/bin/python tools/calibration/capture_reference_baseline.py \
  --front /Users/doug/2018-12-28/100GFRNT/GPFR0640.MP4 \
  --back /Users/doug/2018-12-28/100GBACK/GPBK0640.MP4 \
  --reference /Volumes/External/rendered/VIDEO_0640.mp4 \
  --out /tmp/fusion-0640-baseline --compare-prepared
tools/calibration/.venv/bin/python tools/calibration/measure_baseline_pose.py \
  /tmp/fusion-0640-baseline
```

For later points, use `--time 180` or `--time 375`, omit `--compare-prepared`,
choose separate output directories and run the pose command on those directories.
The capture command starts and terminates only its own authenticated diagnostic
sidecar; it neither uses nor changes the live MCP session.
