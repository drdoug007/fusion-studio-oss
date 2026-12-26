# FusionStudio-OSS — Feature Roadmap & TODO

## Completed Milestones

- [X] **Cable-Only USB-C MTP Transfer (`gphoto2`)**

- [X] **Synthetic Calibration Test Pattern & Subject-Distance Parallax Presets**

### 1. Backend Per-Clip Calibration Persistence (Java Sidecar)
- [X] **Preset Storage Location:** Store per-clip calibration JSON files alongside the source folder (`<footage_dir>/.fusionstudio/<hash>.json`) or in `~/.config/fusionstudio/clips/<hash>.json` so settings travel with the SD card / project folder.
- [X] **Sidecar Endpoints (`Main.java`):** `GET`, `POST`, and `DELETE /clip-config` endpoints for saving, loading, and resetting per-clip presets.
- [X] **Scan Status Enrichment (`GET /scan`):** Include `"hasConfig": true|false` on each returned clip object.

### 2. Sidebar Configured Indicator & Auto-Load (`App.tsx`)
- [X] **Configured Badge in Clip List:** Render an emerald **Saved** badge on each calibrated clip in the left sidebar.
- [X] **Automatic Load on Clip Selection:** Automatically fetch and restore saved presets on clip selection, plus **Copy JSON** / **Paste JSON** buttons in Stitch Calibration.

### 3. Batch Export Pre-Flight Check & Filtering (`App.tsx`)
- [X] **Unconfigured Clip Check & Pre-Flight Modal:** Warn when uncalibrated clips exist and offer **Export Configured Only**, **Export All (Fallback)**, or **Cancel**.
- [X] **Per-Clip Calibration in Batch Loop:** Apply each clip's own saved calibration preset during sequential batch 360° export.

### 4. Core Timeline, Sync & Desktop Polish
- [X] **Automatic `tmcd` Timecode Sync:** Extract QuickTime `tmcd` frame offsets in `GpmfExtractor` and apply `-itsoffset` in playback and exports.
- [X] **Keyframes & Trim Range Persistence per Clip:** Save OverCapture virtual camera keyframes (`Yaw`, `Pitch`, `Roll`, `FOV`, `Easing`) and `[ In` / `Out ]` trim markers inside per-clip presets.
- [X] **GoPro FX Reframe–Style OverCapture Timeline:** Visual keyframe lane with clickable `◆` markers, **Smooth / Linear / Hold** easing, and wide `155°` FOV zoom.
- [X] **`.LRV` Proxy Acceleration & Cleanup Control:** Prefer sibling `.LRV` files for fast proxy generation and provide a **Proxy Cache** size pill + **Clear Cache** button.
- [X] **Diagnostic Bundle Capture (`Cmd+Shift+D`):** Export `front_raw.png`, `back_raw.png`, `stitched_current.png`, `diagnostics.json`, and `PROMPT.md` to Desktop.
- [X] **Custom macOS `.icns` App Icon:** Bundle high-resolution dual-lens icon set in `src-tauri/icons/` for `FusionStudio-OSS.app`.

---

## In Progress / Next Up

- [ ] **Adaptive Seam Placement:** Experimental preview toggle implements GPU overlap costs, two seam paths and temporal smoothing. Visual playback acceptance and deterministic export analysis/baking remain. See `ADAPTIVE_SEAMS.md`.
- [ ] **Time-Varying Exposure Matching:** Fixed 0.90/1.20 gains failed most original-frame checks across clip 0640; validate live proxy transfer functions and add bounded temporal exposure matching.

- [X] **Direct GoPro Fusion USB / SD Card Device Detection & Import:** Detect Fusion SD card folders under /Volumes and USB cameras via ioreg; select and import dual-card clips into a local workspace from the sidebar.

- [X] **Preprocess & Topaz-Style Video Enhancement Pipeline:** Preprocess / Enhance Footage screen with `hqdn3d` temporal denoise, CAS detail sharpening, auto lens exposure/color match, 2704×2704 master / 2048×2048 fast targets, a sequential per-clip queue (live progress + cancel), and automatic use of the prepared pair for preview proxies and exports with **Prepared** badges in the sidebar.
- [X] **Auto Exposure/Color Equalization in Preprocess (`autoBalance`):** Compute per-clip median front-vs-back luma and white-balance gains during `POST /preprocess` and bake `colorchannelmixer` equalization directly into the prepared intermediate files.
- [X] **Draggable Keyframe Markers & Roll/Horizon Lock Toggle:** Allow dragging `◆` markers along the OverCapture keyframe lane to retime camera moves and toggling horizon lock per keyframe.
