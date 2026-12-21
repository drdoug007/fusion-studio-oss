# System Architecture & Implementation Plan

## 1. High-Level Data Flow
```text
[Dual SD Cards: GPFRxxxx.MP4 + GPBKxxxx.MP4]
       │
       ├──► [Java Sidecar (GraalVM Native Image)]
       │       ├── 1. Pairs GPFR & GPBK files by index/timestamp
       │       ├── 2. Parses MP4 'gpmd' track -> extracts GYRO/ACCL -> Madgwick AHRS Filter -> JSON Quaternions
       │       └── 3. Spawns FFmpeg (VideoToolbox) for proxy generation & final 5.2K HEVC export
       │
       └──► [Tauri v2 + React + WebGPU Viewport]
               ├── 1. Loads GPFR & GPBK streams into two GPU VideoTextures
               ├── 2. Fragment Shader projects dual-fisheye -> 360° sphere + applies gyro quaternion
               ├── 3. Virtual Camera (OverCapture) keyframes Yaw, Pitch, Roll, FOV
               └── 4. Sends keyframe timeline JSON back to Java Sidecar for final render
```

## 2. Dual-Fisheye Projection & Stitching Math (Shader Spec)
GoPro Fusion lenses are offset slightly along the Z-axis and rotated ~180° relative to each other (with minor factory pitch/yaw/roll calibration offsets stored in the `GPRO` / `SV3D` / GPMF metadata or calibrated via control points).

For each output pixel `(u, v)` in equirectangular space (`u ∈ [0,1]`, `v ∈ [0,1]`):
1. **Spherical Coordinates:**
   - `theta = (u - 0.5) * 2.0 * PI` (Longitude: `-π` to `+π`)
   - `phi = (0.5 - v) * PI` (Latitude: `-π/2` to `+π/2`)
2. **3D Unit Ray `P = (x, y, z)`:**
   - `x = cos(phi) * sin(theta)`
   - `y = sin(phi)`
   - `z = cos(phi) * cos(theta)`
3. **Apply Gyro Stabilization Quaternion `q_gyro`:**
   - Rotate ray `P` by the interpolated frame quaternion `q_gyro` (computed from GPMF `GYRO` + `ACCL` via Madgwick filter).
4. **Project Ray onto Front (`GPFR`) and Back (`GPBK`) Fisheye Lenses:**
   - Transform `P` into Front Lens space (`P_front`) and Back Lens space (`P_back`, rotated 180° around Y-axis + extrinsic fine-tuning).
   - Compute angle from optical axis: `alpha = acos(clamp(P_lens.z, -1.0, 1.0))`
   - Equidistant fisheye radius: `r = (alpha / (FOV_RAD * 0.5)) * lens_radius` (apply polynomial radial distortion `k1, k2` if calibrated).
   - Convert `(r, atan2(P_lens.y, P_lens.x))` to normalized UV coordinates in `GPFR` and `GPBK` textures.
5. **Seam Feather Blending (~15° Overlap Zone):**
   - Front lens covers `alpha_front ∈ [0°, 97.5°]`; Back lens covers `alpha_back ∈ [0°, 97.5°]`.
   - In the overlap region (`82.5° < alpha < 97.5°`), compute smoothstep alpha weight `w = smoothstep(82.5°, 97.5°, alpha_front)` and mix `color = mix(sampleFront, sampleBack, w)`.

## 3. GPMF Binary Parsing Spec (Java `ByteBuffer`)
GPMF is a big-endian KLV (Key-Length-Value) stream nested in 32-bit aligned structures:
- **Header (8 bytes):**
  - `FourCC` (4 bytes ASCII, e.g., `DEVC`, `STRM`, `GYRO`, `ACCL`, `SCAL`, `SIUN`)
  - `Type` (1 byte ASCII: `'c'` char, `'s'` int16, `'l'` int32, `'f'` float32, `'d'` float64, `0x00` nested container)
  - `StructSize` (1 byte unsigned: size of one sample struct in bytes)
  - `Repeat` (2 bytes unsigned big-endian: number of structs in payload)
- **Payload:** `StructSize * Repeat` bytes, padded with null bytes (`0x00`) up to the next 4-byte boundary.
- **Scale Factor (`SCAL`):** Always divide raw `GYRO` (rad/s) and `ACCL` (m/s²) integer values by the preceding `SCAL` value in the same `STRM` container.

## 4. Phased Execution Roadmap (For Claude Code Prompts)

### Phase 1: Project Scaffolding & Java Sidecar IPC
- Initialize a Tauri v2 + React + TypeScript project (`npm create tauri-app@latest`).
- Set up a multi-module or standalone Maven Java 25 project configured with the GraalVM Native Build Tools plugin (`org.graalvm.buildtools.native`).
- Implement a lightweight local HTTP/JSON server (`com.sun.net.httpserver.HttpServer`) inside Java that starts on a free port, prints `READY:<port>` to `stdout`, and exposes `GET /health` and `POST /scan` (pairs `GPFR` and `GPBK` files in a target folder).
- Configure Tauri's `tauri.conf.json` (`bundle.externalBin`) to launch the compiled Java native binary on startup and capture its port.

### Phase 2: Pure Java MP4 Box & GPMF Telemetry Extractor
- Write an ISO BMFF (MP4) box walker in Java (`java.nio.channels.FileChannel` + `ByteBuffer`) to locate the `gpmd` track's sample offsets (`stco`/`co64`), sizes (`stsz`), and durations (`stts`).
- Write the recursive KLV GPMF parser to extract timestamped `GYRO` and `ACCL` vectors.
- Implement a Java `MadgwickAHRS` class to fuse `GYRO` + `ACCL` into smoothed per-frame orientation quaternions (`w, x, y, z`).
- Expose `GET /telemetry?file=...` returning the JSON array of frame timestamps and quaternions.

### Phase 3: WebGPU / Three.js Dual-Fisheye Viewport
- Build a React component with a Three.js canvas rendering a full-screen quad or inward-facing sphere.
- Load paired `GPFR` and `GPBK` videos into synced HTML5 `<video>` elements (implementing a `requestVideoFrameCallback` sync loop so front/back frames never drift).
- Write the custom fragment shader implementing the dual-fisheye equirectangular projection, feather blending, gyro quaternion rotation, and interactive mouse drag (Yaw/Pitch/FOV OverCapture preview).

### Phase 4: OverCapture Keyframing & Hardware FFmpeg Export
- Add a timeline scrubber UI with keyframe tracks for `Yaw`, `Pitch`, `Roll`, and `FOV` (cubic spline / SLERP interpolation).
- Implement `POST /export` in the Java sidecar:
  - For standard 360° equirectangular export: invoke `ffmpeg` with `-filter_complex` using `v360=dfisheye:equirect:ih_fov=195:iv_fov=195` + `hevc_videotoolbox` (`-b:v 60M`) + inject `GSpherical` spatial metadata.
  - For reframed OverCapture 16:9 export: render frames via WebGPU offscreen canvas or FFmpeg `v360=dfisheye:flat` driven by keyframed yaw/pitch/roll commands.

