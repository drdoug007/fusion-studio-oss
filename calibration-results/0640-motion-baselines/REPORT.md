# Initial five-anchor static-region experiment

This bundle contains the first collection with reviewed static-region polygons
at 1, 30, 180, 330 and 375 seconds, using 3-, 15- and 30-frame baselines.
`regions.jpg` shows the reviewed masks. `tracks.json` preserves the bounded
image-space tracks; `measurements.json` records essential-model fits and
`resolved.json` adds planar-motion alternatives.

The essential model supports five intervals. Resolving planar alternatives adds
the 1-second training anchor, but the Front view at 30 seconds remains too
restricted for reliable cross-lens agreement. This leaves only two independent
training epochs, insufficient to select a gyro candidate. No correction was
applied.

An additional training anchor at 260 seconds was then collected without changing
the frozen 0/180/375-second reference gate. The complete experiment, commands,
reference comparison and rejected correction are in
`../0640-motion-baselines-expanded/REPORT.md`.
