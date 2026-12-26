# Clip 0640 projection-convention validation

Result: **NUMERICAL GATE PASSED**.
The application and clip presets were not changed by this read-only validation.

Implementation follow-up: an opt-in `lensMode=2` now implements this candidate.
Nominal remains the default; no live clip preset was switched. Preview lookup
math, export coordinates and marker inversion pass shared independent ray-fixture
tests. A live GPU seam inspection is still outstanding. Patch sheets were
reviewed but too distorted for confident manual approval; **no manually approved
matches were added**. All errors below use the documented automatic matcher.

## Data and method

Original/reference paths and the metadata fingerprint are recorded in `metrics.json`.
Training times: [] seconds.
Held-out validation times: [180.0, 260.0, 315.0, 350.0, 375.0] seconds.
3 explicit hypothesis entries were evaluated, including the nominal
and normalized-metadata controls.
The prior candidate was frozen by its recorded parameters and fingerprint; no candidate search or retuning occurred in this follow-up.
Coefficients were read from the originals and were not fitted to validation frames.

Bounded grayscale frames are contrast-normalized for RootSIFT matching. Affine
border-feature augmentation is True. The detector
performs local affine feature measurements; no spherical panorama is rendered or
warped on the CPU. Mutual descriptor matching and a leave-one-out local affine
check reject isolated mismatches independently of calibration hypotheses.

Reference rigid pose is fitted per frame using non-seam landmarks. Evaluation
uses disjoint seam sectors within 20 degrees of the nominal camera-body seam
planes. These sectors move on screen with stabilization. Candidate selection
uses training-frame reference angular RMS only. The table below evaluates the
same supported landmarks under all three listed models. Unsupported inverse rays
are reported separately; they are never assigned a fabricated numerical error.
Pixel-center coordinates use `(OpenCV coordinate + 0.5) / dimension`.

## Measured held-out angular error

| Seam | Common landmarks | Nominal RMS | Normalized metadata RMS | Best candidate RMS |
| --- | ---: | ---: | ---: | ---: |
| Left | 427 | 14.7586° | 5.8793° | 0.2556° |
| Right | 184 | 15.3893° | 6.2635° | 0.3120° |

Frozen prior candidate: `absolute_capture__encoded_x_calibration_y_up__XYZ`.
Per-lens and per-frame support are in `comparisonOnCommonLandmarks` in `metrics.json`.
The comparison is against the rendered reference, not a direct Front/Back marker
RMS. Shared-reference source pairs were too sparse to serve as the primary metric.

## Acceptance decision

- All numerical acceptance checks passed; this command never applies app changes.

Acceptance requires at least a 10% RMS reduction at **both** seams, an improved
median without a worse 90th percentile, complete support for baseline landmarks,
at least six points from each lens per seam, and support on at least two held-out
frames per seam. A lower aggregate error alone does not satisfy this gate.

## Interpretation and limits

The promising candidate uses the polynomial in absolute capture-pixel units:
`P(a) = a * (p0 + a * (p1 + a * (p2 + a * p3)))`, with `a` in radians.
This differs from normalizing it to an assumed 0.453-width circle. The selected
candidate's exact center, scale and rotation assumptions are in `metrics.json`.
They are hypotheses; selecting the best training entry does not establish a
unique manufacturer convention. Closely related Euler orders/directions may be
indistinguishable at diagnostic resolution.

The first retained source/reference GPMF packet was byte-identical with matching
PTS/duration, corroborating the start timeline. This does not independently prove
identical subframe video selection. Audio checks suggested small encoder/track
latencies and did not justify changing source sync controls. The original factory
metadata remains in the source files; preprocessing was not used or rerun.

Reference footage may contain depth-dependent parallax warping and local blending.
Nearby cave surfaces therefore cannot by themselves establish a global optical
model. Stationary reference regions were chosen from contact sheets before the
final fit; the region manifest is `tools/calibration/data/0640-rois.json`.

## Audit and reproduction

- `metrics.json`: exact errors, support counts, training selection, acceptance
  reasons, source paths, metadata fingerprint, validator hash, observation hash.
- `landmarks.json`: measured pixel coordinates and the original metadata profile.
- `tools/calibration/README.md`: installation, unit tests and exact validation CLI.

This result supports further work on the absolute scale interpretation. It does
not authorize automatically enabling an unvalidated factory projection.
