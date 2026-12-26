# Camera calibration found in the original Fusion MP4s

Inspected: 26 December 2026.

Implementation follow-up: a bounded reader, CLI inspection command, and opt-in radial comparison mode now exist. See [Metadata lens comparison mode](CALIBRATED_LENS_MODE.md) for what was numerically validated and which factory coordinate conventions remain unresolved. The inspection findings below describe the source data; the newer comparison mode does not apply the unverified absolute centers or extrinsics.

## Result

**Yes: the recordings contain structured, persistent calibration metadata for both lenses, and our application currently ignores it.** This is a credible source for improving the nominal lens model and seam geometry. No improvement has yet been measured, and the coordinate conventions must be validated before these values drive rendering.

The data is in **`moov/udta/GPMF`**, not just the timed `gpmd` telemetry track. Searching only the gyro/accelerometer packets misses it. `ffprobe`'s ordinary metadata summary also does not expose its contents.

## Files checked

All paths below are relative to `/Users/doug/2018-12-28/`.

| File | Inspection |
| --- | --- |
| `100GFRNT/GF010641.MP4` | Container layout, static GPMF block, decoded lens/geometry fields, first timed telemetry packet |
| `100GBACK/GB010641.MP4` | Container layout, static GPMF block, comparison with Front, first timed telemetry packet |
| `100GFRNT/GPFR0641.MP4` | Static GPMF block compared with the above pair |
| `100GFRNT/GF020641.MP4` | Static GPMF block compared with the above pair |

The `GPMF` atom is **829 bytes including its 8-byte MP4 header**. Its 821-byte payload is identical in all four files, with SHA-256:

```text
79c121b6eb68989b1c25ebe980102283999b05b309b87d25cf480ce082ff2029
```

This establishes repeatability across both lens files and three Front chapters of this recording. It does not establish that the calibration is unique to this physical camera; confirming that would require a recording from another Fusion.

Both primary MP4s report firmware `FS1.04.01.80.00`. Their video is 2704 × 2624 at 30000/1001 fps. The container also has a `LENS` atom, but the inspected atom holds identifier-like text and padding rather than the numeric lens model described below.

## Static GPMF structure

The payload contains nested `DEVC`/`STRM` records with these explicit device names:

1. `Geometry Calibrations`
2. `IMU Calibrations`
3. `Back Lens` — device identifier `BACK`
4. `Front Lens` — device identifier `FRNT`

Lens model fields use GPMF type `d`, big-endian IEEE-754 64-bit doubles. `POLY` has a 32-byte structure containing four doubles. Geometry dimensions use type `L`, unsigned 32-bit integers. Field names and raw numeric decoding are established; their mathematical interpretation is a separate question.

## Decoded per-lens values

Values are rounded for readability. Polynomial coefficients are listed in **stored order**, without assuming ascending/descending powers or the polynomial's input/output units.

| Field | Front Lens | Back Lens |
| --- | ---: | ---: |
| `POLY[0]` | 1097.605377594686 | 1097.052571093273 |
| `POLY[1]` | −66.334574276357 | −68.099489445275 |
| `POLY[2]` | 22.838836935347 | 24.686870932192 |
| `POLY[3]` | −34.405092495184 | −34.881764127917 |
| `CTRX` | −249.033516296106 | −277.405317688542 |
| `CTRY` | 3.581090861534 | 6.278283082094 |
| `MFOV` | 100.0 | 100.0 |

Each lens block also includes `LCTO`, `LCTR`, `HCTO`, and `HCTR`, each carrying three unsigned 16-bit values. These were located but not assigned a meaning. They should be preserved by a future parser rather than silently discarded or guessed.

For reproducibility, the Front `POLY` value bytes are:

```text
4091266be81aaba2 c0509569aa39c24e 4036d6be0473fdc3 c04133da122555b9
```

The Back `POLY` value bytes are:

```text
40912435d5325949 c051065e08fa7024 4038afd6c5fe55f4 c04170dda59e1803
```

**Interpretation:** independent optical models and center parameters are present. Their values differ between lenses. `CTRX`/`CTRY` are not normalized 0–1 image coordinates. `MFOV = 100` must not simply replace our current 195-degree full-FOV setting: whether it is a half-angle and how it relates to the active crop are not yet established.

## Decoded shared geometry values

| Field | Recorded value |
| --- | ---: |
| `SHFX` | 16.023357847807 |
| `SHFY` | 0.482494248456 |
| `SHFZ` | 33.821003383027 |
| `ANGX` | −0.179288748286 |
| `ANGY` | 180.003298896375 |
| `ANGZ` | 0.254478973223 |
| `CALW` | 4000 |
| `CALH` | 3000 |
| `CAPW` | 3104 |
| `CAPH` | 3000 |
| `SIZW` | 6.2 |
| `SIZH` | 4.65 |

