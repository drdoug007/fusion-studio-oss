# Adaptive seams — experimental preview

Choose **Metadata absolute**, then enable **Adaptive Seams (preview)** in the
toolbar. It starts off, resets off when switching clips, and is not saved into
clip calibration. The factory projection, manual geometry, source synchronization
and exposure gains are untouched. Disable the toggle to compare fixed seams.

This first implementation affects the equirectangular and OverCapture previews
only. **Exports still use fixed seams.** A visible badge and the button tooltip
state that distinction. Exporting an adaptive preview does not bake its seam
path. Export support requires a deterministic full-timeline analysis/baking pass
and remains unfinished.

## How it works

The existing stitch fragment shader renders two small 33×96 overlap cost grids,
one at each camera-body seam, at up to five updates per video second. It samples
both source textures with exactly the metadata lens projection and color gains
used for the footage. Costs penalize lens RGB disagreement and nearby edges.
Invalid lens samples are masked; source guides, markers and stabilization do not
enter the cost pass. Only about 25 KiB of cost pixels are read back per update.

A dynamic-programming solver chooses a continuous path through each grid,
allowing at most one column of spatial movement per row. Center bias and a
previous-path penalty discourage unnecessary movement. Search is bounded to
four degrees on either side of the nominal seam, reduced for the available
FOV and Back rotation. Both paths are anchored to the nominal boundary at the
body poles so their endpoints join. The selected paths alter blend boundaries
only. Texture projection, image sampling, feathering and camera reframing remain GPU work.

Paths use a 0.65-second exponential smoother with a two-degrees-per-second slew
limit. Paused redraws do not drift. Seeking, large time gaps, changing sources,
geometry, gains or mode invalidate history. Large changes in valid overlap luma
also reset history, to reduce drag across scene changes. Paths are estimated in
camera-body space so gyro stabilization cannot make them swim on the sensors.

The shader caps the local feather footprint to the supported optical overlap
as the seam moves. It uses the available lens rather than blending a missing
sample into black. GPU/readback failures fall back to fixed seams with an on-screen
message. Incomplete grids fall back toward the nominal path. This is a simple
image-cost method, not person segmentation, depth estimation or optical flow.
It can route around some disagreements but cannot remove all nearby parallax.

Auto-Align measurements, marker-alignment captures and diagnostic captures use
fixed seams so adaptive blending cannot hide geometric errors. MCP stitched
captures include the live adaptive preview when enabled; the response declares
`adaptiveSeamPreview: true`. Raw Front/Back captures remain unchanged.

MCP `set_preview` can toggle adaptive seams, seek within the selected clip
(pausing both sources), and play/pause separately. `get_state.preview` reports
requested versus active adaptive state and decoder seeking/readiness. These
preview controls neither save calibration nor grant file/export access. See
`SECURE_MCP.md` for the matching-frame comparison procedure.

## Validation status

Unit tests cover routing around a synthetic foreground mismatch, spatial
continuity, flat/unsupported costs, rate limiting, paused redraws, seek resets
and overlap scene-change detection. Existing lens/marker tests still cover the
metadata projection, and the native tests validate the MCP metadata flag.

The feature has not yet been visually accepted on a restarted live GPU viewport.
Keep it opt-in until both seams have been compared at the same paused times and
the paths have been observed during playback for flicker or subject cutting.
The exposure investigation is recorded in
[the 0640 exposure report](calibration-results/0640-exposure/REPORT.md); fixed
0.90/1.20 gains did not generalize numerically across the original chapters.

```sh
npm --prefix frontend run test:alignment
npm --prefix frontend run build
```
