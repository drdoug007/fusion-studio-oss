# FusionStudio-OSS

A modern, hardware-accelerated macOS desktop replacement for **GoPro Fusion Studio**, built with **Tauri v2**, **React + Three.js (WebGL shaders)**, **Java 25 (GraalVM Native Image)**, and **FFmpeg (Apple VideoToolbox)**.

Designed for Apple Silicon Macs to preprocess, stitch, stabilize, reframe (OverCapture), and export raw dual-SD card GoPro Fusion footage (`GPFR`/`GPBK` and chaptered `GFxx`/`GBxx` clips) at native speed.

---

## Features

- **Automatic Dual-Card Pairing & `tmcd` Timecode Sync:**
  - Scans folders (`100GFRNT` / `100GBACK`) to pair front/back MP4 streams, detect sibling `.LRV` proxies, and attach 4-channel ambisonic `.WAV` spatial audio tracks.
  - Reads QuickTime `tmcd` frame counters from both cameras via pure Java ISO BMFF parsing to automatically compensate any frame offset (`-itsoffset`) during live playback and export.
- **Preprocess & Video Enhancement Pipeline:**
  - Hardware-accelerated (`hevc_videotoolbox`) batch preprocessing screen with temporal/spatial denoising (`hqdn3d`), Contrast Adaptive Sharpening (`cas`), `tmcd` frame alignment, and clean 16-aligned square intermediate outputs (`2704×2704` Master or `2048×2048` Fast) stored in `<footage_root>/.fusionstudio/prepared/`.
- **Fast `.LRV` Preview Proxies & Cache Management:**
  - Automatically prefers GoPro's lightweight `.LRV` files when generating `1024×1024` `yuv420p` preview proxies for instant timeline scrubbing, with a live disk-usage readout and **Clear Cache** button in the top bar.
- **Real-Time GPU Stitching & Per-Clip Calibration Presets:**
  - Custom GLSL equirectangular & rectilinear projection shader (`0.453` physical sensor circle radius, `2704×2624` aspect correction, and smooth overlap feathering).
  - Live **Front | Back** PiP source monitor and color-coded 5-column vertical color mixers (`Exp | R | G | B | Sat`) for both lenses.
  - Automatic per-clip preset persistence (`<footage_root>/.fusionstudio/<hash>.json`) saving calibration, OverCapture keyframes, and `[ In` / `Out ]` trim markers, with sidebar **Saved** badges and **Copy / Paste JSON** support.
- **Hybrid VLM Seam Auto-Calibration & Diagnostic Bundles (`Cmd+Shift+D`):**
  - Combines outlier-resistant median R/G/B/luma/saturation seam matching with an OpenAI-compatible Vision-Language Model (such as local **oMLX** with `Qwen3.8-27B` or `Qwen4-35B-A3B`) for geometric seam alignment and natural-language tuning chat.
  - Press **`Cmd + Shift + D`** anytime to export a full diagnostic bundle (`front_raw.png`, `back_raw.png`, `stitched_current.png`, `diagnostics.json`, and `PROMPT.md`) to your Desktop.
- **GoPro FX Reframe–Style OverCapture Timeline & Hardware Export:**
  - Visual keyframe lane with clickable `◆` markers (`Yaw`, `Pitch`, `Roll`, `FOV` up to `155°` wide angle), per-keyframe transition curves (**Smooth**, **Linear**, and **Hold** instant cuts), and `[ In` / `Out ]` range trimming.
  - **360° Equirectangular Export & Smart Batch Export:** Up to 4K (`3840×1920`) HEVC (`hevc_videotoolbox`) with precomputed `remap` + `alphamerge` feathering, ISO BMFF `sv3d` spherical metadata, pre-flight uncalibrated clip checks, and `-14 LUFS` spatial-to-stereo AAC audio normalization.
  - **16:9 OverCapture Export:** Frame-accurate reframed video driven by FFmpeg `sendcmd` + `v360=equirect:flat` with `reset_rot=1`.

---

## Architecture

See [GoPro Fusion Hardware & File Format Specification](./ARCHITECTURE_AND_FORMATS.md) for sensor geometry, raw container tracks, and export specifications.

```text
fusion-studio-oss/
├── frontend/                  # Vite + React + TypeScript + Three.js + TailwindCSS v4
│   └── src/
│       ├── components/        # FusionViewport (WebGL shader loop, keyframe lane, seam analyzer)
│       └── shaders/           # fusionStitch.frag.glsl (dual-fisheye -> equirectangular & OverCapture)
├── sidecar-java/              # Java 25 + Maven + GraalVM Native Image sidecar
│   └── src/main/java/com/fusionstudio/sidecar/
│       ├── Main.java          # Virtual-thread HTTP/JSON API, Preprocess/Proxy/Export runners, sv3d injector
│       ├── gpmf/              # Pure Java MP4 box walker, tmcd sync, GPMF KLV parser, MadgwickAHRS filter
│       ├── render/            # StitchMapGenerator (precomputed equirectangular remap & feather PGMs)
│       └── ai/                # Zero-reflection JSON parser & JDK HttpClient VLM alignment client
└── src-tauri/                 # Tauri v2 macOS desktop shell, custom app icons & bundled sidecar binary
```

---

## Prerequisites (macOS Apple Silicon)

- **macOS** (Apple Silicon `aarch64` recommended)
- **Java 25 (GraalVM CE)** & **Maven 3.9+** (`sdk install java 25.0.5-graalce` / `brew install maven`)
- **Node.js 22+** & **npm**
- **Rust toolchain** (`rustup` targeting `aarch64-apple-darwin`)
- **FFmpeg** with VideoToolbox support (`brew install ffmpeg`)

---

## Getting Started

### 1. Build the GraalVM Native Sidecar
```bash
mvn -f sidecar-java/pom.xml -Pnative package
cp sidecar-java/target/fusion-sidecar-aarch64-apple-darwin src-tauri/binaries/fusion-sidecar-aarch64-apple-darwin
chmod +x src-tauri/binaries/fusion-sidecar-aarch64-apple-darwin
```

### 2. Install Frontend Dependencies & Run in Dev Mode
```bash
npm --prefix frontend install
npm run dev
```

### 3. Build a Standalone `.app`
```bash
./frontend/node_modules/.bin/tauri build --bundles app
```
The packaged app is output to `src-tauri/target/release/bundle/macos/FusionStudio-OSS.app`.

---

## Optional: Local VLM Seam Calibration Setup

On first launch, the sidecar creates `~/.config/fusionstudio/ai.properties`. Configure it to point at your local **oMLX** server (or any OpenAI-compatible `/v1/chat/completions` VLM endpoint):

```properties
endpoint.url=http://127.0.0
model=Qwen3.8-27B-oQ4e-mtp
api.key=YOUR_LOCAL_OR_CLOUD_API_KEY
vision.enabled=true
```

Environment variables (`FUSION_AI_URL`, `FUSION_AI_MODEL`, `FUSION_AI_API_KEY`, `FUSION_AI_VISION`) override values in `ai.properties`.

---

## License

MIT
