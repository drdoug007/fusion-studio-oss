# Project: FusionStudio-OSS (GoPro Fusion Desktop Replacement)

## Hardware & Environment Constraints
- **Host Machine:** Apple Silicon MacBook Pro (M4 Pro, 48GB Unified Memory, macOS).
- **Local AI Workflow:** Optimized for local inference via oMLX + Claude Code. Keep file edits modular, self-contained, and strictly typed.
- **Tech Stack:**
  - **Desktop Shell:** Tauri v2 (Rust minimal glue only; keep business logic out of Rust).
  - **Frontend / Viewport:** TypeScript + React + Three.js (WebGPU / WebGL2 fallback) + TailwindCSS.
  - **Backend Sidecar:** Java 25/Maven (compiled to a native macOS ARM64 binary via GraalVM `native-image`, invoked as a Tauri `externalBin` sidecar).
  - **Media Engine:** External `ffmpeg` binary (Homebrew ARM64 build with `videotoolbox` hardware acceleration) invoked by the Java sidecar.

## Core Domain Rules (GoPro Fusion Architecture)
1. **Dual-File Structure:** GoPro Fusion records two separate MP4 files per clip onto two SD cards:
   - `GPFRxxxx.MP4` (Front lens, ~195° FOV fisheye, 3K/30fps or 2.7K/60fps)
   - `GPBKxxxx.MP4` (Back lens, ~195° FOV fisheye, synced frame-for-frame)
2. **Telemetry (GPMF):** Gyroscope (`GYRO`) and Accelerometer (`ACCL`) data live inside a dedicated MP4 metadata track (`hdlr` subtype `gpmd`) in the `GPFR` file. Do not rely on external C libraries if avoidable—implement a clean Java `ByteBuffer` parser for the `moov -> trak -> mdia -> minf -> stbl` sample tables (`stco`/`co64`, `stsz`, `stts`) to extract raw GPMF binary chunks.
3. **Zero-Copy / Proxy Preview Strategy:** Never decode full 5.2K raw frames on the Java heap. For UI playback, have Java generate lightweight H.264 hardware-encoded proxy MP4s (`-c:v h264_videotoolbox`) or serve raw files via Tauri's `asset://` protocol directly into HTML5 `<video>` textures.
4. **GraalVM Native Image Compatibility:**
   - Avoid dynamic reflection, classpath scanning, and heavy frameworks (no full Spring Boot).
   - Use lightweight, reflection-free Java libraries (e.g., `picocli` for CLI commands, `Jackson` with compile-time/static serializers or `org.json` / `Gson` with explicit type adapters, standard `java.net.http` / `com.sun.net.httpserver.HttpServer` or NDJSON over `stdin`/`stdout` for Tauri IPC).

## Coding Standards & Workflow
- **IPC Protocol:** Communicate between Tauri/Frontend and the Java Sidecar via newline-delimited JSON (NDJSON) over `stdin`/`stdout` OR a lightweight local loopback HTTP/WebSocket server (`com.sun.net.httpserver` with Java 25 Virtual Threads) started on an ephemeral port.
- **Keep Shaders Pure:** All dual-fisheye equirectangular projection, feather blending, and virtual camera OverCapture reframing must execute inside GPU fragment shaders (WGSL / GLSL), never on the CPU.
- **Verification:** Every phase must include a standalone CLI test or unit test that runs without launching the Tauri GUI.

## Execution Style (CRITICAL)
- Never write scratch/exploratory scripts or standalone test harnesses unless explicitly asked.
- Apply requested file edits immediately, run the exact build command once, and finish.

