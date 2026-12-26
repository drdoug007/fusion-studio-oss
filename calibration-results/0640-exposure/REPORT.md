# Clip 0640 exposure validation

**The fixed Front 0.90 / Back 1.20 gains are not validated for the whole clip.**
Eleven sample times span all six original chapters. Of 22 seam/time groups,
21 have at least six matched patches: 5 improve and 16 worsen under these gains.
The remaining group has only five patches and cannot establish improvement.

| Global time (s) | Front chapter | Left patches | Right patches | Result with fixed gains |
| ---: | --- | ---: | ---: | --- |
| 0 | GPFR0640 | 107 | 76 | Both worse numerically |
| 60 | GPFR0640 | 108 | 74 | Both worse |
| 180 | GPFR0640 | 199 | 19 | Both worse |
| 260 | GPFR0640 | 21 | 22 | Both improve |
| 350 | GPFR0640 | 54 | 13 | Both worse |
| 400 | GPFR0640 | 65 | 67 | Both worse |
| 600 | GF010640 | 67 | 132 | Both worse |
| 1000 | GF020640 | 123 | 87 | Both improve |
| 1400 | GF030640 | 23 | 5 | Left improves; right unsupported |
| 1800 | GF040640 | 98 | 67 | Both worse |
| 2200 | GF050640 | 10 | 52 | Both worse |

## Method and limits

Bounded 1352-wide grayscale frames are extracted directly from the original
MP4s. Mutual RootSIFT/ASIFT correspondences identify physical feature patches;
duplicate source corners are suppressed. The frozen absolute metadata projection
rejects matches more than 1.5 degrees apart. Each retained patch uses its local
7×7 median, excludes luma outside 18–220, and compares absolute log Front/Back
brightness ratio before and after the candidate gains. Lens labels partition
the two overlap sectors by camera-body X sign. All chapter metadata fingerprints
must match the frozen candidate and paired video durations must agree.

`metrics.json` contains exact statistics, chapter-relative times, and the measured
patch coordinates/luma/angle residuals. Global chapter starts use video durations.
Original footage and calibration coefficients were not modified.

This is **numerical original-frame patch validation**, not a live GPU preview
comparison. It does not duplicate prepared/proxy processing, RGB transfer
functions, glare, or the perceptual appearance of a blended seam. Matches were
automatically filtered, not manually approved. The earlier live opening-frame
comparison looked better with these gains, but that cannot establish clip-wide
exposure consistency. This validator does not change the app's saved gains;
their current values are preserved pending equivalent live multi-time comparison.
The current MCP tools cannot seek to another time.

The brightness difference changes magnitude and sometimes direction over time.
A future exposure correction should therefore be bounded and time-varying,
with smoothing and a reliable common-feature/overlap mask. A single stronger
global gain is not justified by these samples.

## Reproduce

Use the isolated environment described in `tools/calibration/README.md`:

```sh
tools/calibration/.venv/bin/python tools/calibration/validate_exposure.py \
  --front /Users/doug/2018-12-28/100GFRNT/GPFR0640.MP4 \
  --back /Users/doug/2018-12-28/100GBACK/GPBK0640.MP4 \
  --all-chapters --times 0 60 180 260 350 400 600 1000 1400 1800 2200 \
  --front-gain .9 --back-gain 1.2 \
  --out /tmp/fusion-0640-exposure.json
```
