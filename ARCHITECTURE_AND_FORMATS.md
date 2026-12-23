# GoPro Fusion Hardware & File Format Specification (`FusionStudio-OSS`)

This document summarizes the physical camera geometry, raw dual-SD card container/stream layouts recorded by the **GoPro Fusion**, and the intermediate and final output formats produced by **FusionStudio-OSS**.

---

## 1. GoPro Fusion Camera Hardware & Optics

- **Dual-Sensor Architecture:** Two independent camera modules mounted on opposite sides of the body, writing simultaneously to two separate microSD cards (`100GFRNT` and `100GBACK`).
- **Physical Lens Offset (Parallax):** The front and back lenses are offset horizontally by approximately **3.5 cm** (not strictly back-to-back along a single optical axis), which introduces minor close-range parallax (`< 2 m`) requiring slight `backYawDeg` / `backPitchDeg` alignment.
- **Sensor & Active Image Circle:**
  - **Raw Sensor Frame:** `2704 × 2624` pixels (`SAR 1:1`, `DAR 169:164`, aspect ratio `1.0305`).
  - **Active Optical Circle:** Each ~195° fisheye lens projects onto a circular area covering `~90.6%` of the frame diameter (`radius = 0.453` normalized), surrounded by a ~48-pixel dark sensor bezel.
- **On-Board IMU & Spatial Audio:**
  - **6-Axis IMU:** High-rate gyroscope (`GYRO`) and accelerometer (`ACCL`) samples embedded in the GoPro Metadata (`gpmd`) track for horizon leveling and stabilization.
  - **4-Capsule Microphone Array:** Records 4-channel first-order ambisonic audio (`B-format` / raw capsule channels) into a standalone `.WAV` file on the back SD card.

---

## 2. Raw Camera Input Files (Dual microSD Cards)

### Folder & File Naming Convention

| SD Card / Folder | Prefix (Single) | Prefix (Chaptered) | Contents |
| :--- | :--- | :--- | :--- |
| **Front Card** (`100GFRNT`) | `GPFRxxxx.MP4` | `GF01xxxx.MP4`, `GF02xxxx.MP4` | Front fisheye video + stereo scratch audio + `tmcd` + `gpmd` |
| **Front Card** (`100GFRNT`) | `GPFRxxxx.LRV` | `GF01xxxx.LRV`, `GF02xxxx.LRV` | Low-resolution (`736 × 720`) H.264 preview proxy + `tmcd` + `gpmd` |
| **Front Card** (`100GFRNT`) | `GPFRxxxx.THM` | — | JPEG thumbnail image |
| **Back Card** (`100GBACK`) | `GPBKxxxx.MP4` | `GB01xxxx.MP4`, `GB02xxxx.MP4` | Back fisheye video + stereo scratch audio + `tmcd` + `gpmd` |
| **Back Card** (`100GBACK`) | `GPBKxxxx.LRV` | `GB01xxxx.LRV`, `GB02xxxx.LRV` | Low-resolution (`736 × 720`) H.264 preview proxy + `tmcd` + `gpmd` |
| **Back Card** (`100GBACK`) | `GPBKxxxx.WAV` | `GB01xxxx.WAV`, `GB02xxxx.WAV` | 4-channel 48 kHz spatial/ambisonic PCM audio |

### Track Layout Inside Raw `.MP4` & `.LRV` Containers

| Stream | Codec / FourCC | Specifications | Notes |
| :--- | :--- | :--- | :--- |
| **Stream 0 (Video)** | `H.264 / AVC` (`avc1`, High Profile) | **MP4:** `2704 × 2624`, `yuvj420p` (full-range BT.709), `~45 Mbps`, `29.97 fps`<br>**LRV:** `736 × 720`, `yuvj420p` (full-range BT.709), `~2.5 Mbps`, `29.97 fps` | Full-range `yuvj420p` with non-16-aligned height (`2624`) requires conversion to TV-range `yuv420p` for clean macOS WKWebView hardware decoding. |
| **Stream 1 (Audio)** | `AAC-LC` (`mp4a`) | `48,000 Hz`, Stereo (`2ch`), `fltp`, `128 kbps` | Camera scratch audio (used as fallback if the 4-channel `.WAV` is absent). |
| **Stream 2 (Timecode)** | QuickTime Timecode (`tmcd`) | 32-bit frame counter (`stco` chunk) + `timescale`/`frameDuration` (`stsd`) | Used to detect and compensate 1–3 frame start offsets (`backOffsetSec`) between front and back cameras. |
| **Stream 3 (Telemetry)** | GoPro Metadata (`gpmd` / `bin_data`) | KLV-encoded `GYRO` (`int16` rad/s) and `ACCL` (`float32` m/s²) packets (`~187 kbps`) | Decoded by `GpmfExtractor` and integrated via `MadgwickAHRS` for horizon leveling. |
| **Stream 4 (Metadata)** | `fdsc` | GoPro firmware/sensor descriptor (`~9 kbps`) | Auxiliary camera metadata. |

