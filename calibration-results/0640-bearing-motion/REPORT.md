# Clip 0640: separating translation from rotation

Previous visual-motion work was committed as `fb9d123` before this experiment.
No application settings, projection, stabilization, source sync, color gains or
saved calibration were changed. No live MCP mutation or native rebuild was
needed: these changes are confined to offline numerical diagnostics.

## Result

Separating translation direction from rotation reduced Front/Back rotation
disagreement in 12 of 14 paired intervals. The median fell from **2.554° to
0.684°**. This is cross-lens rotation consistency, **not improvement against the
Fusion Studio render**, and does not establish true camera rotation by itself.

| Interval start | Rotation-only disagreement | Translation-separated disagreement |
|---|---:|---:|
| 0.000 s | 0.274° | 0.253° |
| 0.501 s | 1.028° | 0.517° |
| 1.001 s | 0.422° | 0.738° |
| 29.997 s | 2.467° | 0.640° |
| 30.497 s | 1.959° | 0.729° |
| 30.998 s | 2.316° | 0.521° |
| 180.013 s | 0.481° | 0.072° |
| 180.514 s | 2.640° | 3.610° |
| 181.014 s | 11.125° | 10.504° |
| 329.996 s | 3.244° | 0.602° |
| 330.497 s | 6.203° | 0.813° |
| 330.997 s | 3.857° | 0.871° |
| 375.508 s | 12.464° | 0.456° |
| 376.009 s | 15.278° | 0.810° |

Only **375.508 s** passes all per-lens reliability checks and the unchanged 0.5°
cross-lens agreement screen. There are no supported training epochs and one
supported validation epoch. No gyro candidate is promoted. The full reference
comparison at 0, 180 and 375 s is therefore **not evaluated for a new correction**;
its gate remains unpassed and production stabilization remains unchanged. The
earlier rejected orientation candidates are not reconsidered from these scores.

The substantial reductions are consistent with camera translation biasing many
rotation-only fits. Remaining differences can also reflect tracking errors,
moving features, limited angular coverage or residual optical-model errors;
this experiment does not isolate every source.

## Model and safeguards

The model is `depthB * bearingB = R * (depthA * bearingA) + t`.
It fits `E = [t]× R` from calibrated spherical bearings, including bearings behind
the optical equator. The first-to-second ray transform is `R`; the relative
body-to-world camera orientation is `Rᵀ`. Translation is a **unit direction with
unknown scale**, independently estimated at each lens center. A lens baseline,
body translation or metric depth is not inferred.

The existing frozen absolute metadata projection converts saved source points
to rays. No image projection, warping, lens retuning or reference-render fitting
occurs. All available saved tracks are considered, not just the earlier
rotation-only inliers. The missing paired interval near 375.008 s remains absent;
the previous collector did not preserve a paired fit there.

For each lens:

- A deterministic one-quarter track holdout is reserved before fitting.
- Eight-point essential-matrix RANSAC and robust five-parameter refinement fit
  training tracks with a 0.15° spherical Sampson threshold. This residual
  approximates epipolar angular correction, not full ray reprojection error.
- Spherical cheirality selects among four essential-matrix decompositions using
  positive distances along both rays, rather than a pinhole positive-Z rule.
- Support requires at least 40 training inliers and at least 12 held-out inliers,
  with at least half the held-out tracks satisfying the epipolar threshold.
- Positive-depth support must reach 85%, and median positive-depth parallax must
  exceed 0.25°.
- A robust homography explaining at least 90% of training epipolar inliers within
  0.25° flags a planar/rotation-only ambiguity. Such scenes may permit useful
  rotation estimates with additional constraints, but are conservatively rejected
  here rather than treated as independent evidence of translation.
- Eight independently reinitialized subset refits must have a 95th-percentile
  rotation deviation no greater than 0.5°. This is a stability diagnostic, not a
  calibrated confidence interval. Nearly collinear angular support is rejected.

Front and Back fits remain independent. They must agree within 0.5° before the
interval can enter the gyro comparison. Gyro selection additionally requires
support in three distinct training epochs and two distinct validation epochs;
adjacent half-second intervals cannot substitute for separated times.

Several low-disagreement intervals fail the planar-scene or weak-parallax screen.
Some intervals around 330 s have ambiguous depth signs and unstable subset fits.
The very large disagreement at 181 s remains despite individually supported
fits, demonstrating why local fit support alone is insufficient.

The support thresholds were fixed before this run. They were not loosened to
produce an accepted correction. Point holdout does not make nearby corners or
adjacent frames statistically independent.

## Recommended next step

Broaden spatial feature coverage and compare several temporal baselines, with
explicitly reviewed static scenery. Where a single plane dominates, evaluate
the alternative homography motion solutions jointly against both lenses and
temporal continuity rather than assuming a unique essential pose. Preserve
independent track and temporal validation. A controlled stationary/rotating
camera sequence is a useful fallback if the water footage cannot provide that
support.

Only after short-term rotations are reliable should a gyro/timing candidate be
tested against the frozen full-orientation reference checkpoints at 0, 180 and
375 s, after one initial heading alignment. A local fit improvement or improved
horizon alone does not satisfy the stabilization acceptance criterion.

## Reproduction

Generate the telemetry dump with the Java CLI in
`../0640-sensor-audit/REPORT.md`, then:

```sh
/tmp/fusion-calibration-validation-venv/bin/python -W error \
  tools/calibration/validate_bearing_motion.py \
  --telemetry /tmp/fusion-0640-motion-telemetry.json \
  --out calibration-results/0640-bearing-motion/measurements.json

/tmp/fusion-calibration-validation-venv/bin/python -W error \
  -m unittest discover -s tools/calibration -p 'test_*.py'
```

The default track input is `../0640-visual-motion/measurements.json`, relative to
this result directory (the CLI resolves its default from the repository root).
The output records its SHA-256, metadata fingerprint, per-lens rotation and
translation direction, inlier/held-out track indices, degeneracy diagnostics,
cross-lens comparisons and the unpassed reference gate.

All **26 standalone Python tests passed**, with warnings treated as errors.
New synthetic tests cover nonplanar translation with moving outliers, recovered
rotation direction, spherical cheirality including rear-facing bearings, planar
and rotation-only rejection, insufficient tracks and independent temporal
support. No full-size video frames were decoded or stored by this experiment.
