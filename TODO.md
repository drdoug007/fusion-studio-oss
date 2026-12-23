# FusionStudio-OSS — Feature Roadmap & TODO

## High Priority — Per-Clip Calibration & Smart Batch Export

### 1. Backend Per-Clip Calibration Persistence (Java Sidecar)
- [X] **Preset Storage Location:** Store per-clip calibration JSON files alongside the source folder (e.g., `<footage_dir>/.fusionstudio/<clipId>.json`) or in `~/.config/fusionstudio/clips/<clipHash>.json` so settings travel with the SD card / project folder.
- [X] **Sidecar Endpoints (`Main.java`):**
  - `GET /clip-config?front=<path>&back=<path>`: Returns the saved `CalibrationParams` JSON for that clip pair (or `204 No Content` / `{"configured":false}` if none exists yet).
  - `POST /clip-config?front=<path>&back=<path>`: Saves the clip's `CalibrationParams` JSON to disk whenever the user clicks **Auto-Align**, adjusts sliders (debounced), or clicks **Save Clip Preset**.
  - `DELETE /clip-config?front=<path>&back=<path>`: Clears the stored preset when **Reset to Defaults** is clicked.
- [X] **Scan Status Enrichment (`GET /scan`):** Include `"hasConfig": true|false` on each returned clip object so the sidebar knows immediately which clips already have saved calibration presets.

### 2. Sidebar Configured Indicator & Auto-Load (`App.tsx`)
- [X] **Configured Badge in Clip List:** Render a small visual badge/dot (e.g., an emerald checkmark or `"Calibrated"` pill) on each clip card in the left sidebar when `clip.hasConfig === true`.
- [X] **Automatic Load on Clip Selection:** When clicking a clip in the sidebar, automatically fetch `/clip-config`—if a saved preset exists, load it into `calibration` (otherwise fall back to the active camera default).

### 3. Batch Export Pre-Flight Check & Filtering (`App.tsx`)
- [X] **Unconfigured Clip Check:** When clicking **Export All (N)**, check how many clips in the folder lack a saved configuration (`!clip.hasConfig`).
- [X] **Confirmation Prompt / Choice:** If unconfigured clips are found, prompt the user with clear options:
  - **Export Configured Only (X clips):** Skip uncalibrated clips and render each calibrated clip using its own saved `CalibrationParams`.
  - **Export All Using Current Fallback:** Export all clips, applying each clip's saved preset when available and the current active calibration for unconfigured clips.
  - **Cancel:** Return to the editor to calibrate the remaining clips first.
- [X] **Per-Clip Calibration in Batch Loop:** Update `exportAll360` so every clip in the queue fetches and sends its own saved `CalibrationParams` to `/export` rather than reusing a single global calibration across the entire folder.

---

## Future Enhancements

- [ ] **Automatic `tmcd` Timecode Sync:** Read the QuickTime `tmcd` atom from `GPFR` and `GPBK` in `GpmfExtractor` to calculate any start-frame offset (`-itsoffset`) between the two cameras automatically.
- [ ] **Keyframes Persistence per Clip:** Save OverCapture virtual camera keyframes (`Yaw`, `Pitch`, `Roll`, `FOV`) alongside each clip's calibration preset so edits survive app restarts.
- [ ] **Hardware Proxy Cleanup Control:** Add a `"Clear Proxy Cache"` button in the settings/header with disk-usage readout for `${TMPDIR}/fusion_proxies`.
- [ ] **Custom macOS `.icns` App Icon & Code Signing:** Bundle a dedicated high-resolution icon set in `src-tauri/icons/` for `FusionStudio-OSS.app`.
