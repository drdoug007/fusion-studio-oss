# Clip 0640: sensor timing, bias and magnetic heading audit

Checkpoint before this investigation: `c0edafa`.

No stabilization, lens projection, sync offsets, color gains or saved calibration were changed. The new reader exposes diagnostic packet metadata and magnetic samples; production sample timestamps remain packet-interpolated as before.

## Results

The first 420.42-second chapter contains 1,366,000 gyro, 80,427 accelerometer and 9,775 magnetometer samples in 420 packets per sensor. Every adjacent cumulative sample-counter difference equals the current packet sample count. This supports continuous counters, but does not establish exact sample acquisition times.

| Measurement | Result |
|---|---:|
| Gyro sensor seconds per media second | 1.000000194 |
| Accelerometer sensor seconds per media second, excluding one anomalous packet | 0.999999144 |
| Gyro clock-fit residual, 5th–95th percentile | −13.84 to +13.62 ms |
| Accelerometer phase against fitted gyro clock, median | −11.07 ms |
| Magnetometer high-resolution timestamps | absent |
| Quiet one-second windows satisfying bias criteria in 1–90 s | 0 |

There is no evidence here of a large linear sensor-clock drift. The accelerometer packet at media time 240.24 s reports STMP `4716953184596131840`, inconsistent with adjacent sensor times. The report retains this raw value and explicitly excludes it from the diagnostic clock fit using a one-second deviation from median STMP-minus-PTS. Production does not use STMP, so this audit does not repair or change playback timing.

TICK is roughly 218 ms later than STMP on both gyro and accelerometer packets. Neither that offset nor the smaller inter-sensor phase establishes whether timestamps identify the first sample, last sample or packet assembly. Retiming from those numbers alone would be speculative.

No bias estimate is supported by the selected quiet-window criteria. An arbitrary average while the camera is moving could remove real rotation.

All 48 signed magnetic channel permutations were ranked on optical reference poses at 0, 30 and 330 s. The best training candidate has 14.82° RMS field-direction scatter, but validation errors are 73.66° at 180 s and 98.17° at 375 s. Its horizontal field fraction is only 0.230. Reversing all signs is direction-scatter equivalent, so the selected signs do not establish polarity. Magnetic magnitude ranges from 2.18 to 59.19 µT. Unknown magnetic calibration, timing and reference heading policy remain confounders; these results do not justify adding magnetic heading correction.

## Decision and next experiment

Keep production stabilization unchanged. Before enabling a motion correction, validate sensor timestamp semantics and heading conventions using a stationary interval or controlled camera rotation, then require improvement in full orientation at the frozen 0, 180 and 375 s reference points. Better horizon tilt alone is insufficient.

## Reproduction

```sh
java -cp sidecar-java/target/classes \
  com.fusionstudio.sidecar.gpmf.MotionTelemetryAudit \
  /Users/doug/2018-12-28/100GFRNT/GPFR0640.MP4 \
  /tmp/fusion-0640-motion-telemetry.json

/tmp/fusion-calibration-validation-venv/bin/python \
  tools/calibration/audit_motion_timing.py \
  /tmp/fusion-0640-motion-telemetry.json \
  calibration-results/0640-sensor-audit/audit.json
```

The Python audit uses the frozen optical correspondences through `validate_motion_conventions.optical_poses`, NumPy and OpenCV. The large raw telemetry dump stays outside the repository. `audit.json` preserves compact measurements and all candidate magnetic convention scores.

Verification: 34 Java tests and 15 Python tests passed, including a new nested GPMF fixture covering clock width, unsigned counters, stream scope, scaled samples, legacy sample times and Latin-1 sensor units.
