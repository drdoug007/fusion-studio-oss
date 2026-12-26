# Metadata lens comparison mode

Implemented 26 December 2026.

## Available comparison

Open **Stitch Calibration → Lens Model Comparison**:

- **Current model** uses the existing equidistant lens mapping.
- **Metadata radial (experimental)** uses independent Front/Back polynomial curves read from the original MP4s, normalized to the currently selected radius and FOV.

The selection saves with the clip preset and applies to GPU preview, 360 export, OverCapture export, and marker projection/inversion. Prepared files remain source images, so switching the model does not require regenerating prepared footage. Export maps have separate cache identities incorporating the metadata fingerprint and model revision.

No calibration is applied automatically. Files without supported metadata, mismatched Front/Back metadata, or FOV beyond the recorded domain cannot enable the metadata comparison. The synthetic pattern has no factory calibration block and continues to use the current model.

## What has been validated

The bounded reader walks MP4 box sizes, including extended sizes, to locate `moov/udta/GPMF`. It parses nested GPMF device/stream records and big-endian scalar/vector values without reflection or video decoding. It does not depend on file-specific byte offsets.

Reader checks include truncated/invalid box lengths, metadata size limit, invalid KLV lengths, duplicate fields/devices, non-finite numeric values, required field presence, and a monotonic candidate radial curve. The actual original pair reproduces the inspected coefficients and SHA-256 fingerprint:

```text
79c121b6eb68989b1c25ebe980102283999b05b309b87d25cf480ce082ff2029
```

Tests establish these properties of the experimental projection:

- A zero-angle ray maps to the currently selected center.
- The selected half-FOV maps to the currently selected radius.
- The normalized curve is monotonic within the supported angular domain.
- Inverting the curve recovers the angle to numerical precision.
- The marker inverse uses the same Y-up texture convention and aspect scaling as the projection shader.
- Missing metadata and unsupported domains do not become an automatic calibrated projection.

The existing marker geometry tests still pass. The native CLI and HTTP endpoint successfully read the actual pair. Short 2560 × 1280 current-model and metadata-mode exports both completed and decoded successfully using identical original frame ranges.

These are **reader and numerical consistency validations**, not proof of the original manufacturer's complete projection convention or of improved real-world seam alignment.

## Polynomial hypothesis and normalization

For coefficients stored as `[p0, p1, p2, p3]`, this mode explicitly tests:

```text
P(a) = a × (p0 + a × (p1 + a × (p2 + a × p3)))
radiusFraction(a) = P(a) / P(selectedHalfFov)
```

Angles in this candidate are radians. The curve is applied only within the recorded `MFOV` domain, provisionally treated as a half-angle in degrees. Its normalization removes the unresolved absolute polynomial scale and preserves the existing manually chosen center/radius. This is a conservative A/B hypothesis, not a claim that the factory polynomial has been completely reverse engineered.

The public [GoPro GPMF documentation](https://github.com/gopro/gpmf-parser#readme) describes a newer **DVID FOVL** `POLY` mapping from normalized image radius to world radians, with `PYCF`/`ZMPL` context. Our files instead have **FRNT/BACK** devices, four coefficients beginning near 1097, and no such FOVL context. Applying the newer documentation's equation directly would be unjustified. [ExifTool's public GoPro tag definitions](https://github.com/exiftool/exiftool/blob/master/lib/Image/ExifTool/GoPro.pm) identify polynomial values but do not settle this older model's equation or crop conventions.

## What remains deliberately unapplied

The reader exposes factory centers and shared geometry, but the mode does **not** substitute:

- `CTRX`/`CTRY` for the normalized image centers;
- `CALW/CALH` or `CAPW/CAPH` for encoded video dimensions;
- `ANGX/ANGY/ANGZ` for the current Euler corrections;
- `SHFX/SHFY/SHFZ` for a translation/parallax transform;
- IMU calibration for the existing stabilization model.

The active video's crop, sensor axis directions, angle units/order, and transform direction are not established by the available metadata alone. Mixing these assumptions into a radial comparison would prevent us from knowing which change helped or harmed the seam.

The original Fusion Studio executable did not supply a usable command-line reference render in this environment: the help invocation produced macOS pasteboard errors and exited. It was stopped; no reference output from that program is claimed.

## Comparing seam quality

1. Hold source timing, frame, color controls, feather width, and geometry fixed.
2. Pick the same stationary, distant features in both lens images. Spread pairs across both seams and several heights; avoid nearby subjects and waves while evaluating optical geometry.
3. The expanded source panel shows **Same-pair RMS: Current …° · Metadata radial …°**. Both values use exactly the same picked source coordinates and current geometry, without fitting. Lower is better for those picks.
4. Toggle models in Stitch Calibration and inspect the stitched shoreline. Compare several times in the clip; keep source sync unchanged during the model comparison.
5. If testing marker fitting afterward, record the unfitted comparison first. The fitter uses the active radial model and will reject markers outside its invertible domain.

Marker error is an evaluation of user-picked correspondences, not an automatic proof that all objects align. No metadata mode is automatically selected based on the score. A static lens model cannot remove depth-dependent parallax or incorrect source timing.

## CLI and verification

Inspect a recording without opening the GUI:

```bash
src-tauri/binaries/fusion-sidecar-aarch64-apple-darwin --inspect-calibration /path/to/GPFR0001.MP4
```

`GET /lens-calibration?front=…&back=…` reports availability, per-lens values, shared geometry, fingerprint, and an explicit experimental-status message. Pair comparison uses numeric lens/geometry values rather than requiring identical irrelevant metadata bytes.

Exports select the experimental mode with `lensMode=1`, using `sourceFront`/`sourceBack` originals when the image inputs are prepared files. The nominal mode is `lensMode=0` or omitted. Invalid metadata selection fails explicitly on export rather than silently producing nominal output. Preview displays a warning if a saved experimental selection becomes unavailable.

Verified in this implementation:

- 11 Java tests pass, including the actual original-file regression.
- 7 frontend projection/marker tests pass via `npm --prefix frontend run test:alignment`.
- `npm --prefix frontend run build` passes with no TypeScript errors.
- GraalVM native package built and executable copied into `src-tauri/binaries`.
- Native inspection, the local HTTP endpoint, and short exports exercised on the originals.

There is **no claim of a fully validated factory calibration or measured seam improvement yet**. The implemented mode provides a controlled comparison to gather that missing evidence while keeping the current model available.