The geometry block also contains `WEWC` and `HEHC` records. Their meaning is not established by this inspection.

`ANGY` being close to 180 is consistent with opposite-facing lenses. The other angle-like fields suggest small departures from nominal alignment, but **units, rotation order, handedness, and transform direction remain unverified**. The shift-like fields may describe a physical baseline; their units and reference frame remain unverified too.

Most importantly, the recorded calibration/capture dimensions differ from the encoded video dimensions. The transformation from the calibration coordinate system to the active 2704 × 2624 video image must account for cropping/scaling and axis conventions. Dividing `CTRX` by the video width or converting `ANGX/Y/Z` directly into our existing Euler controls would be premature.

## IMU calibration also exists

The `IMU Calibrations` block contains `ACLS`, `ACLB`, `GYRB`, `ORNT`, and `TMPC` records. These names suggest accelerometer scale/bias, gyro bias, orientation, and calibration temperature. Their presence is confirmed; this review did not validate the units or orientation convention, and did not apply them to stabilization.

The first Front timed `gpmd` packet contains sensor streams including accelerometer, gyroscope, magnetometer, ISO gain, and shutter data. The first Back timed packet inspected contains ISO gain and shutter data. This distinction reinforces the need to treat **static calibration** separately from **time-varying telemetry**; it is not a claim about every packet in the files.

## What the current application misses

- [GpmfExtractor.java](sidecar-java/src/main/java/com/fusionstudio/sidecar/gpmf/GpmfExtractor.java) locates the timed `gpmd` track for telemetry. Its container walker does not currently load the static `moov/udta/GPMF` calibration block.
- Its telemetry decoder extracts GYRO/ACCL and scale values; it does not expose these named lens/geometry calibration records.
- [fusionStitch.frag.glsl](frontend/src/shaders/fusionStitch.frag.glsl) uses a nominal equidistant angle-to-radius mapping, adjustable centers/radii, a shared FOV, and a global Back rotation.
- [StitchMapGenerator.java](sidecar-java/src/main/java/com/fusionstudio/sidecar/render/StitchMapGenerator.java) uses corresponding nominal geometry for export.
- The marker fitter assumes that same projection model. A full calibration integration must update its forward/inverse mapping too.

This means the project is currently tuning an approximate lens model even though the originals carry richer calibration data.

## Can we use this to improve the seams?

**Likely yes, especially for distant features and systematic geometry errors.** The most promising change is to use independent calibrated radial projection and principal centers for Front and Back, followed by the validated relative lens rotation. User adjustments should remain as small corrections on top of that baseline.

This will not, by itself, resolve a wrong source-frame offset, a moving subject shown at different instants, or depth-dependent parallax between the lenses. A static lens model cannot align all near and far subjects perfectly at once. The existing independent source timing controls should remain separate from optical calibration.

### Recommended next implementation

1. Add a bounded, reflection-free static calibration reader for `moov/udta/GPMF`. Return typed lens/geometry values, provenance, and explicit unsupported-field information. Preserve the existing fallback for files without valid calibration.
2. Establish the polynomial convention, center origin, capture-to-video crop mapping, and relative rotation conventions using format documentation and controlled reprojection checks. The recorded values are evidence, not a sufficient specification on their own.
3. Implement an optional calibrated projection consistently in preview, exports, marker projection/inversion, and synthetic diagnostics. Keep GPU projection rules intact.
4. Compare nominal versus calibrated output on stationary distant features at both seams and several image heights. Report angular/pixel correspondence error with source frames held fixed.
5. Apply calibration automatically only after those checks pass. Preserve user overrides and provide a clear nominal/calibrated comparison.

**Acceptance criterion:** a reduction in correspondence error across both seams, without introducing a systematic preview/export discrepancy. A visually smoother blend alone is not proof of improved geometry.

## Inspection method and limits

Used existing command-line tools: `ffprobe` container traces and stream summaries; `ffmpeg` to copy the first timed metadata packet without decoding video; `dd`/`xxd`/`od` to inspect and decode the small static block; and `cmp`/`shasum` to verify repeatability. No exploratory program or test harness was created. Original MP4s were opened read-only and were not modified.

Byte ranges were located from each inspected file's container layout. These offsets are **file-specific inspection details**, not a proposed parser design. A production reader must walk MP4 boxes and GPMF record boundaries rather than hardcode offsets.

This review establishes that usable-looking lens calibration is present and omitted from our current model. It does not establish the complete model convention or demonstrate an actual seam-quality improvement yet. Application code and the native sidecar were not changed or rebuilt.
