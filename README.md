# FusionStudio-OSS

A modern, hardware-accelerated macOS desktop replacement for **GoPro Fusion Studio**, built with **Tauri v2**, **React + Three.js (WebGL shaders)**, **Java 25 (GraalVM Native Image)**, and **FFmpeg (Apple VideoToolbox)**.

Designed for Apple Silicon Macs to stitch, stabilize, reframe (OverCapture), and export raw dual-SD card GoPro Fusion footage (`GPFR`/`GPBK` and chaptered `GFxx`/`GBxx` clips) at native speed.

---

## Features

- **Automatic Dual-Card Pairing:** Scans folders (`100GFRNT` / `100GBACK`) to pair front/back MP4 streams and detect matching 4-channel ambisonic `.WAV` spatial audio tracks.
- **Pure Java GPMF Telemetry & Horizon Leveling:** Walks ISO BMFF (`moov`/`trak`/`stsd`) boxes directly via `java.nio.ByteBuffer` to decode `GYRO` (int16) and `ACCL` (float32) streams, running a `MadgwickAHRS` sensor-fusion filter initialized from initial gravity so clips open with a level horizon at `00:00`.
- **Real-Time GPU Stitching & OverCapture Viewport:**
  - Custom GLSL equirectangular & rectilinear projection shader with `2704×2624` sensor aspect-ratio correction and smooth overlap feathering.
  - Interactive mouse drag (pan/tilt) and scroll-wheel zoom in **OverCapture** mode.
  - Persistent per-camera stitch calibration (`Lens FOV`, `Feather`, `Back Yaw/Pitch/Roll`, `Back Exposure`, and optical centers).
- **Local VLM Seam Auto-Calibration & Tuning Chat:**
  - Captures unfeathered stitch-seam crops and seam-edge luma/shift diagnostics, sending them via a zero-reflection JDK 25 `HttpClient` sidecar to an OpenAI-compatible VLM (such as local **oMLX** with `Qwen4-35B-A3B`) to auto-tune alignment or refine via natural-language chat.
- **Keyframe Timeline & Hardware-Accelerated Export:**
  - Timeline scrubber with diamond keyframe markers (`Yaw`, `Pitch`, `Roll`, `FOV`) using shortest-angle yaw interpolation and smoothstep easing.
  - **360° Equirectangular Export:** 4K (`3840×1920`) HEVC (`hevc_videotoolbox`) with injected ISO BMFF `sv3d` (`Spherical Video V2`) metadata for interactive 360° playback in VLC and YouTube.
  - **16:9 OverCapture Export:** Frame-accurate `1920×1080` HEVC reframed video driven by FFmpeg `sendcmd` + `v360` with `reset_rot=1`.
  - **Spatial Audio Downmix & Loudness Normalization:** Folds 4-channel ambisonic `.WAV` recordings into full-volume stereo AAC normalized to `-14 LUFS` (`loudnorm`).

---

## Architecture

```text
fusion-studio-oss/
├── frontend/                  # Vite + React + TypeScript + Three.js + TailwindCSS v4
│   └── src/
│       ├── components/        # FusionViewport (WebGL shader loop, keyframe interpolation, seam analyzer)
│       └── shaders/           # fusionStitch.frag.glsl (dual-fisheye -> equirectangular & OverCapture)
├── sidecar-java/              # Java 25 + Maven + GraalVM Native Image sidecar
│   └── src/main/java/com/fusionstudio/sidecar/
│       ├── Main.java          # Virtual-thread HTTP/JSON API, FFmpeg runner, ISO BMFF sv3d injector
│       ├── gpmf/              # Pure Java MP4 box walker, GPMF KLV parser, MadgwickAHRS filter
│       └── ai/                # Zero-reflection JSON parser & JDK HttpClient VLM alignment client
└── src-tauri/                 # Tauri v2 macOS desktop shell & bundled sidecar binary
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

### 3. Build a Standalone `.app` / `.dmg`
```bash
./frontend/node_modules/.bin/tauri build
```
The packaged app is output to `src-tauri/target/release/bundle/macos/FusionStudio-OSS.app`.

---

## Optional: Local VLM Seam Calibration Setup

On first launch, the sidecar creates `~/.config/fusionstudio/ai.properties`. Configure it to point at your local **oMLX** server (or any OpenAI-compatible `/v1/chat/completions` VLM endpoint):

```properties
endpoint.url=http://127.0.0
model=Qwen4-35B-A3B-4bit
api.key=YOUR_LOCAL_OR_CLOUD_API_KEY
vision.enabled=true
```

Environment variables (`FUSION_AI_URL`, `FUSION_AI_MODEL`, `FUSION_AI_API_KEY`, `FUSION_AI_VISION`) override values in `ai.properties`.

---

## License

MIT