### Standalone Spatial Audio File (`GPBKxxxx.WAV` / `GB01xxxx.WAV`)
- **Format:** Uncompressed PCM WAV (`48,000 Hz`, 4 channels).
- **Usage:** Preferred audio source during export; folded down to stereo (`FL = c0 + 0.5*c1`, `FR = c0 - 0.5*c1`) and normalized to `-14 LUFS`.

---

## 3. Application Intermediate & Cache Files

All intermediate files are stored either in the system temporary folder (`${TMPDIR}`) or alongside the source footage inside `<footage_root>/.fusionstudio/` so presets and prepared clips travel with the project folder.

| Artifact | Location | Format & Specifications | Purpose |
| :--- | :--- | :--- | :--- |
| **Preview Proxies** | `${TMPDIR}/fusion_proxies/<hash>/front.mp4` & `back.mp4` | `1024 × 1024`, `HEVC` (`hvc1` via `hevc_videotoolbox`), `yuv420p`, `6 Mbps`, `AAC 128 kbps` (front only) | Transcoded from `.LRV` (when available) or `.MP4` for instant, zero-stutter 60 fps WebGL playback in macOS WKWebView. |
| **Prepared Masters** | `<footage_root>/.fusionstudio/prepared/<hash>_front.mp4` & `_back.mp4` | `2704 × 2704` (Master) or `2048 × 2048` (Fast), `HEVC` (`hvc1`), `yuv420p`, `45 Mbps`, `tmcd` frame-synced (`-itsoffset`), optional `hqdn3d` denoise & `cas` sharpening | Cleaned, frame-aligned intermediate files used automatically for both preview and final export when **Use Prepared** is active. |
| **Stitch Remap & Feather Maps** | `${TMPDIR}/fusion_maps_<hash>/*.pgm` | Binary `P5` PGM (`frontX.pgm`, `frontY.pgm`, `backX.pgm`, `backY.pgm` 16-bit pixel LUTs; `alpha.pgm` 8-bit feather mask; optional `frontLift.pgm` / `backLift.pgm`) | Precomputed equirectangular UV projection and smoothstep blend masks matching the live WebGL shader (`StitchMapGenerator`). |
| **Per-Clip Presets** | `<footage_root>/.fusionstudio/<hash>.json` | UTF-8 JSON (`{ calibration, keyframes, trimRange }`) | Stores per-clip lens geometry, RGB/exposure mixers, OverCapture keyframes (`Yaw`, `Pitch`, `Roll`, `FOV`, `Easing`), and `[ In` / `Out ]` trim markers. |
| **Diagnostic Bundles** | `~/Desktop/fusion-diag-<clipId>-<ts>/` | `front_raw.png`, `back_raw.png`, `stitched_current.png`, optional `stitched_previous.png`, `diagnostics.json`, `PROMPT.md` | Triggered via `Cmd+Shift+D` to inspect raw vs. stitched frames and calibration parameters. |

---

## 4. Final Export Output Formats

Exports are rendered directly from the full-resolution source masters (or prepared `2704 × 2704` masters) using Apple Silicon's hardware `hevc_videotoolbox` encoder into a QuickTime/ISO BMFF `.mp4` container (`-brand qt`).

### A. 360° Equirectangular Master (`<clipId>_360.mp4`)
- **Video Codec:** `HEVC / H.265` (`hvc1` tag, `hevc_videotoolbox`), `yuv420p`, proportional target bitrate (`~60 Mbps` at 4K `3840 × 1920`, scaled by pixel count for `2880 × 1440` or `1920 × 960`).
- **Projection & Spatial Metadata:**
  - `2:1` Equirectangular projection (`3840 × 1920` default).
  - Embedded ISO BMFF `sv3d` (`Spherical Video V2` — `proj` + `equi`) box injected directly into the `trak/mdia/minf/stbl/stsd/hvc1` sample entry, plus stream tags `spherical=1`, `projection=equirectangular`, `stereo_mode=mono` for automatic 360° playback in VLC, YouTube, and Meta Quest.
- **Audio Codec:** `AAC-LC`, `48,000 Hz`, Stereo, `384 kbps`, loudness-normalized to `-14 LUFS` (`TP = -1.0 dBTP`, `LRA = 11 LU`).

### B. 16:9 Reframed OverCapture Video (`<clipId>_overcapture.mp4`)
- **Video Codec:** `HEVC / H.265` (`hvc1` tag, `hevc_videotoolbox`), `yuv420p`, `16:9` flat rectilinear projection (`1920 × 1080` default, or `2560 × 1440` / `3840 × 2160`), proportional bitrate (`~35 Mbps` at 1080p).
- **Camera Path:** Frame-accurate 30 fps `sendcmd` curve driving FFmpeg's `v360=equirect:flat` (`reset_rot=1`), supporting `smoothstep`, `linear`, and `hold` keyframe transitions with `30°–155°` horizontal field of view.
- **Audio Codec:** `AAC-LC`, `48,000 Hz`, Stereo, `384 kbps`, normalized to `-14 LUFS`.
