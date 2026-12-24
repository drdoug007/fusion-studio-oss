package com.fusionstudio.sidecar;

import com.fusionstudio.sidecar.ai.Json;
import com.fusionstudio.sidecar.ai.VisionAlignmentClient;
import com.fusionstudio.sidecar.gpmf.GpmfExtractor;
import com.fusionstudio.sidecar.gpmf.GpmfExtractor.TelemetryData;
import com.fusionstudio.sidecar.gpmf.MadgwickAHRS;
import com.fusionstudio.sidecar.gpmf.MadgwickAHRS.OrientationSample;
import com.fusionstudio.sidecar.render.StitchMapGenerator;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.security.MessageDigest;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public final class Main {

    // Matches GoPro Fusion naming: GPFR0001.MP4 / GPBK0001.MP4 (or chaptered GF010001 / GB010001)
    private static final Pattern FUSION_PATTERN = Pattern.compile("^(GPFR|GPBK|GF\\d{2}|GB\\d{2})(\\d{4})\\.MP4$", Pattern.CASE_INSENSITIVE);

    // Supported output dimension bounds (pixels) for the 360° and OverCapture
    // export filters; supplied width/height values outside this range are rejected.
    private static final int MIN_DIM = 1280;
    private static final int MAX_DIM = 5760;

    // OverCapture virtual-camera h_fov bounds (degrees): the 155° ceiling matches
    // the viewport's widest zoom, the 30° floor keeps ffmpeg's v360@cam inside
    // its valid range.
    private static final double OVERCAPTURE_MIN_FOV_DEG = 30.0;
    private static final double OVERCAPTURE_MAX_FOV_DEG = 155.0;

    // Bake rate for the OverCapture camera curve, mirroring the viewport's
    // buildOvercaptureCurve(30) so both exports agree frame for frame.
    private static final int OVERCAPTURE_CURVE_FPS = 30;

    // Virtual-thread pool that drains ffmpeg pipe output: each encoder's stdout is
    // read on its own virtual thread so neither process can block on a full pipe
    // buffer while the other one is still running.
    private static final ExecutorService FFMPEG_OUTPUT_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    public static void main(String[] args) throws Exception {
        // CLI test mode: --dump-gpmf /path/to/GPFR0001.MP4
        if (args.length >= 2 && "--dump-gpmf".equals(args[0])) {
            Path mp4 = Path.of(args[1]);
            TelemetryData data = new GpmfExtractor().extract(mp4);
            List<OrientationSample> orientations = new MadgwickAHRS(0.05f).computeOrientations(data);
            System.out.printf("Extracted %d gyro samples, %d accel samples, %d orientations%n",
                    data.gyroRadSec().size(), data.accelMps2().size(), orientations.size());
            if (!orientations.isEmpty()) {
                System.out.println("First orientation: " + orientations.getFirst());
                System.out.println("Last orientation:  " + orientations.getLast());
            }
            return;
        }

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());

        server.createContext("/health", Main::handleHealth);
        server.createContext("/scan", Main::handleScan);
        server.createContext("/telemetry", Main::handleTelemetry);
        server.createContext("/export", Main::handleExport);
        server.createContext("/export-overcapture", Main::handleExportOvercapture);
        server.createContext("/ai-config", Main::handleAiConfig);
        server.createContext("/auto-align", Main::handleAutoAlign);
        server.createContext("/proxy", Main::handleProxy);
        server.createContext("/proxy-cache", Main::handleProxyCache);
        server.createContext("/clip-config", Main::handleClipConfig);
        server.createContext("/preprocess", Main::handlePreprocess);
        server.createContext("/save-diagnostics", Main::handleSaveDiagnostics);

        server.start();
        int port = server.getAddress().getPort();
        // Tauri listens on stdout for this exact handshake line
        System.out.println("READY:" + port);
        System.out.flush();
    }

    private static void handleHealth(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        sendJson(ex, 200, "{\"status\":\"ok\",\"java\":\"" + Runtime.version() + "\"}");
    }

    // GET /proxy?front=/path/to/GPFR0001.MP4&back=/path/to/GPBK0001.MP4
    private static void handleProxy(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        Map<String, String> params = parseQuery(ex.getRequestURI().getRawQuery());
        String front = params.get("front");
        String back = params.get("back");

        if (front == null || back == null) {
            sendJson(ex, 400, "{\"error\":\"Missing 'front' or 'back' query parameter\"}");
            return;
        }

        try {
            // Hash the pair from + back to get a deterministic proxy directory name
            String key = front + "|" + back;
            byte[] hashBytes = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 6; i++) {
                hex.append(String.format("%02x", hashBytes[i] & 0xff));
            }
            String hash = hex.toString();
            Path dir = Path.of(System.getProperty("java.io.tmpdir"), "fusion_proxies", hash);
            Path frontProxy = dir.resolve("front.mp4");
            Path backProxy = dir.resolve("back.mp4");

            // Both proxies must exist and be non-empty
            boolean needFront = !Files.exists(frontProxy) || Files.size(frontProxy) == 0;
            boolean needBack = !Files.exists(backProxy) || Files.size(backProxy) == 0;

            if (needFront || needBack) {
                Files.createDirectories(dir);
                String ffmpegBin = Files.exists(Path.of("/opt/homebrew/bin/ffmpeg")) ? "/opt/homebrew/bin/ffmpeg" : "ffmpeg";
                // GoPro writes a low-bitrate .LRV preview beside each .MP4 clip;
                // encode the proxy from it when present so ffmpeg never decodes
                // the multi-gigabyte 5.2K master.
                String frontSrc = resolveProxySource(front);
                String backSrc = resolveProxySource(back);
                Process pFront = null;
                Process pBack = null;
                if (needFront) {
                    pFront = new ProcessBuilder(
                            ffmpegBin, "-y", "-i", frontSrc,
                            "-vf", "scale=1024:1024", "-pix_fmt", "yuv420p",
                            "-c:v", "hevc_videotoolbox", "-b:v", "6M", "-tag:v", "hvc1",
                            "-c:a", "aac", "-b:a", "128k",
                            frontProxy.toString()
                    ).redirectErrorStream(true).start();
                }
                if (needBack) {
                    pBack = new ProcessBuilder(
                            ffmpegBin, "-y", "-i", backSrc,
                            "-vf", "scale=1024:1024", "-pix_fmt", "yuv420p",
                            "-c:v", "hevc_videotoolbox", "-b:v", "6M", "-tag:v", "hvc1",
                            "-an",
                            backProxy.toString()
                    ).redirectErrorStream(true).start();
                }
                if (pFront != null) {
                    pFront.getInputStream().readAllBytes();
                    if (pFront.waitFor() != 0) {
                        sendJson(ex, 500, "{\"error\":\"ffmpeg front proxy failed\"}");
                        return;
                    }
                }
                if (pBack != null) {
                    pBack.getInputStream().readAllBytes();
                    if (pBack.waitFor() != 0) {
                        sendJson(ex, 500, "{\"error\":\"ffmpeg back proxy failed\"}");
                        return;
                    }
                }
            }


            Map<String, Object> result = new LinkedHashMap<>();
            result.put("front", frontProxy.toString());
            result.put("back", backProxy.toString());
            sendJson(ex, 200, Json.write(result));
        } catch (Exception e) {
            sendJson(ex, 500, "{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        }
    }

    // Prefers a sibling GoPro .LRV/.lrv preview (same base name, .MP4/.mp4
    // extension swapped for .LRV/.lrv) over the multi-gigabyte .MP4 master,
    // since it carries the same frames at far lower bitrate. Falls back to the
    // original path when no preview exists.
    private static String resolveProxySource(String mp4Path) {
        String name = Path.of(mp4Path).getFileName().toString();
        String candidate = null;
        if (name.endsWith(".MP4")) {
            candidate = mp4Path.substring(0, mp4Path.length() - 4) + ".LRV";
        } else if (name.endsWith(".mp4")) {
            candidate = mp4Path.substring(0, mp4Path.length() - 4) + ".lrv";
        }
        if (candidate != null && Files.isRegularFile(Path.of(candidate))) {
            return candidate;
        }
        return mp4Path;
    }

    // GET /proxy-cache
    // Reports the disk footprint of generated proxies: total bytes and regular-file
    // count across ${java.io.tmpdir}/fusion_proxies (0/0 when the dir is absent).
    // DELETE /proxy-cache
    // Recursively deletes every file and subdirectory inside fusion_proxies, keeps
    // (recreates) the empty root, and reports the now-empty state.
    private static void handleProxyCache(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        String method = ex.getRequestMethod().toUpperCase(Locale.ROOT);
        if (!"GET".equals(method) && !"DELETE".equals(method)) {
            sendJson(ex, 405, "{\"error\":\"Method not allowed\"}");
            return;
        }
        Path root = Path.of(System.getProperty("java.io.tmpdir"), "fusion_proxies");
        try {
            if ("GET".equals(method)) {
                long bytes = 0;
                int files = 0;
                if (Files.isDirectory(root)) {
                    try (Stream<Path> walk = Files.walk(root)) {
                        for (Path p : walk.filter(Files::isRegularFile).toList()) {
                            bytes += Files.size(p);
                            files++;
                        }
                    }
                }
                sendJson(ex, 200, "{\"bytes\":" + bytes + ",\"files\":" + files + "}");
            } else {
                if (Files.isDirectory(root)) {
                    // Deepest paths first so files are removed before their parents.
                    try (Stream<Path> walk = Files.walk(root)) {
                        walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                            try {
                                Files.delete(p);
                            } catch (IOException ignored) {
                                // best-effort: skip anything we cannot delete
                            }
                        });
                    }
                }
                Files.createDirectories(root);
                sendJson(ex, 200, "{\"bytes\":0,\"files\":0}");
            }
        } catch (Exception e) {
            sendJson(ex, 500, "{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        }
    }

    // ================= Per-clip calibration presets =================

    // Resolves the per-clip preset path: <footage_root>/.fusionstudio/<hash>.json,
    // where footage_root is two levels up from the Front MP4 and <hash> is the first
    // 12 hex chars of SHA-256(front + "|" + back). Falls back to
    // ~/.config/fusionstudio/clips/<hash>.json when the footage location is missing
    // or read-only, so presets still persist on read-only media.
    private static Path clipConfigPath(String front, String back) {
        String hash = sha256Hex12(front + "|" + back);
        Path root = null;
        try {
            Path parent = Path.of(front).toAbsolutePath().getParent();
            if (parent != null) root = parent.getParent();
        } catch (RuntimeException ignored) {
            // malformed path: use the user-home fallback
        }
        if (root != null && Files.isDirectory(root) && Files.isWritable(root)) {
            return root.resolve(".fusionstudio").resolve(hash + ".json");
        }
        return Path.of(System.getProperty("user.home"), ".config", "fusionstudio", "clips", hash + ".json");
    }

    // First 12 hex chars (48 bits) of the SHA-256 digest: long enough for a
    // collision-free clip-pair key without writing all 64 chars into the filename.
    private static String sha256Hex12(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(12);
            for (int i = 0; i < 6; i++) {
                // & 0xff: bytes are signed, so without the mask a negative byte
                // would format as 8 hex chars and break the 12-char key length.
                hex.append(String.format("%02x", digest[i] & 0xff));
            }
            return hex.toString();
        } catch (Exception e) {
            // SHA-256 is a mandatory JCE algorithm so this is effectively
            // unreachable; degrade to a stable digest rather than break /scan.
            return String.format("%012x", input.hashCode() & 0xffffffffL);
        }
    }

    // GET /clip-config?front=...&back=...
    // Returns the saved CalibrationParams JSON for this clip pair (200 with the raw
    // file contents), or 200 with {"configured":false} when no preset exists yet.
    // POST /clip-config?front=...&back=...
    // Body is the CalibrationParams JSON; writes it to the preset file.
    // DELETE /clip-config?front=...&back=...
    // Removes the preset file if present.
    private static void handleClipConfig(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        Map<String, String> params = parseQuery(ex.getRequestURI().getRawQuery());
        String front = params.get("front");
        String back = params.get("back");
        if (front == null || back == null) {
            sendJson(ex, 400, "{\"error\":\"Missing 'front' or 'back' query parameter\"}");
            return;
        }
        try {
            Path path = clipConfigPath(front, back);
            String method = ex.getRequestMethod().toUpperCase(Locale.ROOT);
            if ("GET".equals(method)) {
                if (Files.isRegularFile(path)) {
                    sendJson(ex, 200, Files.readString(path, StandardCharsets.UTF_8));
                } else {
                    sendJson(ex, 200, "{\"configured\":false}");
                }
            } else if ("POST".equals(method)) {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (body.isBlank()) {
                    sendJson(ex, 400, "{\"error\":\"Empty request body\"}");
                    return;
                }
                Files.createDirectories(path.getParent());
                Files.writeString(path, body, StandardCharsets.UTF_8);
                sendJson(ex, 200, "{\"status\":\"saved\"}");
            } else if ("DELETE".equals(method)) {
                Files.deleteIfExists(path);
                sendJson(ex, 200, "{\"status\":\"deleted\"}");
            } else {
                sendJson(ex, 405, "{\"error\":\"Method not allowed\"}");
            }
        } catch (Exception e) {
            sendJson(ex, 500, "{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        }
    }

    // ================= Topaz-style hardware preprocessing =================

    // The per-clip pair of prepared (denoised, sharpened, square, frame-synced)
    // outputs that /preprocess encodes and /scan reports on.
    private record PreparedPaths(Path front, Path back) {
    }

    // Resolves the prepared pair: <footage_root>/.fusionstudio/prepared/<hash>_front.mp4
    // and <hash>_back.mp4, where footage_root is two levels up from the Front MP4 and
    // <hash> is the first 12 hex chars of SHA-256(front + "|" + back) — the same root
    // resolution as clipConfigPath. Falls back to ~/.config/fusionstudio/prepared/
    // when the footage location is missing or read-only.
    private static PreparedPaths preparedPaths(String front, String back) {
        String hash = sha256Hex12(front + "|" + back);
        Path root = null;
        try {
            Path parent = Path.of(front).toAbsolutePath().getParent();
            if (parent != null) root = parent.getParent();
        } catch (RuntimeException ignored) {
            // malformed path: use the user-home fallback
        }
        Path dir;
        if (root != null && Files.isDirectory(root) && Files.isWritable(root)) {
            dir = root.resolve(".fusionstudio").resolve("prepared");
        } else {
            dir = Path.of(System.getProperty("user.home"), ".config", "fusionstudio", "prepared");
        }
        return new PreparedPaths(dir.resolve(hash + "_front.mp4"), dir.resolve(hash + "_back.mp4"));
    }

    // True when both prepared files exist and are non-empty: the clip has a valid,
    // fully encoded prepared pair and the frontend can load it directly.
    private static boolean isPrepared(PreparedPaths prepared) {
        try {
            return Files.isRegularFile(prepared.front()) && Files.size(prepared.front()) > 0
                    && Files.isRegularFile(prepared.back()) && Files.size(prepared.back()) > 0;
        } catch (IOException e) {
            return false;
        }
    }

    // A finished ffmpeg process: its full (redirected) stdout log and exit code.
    private record FfmpegResult(String log, int exitCode) {
    }

    // Reads a process's stdout to EOF and waits for it to exit. Run concurrently
    // per encoder on FFMPEG_OUTPUT_EXECUTOR so a pipe buffer filling up can never
    // stall one lens while the other is still encoding.
    private static FfmpegResult drainAndWait(Process p) {
        try {
            String log = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return new FfmpegResult(log, p.waitFor());
        } catch (IOException e) {
            return new FfmpegResult("Failed to read ffmpeg output: " + e.getMessage(), -1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new FfmpegResult("Interrupted while waiting for ffmpeg", -1);
        }
    }

    // Builds the per-lens -vf enhancement chain: optional hqdn3d temporal/spatial
    // denoise, optional cas (Contrast Adaptive Sharpening) Topaz-style detail, then
    // the sensor-aspect scale. -pix_fmt yuv420p is passed as a separate encoder
    // option so the output is always even-dimensioned (2704:2624 and 2048:1988
    // both are) regardless of toggles.
    private static String preprocessFilterChain(boolean denoise, boolean sharpen, int resolution) {
        // Keep the 2704:2624 fisheye circle aspect so the lens is not vertically
        // stretched: the 2048 tier carries the same ratio with an even height
        // (2048 * 2624 / 2704 = 1987.4 -> 1988).
        int height = (resolution == 2704) ? 2624 : 1988;
        StringBuilder chain = new StringBuilder();
        if (denoise) {
            chain.append("hqdn3d=3.0:2.0:4.5:3.0");
        }
        if (sharpen) {
            if (chain.length() > 0) chain.append(',');
            chain.append("cas=0.45");
        }
        if (chain.length() > 0) chain.append(',');
        chain.append("scale=").append(resolution).append(':').append(height);
        return chain.toString();
    }

    // Reads a boolean field from the payload (false when absent or non-boolean).
    private static boolean booleanField(Map<String, Object> payload, String key) {
        return payload.get(key) instanceof Boolean b && b;
    }

    // Coerces a JSON value (number or numeric string) to an Integer, else null.
    private static Integer coerceInt(Object value) {
        if (value instanceof Number n) {
            return n.intValue();
        }
        if (value instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    // POST /preprocess
    // Body: {"front": "...", "back": "...", "denoise": true|false, "sharpen": true|false,
    //        "autoBalance": true|false, "resolution": 2704|2048}
    // Hardware-encodes (hevc_videotoolbox) a denoised/sharpened sensor-aspect
    // (2704:2624) proxy pair for the clip into the prepared directory, time-shifting the back lens by the tmcd
    // offset when it exceeds 1 ms so the pair is permanently frame-synced. The
    // outputs persist on disk; /scan then reports hasPrepared for the clip.
    // DELETE /preprocess?front=...&back=...
    // Removes both prepared files when present.
    private static void handlePreprocess(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        String method = ex.getRequestMethod().toUpperCase(Locale.ROOT);

        if ("DELETE".equals(method)) {
            Map<String, String> params = parseQuery(ex.getRequestURI().getRawQuery());
            String front = params.get("front");
            String back = params.get("back");
            if (front == null || back == null) {
                sendJson(ex, 400, "{\"error\":\"Missing 'front' or 'back' query parameter\"}");
                return;
            }
            try {
                PreparedPaths prepared = preparedPaths(front, back);
                Files.deleteIfExists(prepared.front());
                Files.deleteIfExists(prepared.back());
                sendJson(ex, 200, "{\"status\":\"deleted\"}");
            } catch (Exception e) {
                sendJson(ex, 500, "{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
            }
            return;
        }

        if (!"POST".equals(method)) {
            sendJson(ex, 405, "{\"error\":\"Method not allowed\"}");
            return;
        }

        String body;
        try {
            body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            sendJson(ex, 400, "{\"error\":\"Failed to read request body\"}");
            return;
        }
        Map<String, Object> payload;
        try {
            payload = Json.parseObject(body);
        } catch (RuntimeException e) {
            sendJson(ex, 400, "{\"error\":\"Request body is not valid JSON: " + escapeJson(e.getMessage()) + "\"}");
            return;
        }

        String front = stringField(payload, "front");
        String back = stringField(payload, "back");
        if (front.isBlank() || back.isBlank()) {
            sendJson(ex, 400, "{\"error\":\"Required fields: front, back\"}");
            return;
        }
        boolean denoise = booleanField(payload, "denoise");
        boolean sharpen = booleanField(payload, "sharpen");
        // autoBalance is part of the request contract (the frontend toggle rides
        // along with every call); the enhancement chain currently applies the fixed
        // denoise/sharpen/scale stages, so the flag is accepted but does not alter
        // the ffmpeg graph yet.
        int resolution = 2704;
        Object resValue = payload.get("resolution");
        if (resValue != null) {
            Integer res = coerceInt(resValue);
            if (res == null || (res != 2704 && res != 2048)) {
                sendJson(ex, 400, "{\"error\":\"'resolution' must be 2704 or 2048\"}");
                return;
            }
            resolution = res;
        }

        try {
            PreparedPaths prepared = preparedPaths(front, back);
            Files.createDirectories(prepared.front().getParent());

            // Automatic tmcd timecode sync: shift the back input so both prepared
            // outputs start on the same global frame when the offset exceeds 1 ms.
            double backOffsetSec = GpmfExtractor.extractBackOffsetSec(Path.of(front), Path.of(back));
            boolean shiftBack = Math.abs(backOffsetSec) > 0.001;

            String ffmpegBin = Files.exists(Path.of("/opt/homebrew/bin/ffmpeg")) ? "/opt/homebrew/bin/ffmpeg" : "ffmpeg";
            String chain = preprocessFilterChain(denoise, sharpen, resolution);

            // Encode both lenses concurrently (mirrors /proxy): two VideoToolbox
            // sessions run in parallel since they write to different outputs.
            Process pFront = new ProcessBuilder(
                    ffmpegBin, "-y", "-i", front,
                    "-vf", chain, "-pix_fmt", "yuv420p",
                    "-c:v", "hevc_videotoolbox", "-b:v", "45M", "-tag:v", "hvc1", "-an",
                    prepared.front().toString()
            ).redirectErrorStream(true).start();
            List<String> backCmd = new ArrayList<>(List.of(ffmpegBin, "-y"));
            if (shiftBack) {
                backCmd.add("-itsoffset");
                backCmd.add(String.format(Locale.ROOT, "%.4f", backOffsetSec));
            }
            backCmd.addAll(List.of("-i", back,
                    "-vf", chain, "-pix_fmt", "yuv420p",
                    "-c:v", "hevc_videotoolbox", "-b:v", "45M", "-tag:v", "hvc1", "-an",
                    prepared.back().toString()));
            Process pBack = new ProcessBuilder(backCmd).redirectErrorStream(true).start();

            // Drain both lenses' pipe output concurrently (one virtual thread each)
            // so neither encoder can block on a full pipe buffer.
            CompletableFuture<FfmpegResult> frontFuture =
                    CompletableFuture.supplyAsync(() -> drainAndWait(pFront), FFMPEG_OUTPUT_EXECUTOR);
            CompletableFuture<FfmpegResult> backFuture =
                    CompletableFuture.supplyAsync(() -> drainAndWait(pBack), FFMPEG_OUTPUT_EXECUTOR);
            FfmpegResult frontResult = frontFuture.join();
            FfmpegResult backResult = backFuture.join();
            String frontLog = frontResult.log();
            String backLog = backResult.log();
            int frontExit = frontResult.exitCode();
            int backExit = backResult.exitCode();
            if (frontExit != 0 || backExit != 0) {
                // Remove partial outputs so a later /scan never reports a broken pair.
                Files.deleteIfExists(prepared.front());
                Files.deleteIfExists(prepared.back());
                String log = frontExit != 0 ? frontLog : backLog;
                sendJson(ex, 500, "{\"error\":\"ffmpeg preprocess failed (front=" + frontExit
                        + ", back=" + backExit + ")\",\"log\":\"" + escapeJson(log) + "\"}");
                return;
            }

            sendJson(ex, 200, "{\"front\":\"" + escapeJson(prepared.front().toString())
                    + "\",\"back\":\"" + escapeJson(prepared.back().toString()) + "\"}");
        } catch (Exception e) {
            sendJson(ex, 500, "{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        }
    }

    // GET /scan?dir=/path/to/folder
    private static void handleScan(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        Map<String, String> params = parseQuery(ex.getRequestURI().getRawQuery());
        String dirStr = params.get("dir");
        if (dirStr == null || dirStr.isBlank()) {
            sendJson(ex, 400, "{\"error\":\"Missing 'dir' query parameter\"}");
            return;
        }

        Path root = Path.of(dirStr);
        if (!Files.isDirectory(root)) {
            sendJson(ex, 404, "{\"error\":\"Directory not found\"}");
            return;
        }

        Map<String, Path> fronts = new HashMap<>();
        Map<String, Path> backs = new HashMap<>();

        try (Stream<Path> walk = Files.walk(root, 3)) {
            walk.filter(Files::isRegularFile).forEach(p -> {
                String name = p.getFileName().toString();
                Matcher m = FUSION_PATTERN.matcher(name);
                if (m.matches()) {
                    String prefix = m.group(1).toUpperCase();
                    String clipId = prefix.length() == 4 && (prefix.startsWith("GF") || prefix.startsWith("GB"))
                            ? prefix.substring(2) + "_" + m.group(2)
                            : m.group(2);
                    if (prefix.startsWith("GPFR") || prefix.startsWith("GF")) {
                        fronts.put(clipId, p.toAbsolutePath());
                    } else {
                        backs.put(clipId, p.toAbsolutePath());
                    }
                }
            });
        }

        List<String> keys = new ArrayList<>(fronts.keySet());
        keys.retainAll(backs.keySet());
        keys.sort(Comparator.naturalOrder());

        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < keys.size(); i++) {
            String id = keys.get(i);
            if (i > 0) json.append(',');
            String frontPath = fronts.get(id).toString();
            String backPath = backs.get(id).toString();
            String wavPath = findMatchingWav(backPath);
            PreparedPaths prepared = preparedPaths(frontPath, backPath);
            boolean hasPrepared = isPrepared(prepared);
            json.append("{\"id\":\"").append(escapeJson(id)).append("\",")
                .append("\"front\":\"").append(escapeJson(frontPath)).append("\",")
                .append("\"back\":\"").append(escapeJson(backPath)).append("\",")
                .append("\"hasConfig\":").append(Files.isRegularFile(clipConfigPath(frontPath, backPath)))
                .append(",\"hasPrepared\":").append(hasPrepared);
            if (hasPrepared) {
                // The frontend loads the prepared pair directly from these paths,
                // so they ride along whenever the pair is valid.
                json.append(",\"preparedFront\":\"").append(escapeJson(prepared.front().toString())).append("\",")
                    .append("\"preparedBack\":\"").append(escapeJson(prepared.back().toString())).append("\"");
            }
            if (wavPath != null) {
                json.append(",\"wav\":\"").append(escapeJson(wavPath)).append("\"");
            }
            json.append('}');
        }
        json.append(']');
        sendJson(ex, 200, json.toString());
    }

    // GET /telemetry?front=/path/to/GPFR0001.MP4&back=/path/to/GPBK0001.MP4&beta=0.05
    // (also accepts the legacy single-file form: file=/path/to/GPFR0001.MP4)
    private static void handleTelemetry(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        Map<String, String> params = parseQuery(ex.getRequestURI().getRawQuery());
        String frontStr = params.get("front");
        String backStr = params.get("back");
        String fileStr = (frontStr != null && !frontStr.isBlank()) ? frontStr : params.get("file");
        if (fileStr == null || fileStr.isBlank()) {
            sendJson(ex, 400, "{\"error\":\"Missing 'file'/'front' query parameter\"}");
            return;
        }
        float beta = Float.parseFloat(params.getOrDefault("beta", "0.05"));

        // Automatic tmcd timecode sync: report the Front/Back start-frame offset in
        // seconds when both paths are supplied (0.0 when either lacks a tmcd track
        // or is unreadable).
        double backOffsetSec = 0.0;
        if (backStr != null && !backStr.isBlank()) {
            try {
                backOffsetSec = GpmfExtractor.extractBackOffsetSec(Path.of(fileStr), Path.of(backStr));
            } catch (IOException ignored) {
                // unreadable clip: report a zero offset rather than fail the telemetry load
            }
        }

        try {
            TelemetryData raw = new GpmfExtractor().extract(Path.of(fileStr));
            List<OrientationSample> quats = new MadgwickAHRS(beta).computeOrientations(raw);

            // A 7-minute clip at the gyro's native rate yields 1.3M+ orientation
            // samples (~80 MB of JSON). Stride-sample down to ~40k samples so the
            // response stays manageable; the frontend SLERPs between them anyway.
            int total = quats.size();
            int step = Math.max(1, total / 40000);
            List<OrientationSample> sampled;
            if (step == 1) {
                sampled = quats;
            } else {
                sampled = new ArrayList<>(total / step + 2);
                for (int i = 0; i < total; i += step) {
                    sampled.add(quats.get(i));
                }
                // Always include the final sample so the timeline ends on the last frame.
                if ((total - 1) % step != 0) {
                    sampled.add(quats.get(total - 1));
                }
            }

            StringBuilder json = new StringBuilder(sampled.size() * 64 + 64);
            json.append("{\"count\":").append(sampled.size())
                .append(",\"backOffsetSec\":").append(String.format(Locale.ROOT, "%.6f", backOffsetSec))
                .append(",\"samples\":[");
            for (int i = 0; i < sampled.size(); i++) {
                OrientationSample s = sampled.get(i);
                if (i > 0) json.append(',');
                json.append("{\"t\":").append(String.format("%.5f", s.timestampSec()))
                    .append(",\"w\":").append(String.format("%.6f", s.w()))
                    .append(",\"x\":").append(String.format("%.6f", s.x()))
                    .append(",\"y\":").append(String.format("%.6f", s.y()))
                    .append(",\"z\":").append(String.format("%.6f", s.z()))
                    .append('}');
            }
            json.append("]}");
            sendJson(ex, 200, json.toString());
        } catch (Exception e) {
            sendJson(ex, 500, "{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        }
    }

    // GET /export?front=...&back=...&out=...&lensFovDeg=195
    // Optional range trimming: startSec / endSec (seconds) trim the output via
    // fast keyframe-accurate input seeking on every input plus an output duration.
    // Optional resolution: width / height (pixels, default 3840x1920).
    // Optional skipTimecodeSync=true: skip the tmcd -itsoffset when the sources
    // are the already-synced prepared pair.
    private static void handleExport(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        Map<String, String> params = parseQuery(ex.getRequestURI().getRawQuery());
        String front = params.get("front");
        String back = params.get("back");
        String out = params.get("out");
        String startSec = params.get("startSec");
        String endSec = params.get("endSec");

        if (front == null || back == null || out == null) {
            sendJson(ex, 400, "{\"error\":\"Required params: front, back, out\"}");
            return;
        }

        Integer width = optionalDimension(params, "width", 3840);
        Integer height = optionalDimension(params, "height", 1920);
        if (width == null || height == null) {
            sendJson(ex, 400, "{\"error\":\"Invalid 'width'/'height': must be integers between " + MIN_DIM + " and " + MAX_DIM + "\"}");
            return;
        }

        String bitrate = Math.max(20, Math.round((width * (long) height) / 122880.0)) + "M";
        var cal = parseCalibration(params);
        var maps = StitchMapGenerator.generateOrGetCached(width, height, cal);

        String ffmpegBin = Files.exists(Path.of("/opt/homebrew/bin/ffmpeg")) ? "/opt/homebrew/bin/ffmpeg" : "ffmpeg";
        String wavPath = findMatchingWav(back);
        String backItsoffset = skipTimecodeSyncParam(params) ? null : backItsoffsetArg(front, back);
        List<String> cmd = new ArrayList<>();
        cmd.add(ffmpegBin);
        cmd.add("-y");
        // Inputs 0 and 1: front and back MP4 (with optional -ss seeking)
        addSeekAndInputs(cmd, startSec, front, back, null, backItsoffset);
        // Inputs 2..6: precomputed stitch remap & feather PGMs
        cmd.add("-i"); cmd.add(maps.frontX().toString());
        cmd.add("-i"); cmd.add(maps.frontY().toString());
        cmd.add("-i"); cmd.add(maps.backX().toString());
        cmd.add("-i"); cmd.add(maps.backY().toString());
        cmd.add("-i"); cmd.add(maps.alpha().toString());
        // Inputs 7..8 (optional): radial edge-lift gain PGMs, pushing the
        // ambisonic WAV to input 9 when the lift is active.
        int wavInput = 7;
        if (cal.edgeLift() > 0.0) {
            cmd.add("-i"); cmd.add(maps.frontLift().toString());
            cmd.add("-i"); cmd.add(maps.backLift().toString());
            wavInput = 9;
        }
        // Input wavInput (optional): 4-channel ambisonic WAV
        if (wavPath != null) {
            if (startSec != null && !startSec.isBlank()) {
                cmd.add("-ss");
                cmd.add(startSec);
            }
            cmd.add("-i");
            cmd.add(wavPath);
        }
        cmd.add("-filter_complex");
        cmd.add(stitchFilterChain(cal, cal.edgeLift() > 0.0) + "[v]");



        cmd.add("-map");
        cmd.add("[v]");
        if (wavPath != null) {
            cmd.add("-map");
            cmd.add(wavInput + ":a");
        } else {
            cmd.add("-map");
            cmd.add("0:a?");
        }

        cmd.add("-c:v");
        cmd.add("hevc_videotoolbox");
        cmd.add("-b:v");
        cmd.add(bitrate);
        cmd.add("-tag:v");
        cmd.add("hvc1");
        if (wavPath != null) {
            // GoPro Fusion ambisonic mics record 4 low-level channels; decoding
            // them as a plain stereo track yields quiet audio. Fold the ambisonic
            // channels into a full-volume stereo mix and normalize loudness so the
            // clip plays at full volume in YouTube/VLC.
            cmd.add("-af");
            cmd.add("pan=stereo|FL=c0+0.5*c1|FR=c0-0.5*c1,loudnorm=I=-14:TP=-1.0:LRA=11");
        }
        cmd.add("-c:a");
        cmd.add("aac");
        cmd.add("-b:a");
        cmd.add(wavPath != null ? "384k" : "320k");
        appendTrimDuration(cmd, startSec, endSec);
        // -strict unofficial is required for FFmpeg to actually write the
        // sv3d/st3d spherical boxes into the MP4 container; without it the
        // 360 metadata is silently skipped.
        cmd.add("-strict");
        cmd.add("unofficial");
        // 360-degree metadata so players (YouTube, VLC) treat the output as
        // spherical equirectangular video rather than a flat frame.
        cmd.add("-metadata:s:v:0");
        cmd.add("spherical=1");
        cmd.add("-metadata:s:v:0");
        cmd.add("projection=equirectangular");
        cmd.add("-metadata:s:v:0");
        cmd.add("stereo_mode=mono");
        cmd.add("-brand");
        cmd.add("qt");
        cmd.add(out);

        try {
            Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String log = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int exit = proc.waitFor();
            if (exit == 0) {
                // Embed the GSpherical XML descriptor so VLC/YouTube treat the
                // output as 360-degree spherical video.
                injectSv3dBox(Path.of(out));
                sendJson(ex, 200, "{\"status\":\"completed\",\"output\":\"" + escapeJson(out) + "\"}");
            } else {
                sendJson(ex, 500, "{\"error\":\"FFmpeg exited with code " + exit + "\",\"log\":\"" + escapeJson(log) + "\"}");
            }
        } catch (Exception e) {
            sendJson(ex, 500, "{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        }
    }

    // POST /export-overcapture?front=...&back=...&out=...&lensFovDeg=195
    // Body: one "timeSec,yawDeg,pitchDeg,rollDeg,fovDeg[,easing]" line per virtual
    // camera keyframe; the optional easing picks the curve into the next keyframe
    // ("smoothstep" (default), "linear", or "hold"). Optional resolution: width /
    // height (pixels, default 1920x1080). Optional skipTimecodeSync=true: skip
    // the tmcd -itsoffset when exporting from the already-synced prepared pair.
    private static void handleExportOvercapture(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        Map<String, String> params = parseQuery(ex.getRequestURI().getRawQuery());
        String front = params.get("front");
        String back = params.get("back");
        String out = params.get("out");
        String startSec = params.get("startSec");
        String endSec = params.get("endSec");
        double startOffset = (startSec != null && !startSec.isBlank()) ? Double.parseDouble(startSec) : 0.0;

        if (front == null || back == null || out == null) {
            sendJson(ex, 400, "{\"error\":\"Required params: front, back, out\"}");
            return;
        }

        Integer width = optionalDimension(params, "width", 1920);
        Integer height = optionalDimension(params, "height", 1080);
        if (width == null || height == null) {
            sendJson(ex, 400, "{\"error\":\"Invalid 'width'/'height': must be integers between " + MIN_DIM + " and " + MAX_DIM + "\"}");
            return;
        }

        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);

        Path cmdFile = Files.createTempFile("fusion_cmd_", ".txt");
        try {
            String script = buildOvercaptureCurve(body, startOffset);
            Files.writeString(cmdFile, script);

            String bitrate = Math.max(20, Math.round((width * (long) height) / 122880.0)) + "M";
            var cal = parseCalibration(params);
            var maps = StitchMapGenerator.generateOrGetCached(3840, 1920, cal);

            String ffmpegBin = Files.exists(Path.of("/opt/homebrew/bin/ffmpeg")) ? "/opt/homebrew/bin/ffmpeg" : "ffmpeg";
            String wavPath = findMatchingWav(back);
            String backItsoffset = skipTimecodeSyncParam(params) ? null : backItsoffsetArg(front, back);
            List<String> cmd = new ArrayList<>();
            cmd.add(ffmpegBin);
            cmd.add("-y");
            // Inputs 0 and 1: front and back MP4 (with optional -ss seeking)
            addSeekAndInputs(cmd, startSec, front, back, null, backItsoffset);
            // Inputs 2..6: precomputed stitch remap & feather PGMs
            cmd.add("-i"); cmd.add(maps.frontX().toString());
            cmd.add("-i"); cmd.add(maps.frontY().toString());
            cmd.add("-i"); cmd.add(maps.backX().toString());
            cmd.add("-i"); cmd.add(maps.backY().toString());
            cmd.add("-i"); cmd.add(maps.alpha().toString());
            // Inputs 7..8 (optional): radial edge-lift gain PGMs, pushing the
            // ambisonic WAV to input 9 when the lift is active.
            int wavInput = 7;
            if (cal.edgeLift() > 0.0) {
                cmd.add("-i"); cmd.add(maps.frontLift().toString());
                cmd.add("-i"); cmd.add(maps.backLift().toString());
                wavInput = 9;
            }
            // Input wavInput (optional): 4-channel ambisonic WAV
            if (wavPath != null) {
                if (startOffset > 0) {
                    cmd.add("-ss");
                    cmd.add(startSec);
                }
                cmd.add("-i");
                cmd.add(wavPath);
            }
            cmd.add("-filter_complex");
            cmd.add(stitchFilterChain(cal, cal.edgeLift() > 0.0)
                    + ",sendcmd=f=" + cmdFile + ",v360@cam=equirect:flat:w=" + width + ":h=" + height + ":h_fov=95:reset_rot=1[v]");

            cmd.add("-map");
            cmd.add("[v]");
            if (wavPath != null) {
                cmd.add("-map");
                cmd.add(wavInput + ":a");
            } else {
                cmd.add("-map");
                cmd.add("0:a?");
            }

            cmd.add("-c:v");
            cmd.add("hevc_videotoolbox");
            cmd.add("-b:v");
            cmd.add(bitrate);
            cmd.add("-tag:v");
            cmd.add("hvc1");
            if (wavPath != null) {
                // GoPro Fusion ambisonic mics record 4 low-level channels; decoding
                // them as a plain stereo track yields quiet audio. Fold the ambisonic
                // channels into a full-volume stereo mix and normalize loudness so the
                // clip plays at full volume in YouTube/VLC.
                cmd.add("-af");
                cmd.add("pan=stereo|FL=c0+0.5*c1|FR=c0-0.5*c1,loudnorm=I=-14:TP=-1.0:LRA=11");
            }
            cmd.add("-c:a");
            cmd.add("aac");
            cmd.add("-b:a");
            cmd.add(wavPath != null ? "384k" : "320k");
            if (endSec != null && !endSec.isBlank()) {
                cmd.add("-t");
                cmd.add(String.format("%.3f", Double.parseDouble(endSec) - startOffset));
            }
            cmd.add(out);

            Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String log = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int exit = proc.waitFor();
            if (exit == 0) {
                sendJson(ex, 200, "{\"status\":\"completed\",\"output\":\"" + escapeJson(out) + "\"}");
            } else {
                sendJson(ex, 500, "{\"error\":\"FFmpeg exited with code " + exit + "\",\"log\":\"" + escapeJson(log) + "\"}");
            }
        } catch (Exception e) {
            sendJson(ex, 500, "{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        } finally {
            try {
                Files.deleteIfExists(cmdFile);
            } catch (IOException ignored) {
                // best-effort cleanup
            }
        }
    }

    // One OverCapture virtual-camera keyframe parsed from the /export-overcapture
    // body: "timeSec,yawDeg,pitchDeg,rollDeg,fovDeg[,easing]". The optional easing
    // selects the curve into the following keyframe: "hold" freezes this key's
    // framing until an instant cut, "linear" interpolates at constant speed, and
    // anything else (the default) is the viewport's smoothstep ease-in/out.
    private record OvercaptureKeyframe(double timeSec, double yawDeg, double pitchDeg,
                                       double rollDeg, double fovDeg, String easing) {
    }

    // Bakes the keyframe body into the ffmpeg v360@cam sendcmd script: samples the
    // camera at OVERCAPTURE_CURVE_FPS from t=0 to the last keyframe, easing each
    // segment [k0, k1] with k0's curve exactly like the viewport's sampleKeyframes
    // (yaw always takes the shortest angular path), and clamps h_fov to
    // [OVERCAPTURE_MIN_FOV_DEG, OVERCAPTURE_MAX_FOV_DEG]. ffmpeg holds the final
    // commanded state for the rest of the clip, so no commands are needed past the
    // last keyframe.
    private static String buildOvercaptureCurve(String body, double startOffset) {
        List<OvercaptureKeyframe> kfs = new ArrayList<>();
        for (String line : body.split("\\R")) {
            String[] parts = line.split(",", -1);
            if (parts.length < 5) continue;
            String timeSec = parts[0].trim();
            String yaw = parts[1].trim();
            String pitch = parts[2].trim();
            String roll = parts[3].trim();
            String fov = parts[4].trim();
            if (timeSec.isEmpty() || yaw.isEmpty() || pitch.isEmpty() || roll.isEmpty() || fov.isEmpty()) {
                continue;
            }
            double t = Double.parseDouble(timeSec) - startOffset;
            if (t < 0) continue;
            String easing = parts.length >= 6 ? parts[5].trim().toLowerCase(Locale.ROOT) : "smoothstep";
            kfs.add(new OvercaptureKeyframe(t, Double.parseDouble(yaw), Double.parseDouble(pitch),
                    Double.parseDouble(roll), Double.parseDouble(fov), easing));
        }
        if (kfs.isEmpty()) return "";
        kfs.sort(Comparator.comparingDouble(OvercaptureKeyframe::timeSec));

        double last = kfs.getLast().timeSec();
        double step = 1.0 / OVERCAPTURE_CURVE_FPS;
        StringBuilder script = new StringBuilder();
        for (double t = 0.0; t <= last + step / 2.0; t += step) {
            OvercaptureKeyframe s = sampleOvercaptureKeyframes(kfs, Math.min(t, last));
            double fov = Math.max(OVERCAPTURE_MIN_FOV_DEG, Math.min(OVERCAPTURE_MAX_FOV_DEG, s.fovDeg()));
            script.append(String.format(Locale.ROOT,
                            "%.6f v360@cam yaw %.4f, v360@cam pitch %.4f, v360@cam roll %.4f, v360@cam h_fov %.4f;",
                            t, s.yawDeg(), s.pitchDeg(), s.rollDeg(), fov))
                    .append('\n');
        }
        return script.toString();
    }

    // Viewport-matched camera sampling: before the first keyframe (and from the
    // last one on) the surrounding key's state is returned; inside a segment the
    // start key's easing shapes the interpolation toward the following key.
    private static OvercaptureKeyframe sampleOvercaptureKeyframes(List<OvercaptureKeyframe> kfs, double time) {
        OvercaptureKeyframe first = kfs.getFirst();
        if (time <= first.timeSec()) return first;
        OvercaptureKeyframe last = kfs.getLast();
        if (time >= last.timeSec()) return last;

        // Binary search for the pair of keyframes surrounding `time`
        int lo = 0;
        int hi = kfs.size() - 1;
        while (lo + 1 < hi) {
            int mid = (lo + hi) >>> 1;
            if (kfs.get(mid).timeSec() <= time) lo = mid;
            else hi = mid;
        }

        OvercaptureKeyframe a = kfs.get(lo);
        OvercaptureKeyframe b = kfs.get(hi);
        double span = b.timeSec() - a.timeSec();
        double t = span > 1e-6 ? (time - a.timeSec()) / span : 0.0;

        // 'hold' freezes `a`'s framing for the whole segment; the camera cuts to
        // `b` exactly at b.time, so the next segment starts from there.
        if ("hold".equals(a.easing())) {
            return a;
        }
        double eased = "linear".equals(a.easing()) ? t : t * t * (3.0 - 2.0 * t);
        return new OvercaptureKeyframe(
                a.timeSec(),
                shortestAngleLerp(a.yawDeg(), b.yawDeg(), eased),
                a.pitchDeg() + (b.pitchDeg() - a.pitchDeg()) * eased,
                a.rollDeg() + (b.rollDeg() - a.rollDeg()) * eased,
                a.fovDeg() + (b.fovDeg() - a.fovDeg()) * eased,
                a.easing());
    }

    // Linear interpolation along the shortest angular path so yaw never takes the
    // long way around the 360° circle (mirrors the viewport's shortestAngleLerp).
    private static double shortestAngleLerp(double a, double b, double t) {
        double diff = b - a;
        double wrapped = ((diff % 360.0) + 540.0) % 360.0 - 180.0; // shortest signed delta in [-180, 180)
        return a + wrapped * t;
    }

    // -ss and -itsoffset are per-input options, so each must be repeated before the
    // -i it targets to fast-seek (and time-shift) all inputs to the same start point.
    private static void addSeekAndInputs(List<String> cmd, String startSec, String front, String back,
                                         String wavPath, String backItsoffset) {
        boolean seek = startSec != null && !startSec.isBlank();
        if (seek) {
            cmd.add("-ss");
            cmd.add(startSec);
        }
        cmd.add("-i");
        cmd.add(front);
        if (seek) {
            cmd.add("-ss");
            cmd.add(startSec);
        }
        if (backItsoffset != null) {
            cmd.add("-itsoffset");
            cmd.add(backItsoffset);
        }
        cmd.add("-i");
        cmd.add(back);
        if (wavPath != null) {
            if (seek) {
                cmd.add("-ss");
                cmd.add(startSec);
            }
            cmd.add("-i");
            cmd.add(wavPath);
        }
    }

    // True when the request carries skipTimecodeSync=true: the sources are the
    // already-synced prepared pair (which /preprocess time-shifted), so applying
    // -itsoffset again would shift the back lens twice.
    private static boolean skipTimecodeSyncParam(Map<String, String> params) {
        return "true".equalsIgnoreCase(params.get("skipTimecodeSync"));
    }

    // Automatic tmcd timecode sync: reads the Front/Back start-frame offset and
    // returns it as an -itsoffset argument (4 decimal places) when it exceeds 1 ms.
    // Returns null when the offset is negligible or the tmcd metadata is unreadable,
    // in which case the export runs with no time shift.
    private static String backItsoffsetArg(String front, String back) {
        try {
            double backOffsetSec = GpmfExtractor.extractBackOffsetSec(Path.of(front), Path.of(back));
            if (Math.abs(backOffsetSec) > 0.001) {
                return String.format(Locale.ROOT, "%.4f", backOffsetSec);
            }
        } catch (IOException ignored) {
            // corrupt/missing tmcd track: export without an offset correction
        }
        return null;
    }

    // Appends the output duration (-t) when an end time is given. The duration is
    // endSec minus startSec, since -ss already moved each input's timeline origin.
    private static void appendTrimDuration(List<String> cmd, String startSec, String endSec) {
        if (endSec == null || endSec.isBlank()) return;
        double start = (startSec == null || startSec.isBlank()) ? 0.0 : Double.parseDouble(startSec);
        cmd.add("-t");
        cmd.add(String.format("%.3f", Double.parseDouble(endSec) - start));
    }

    // Reads an optional "width"/"height" query param, falling back to the given
    // default when absent. Returns null when a supplied value is not an integer
    // within [MIN_DIM, MAX_DIM], so callers can reply with a 400.
    private static Integer optionalDimension(Map<String, String> params, String key, int fallback) {
        String raw = params.get(key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            int dim = Integer.parseInt(raw.trim());
            return (dim >= MIN_DIM && dim <= MAX_DIM) ? dim : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ================= AI seam calibration =================

    // GET /ai-config
    // Reports the active vision model config. The raw API key never leaves the
    // sidecar; only a boolean "is a key configured" flag is exposed here.
    private static void handleAiConfig(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        VisionAlignmentClient.AiConfig cfg = new VisionAlignmentClient().loadConfig();
        Map<String, Object> safe = new LinkedHashMap<>();
        safe.put("endpointUrl", cfg.endpointUrl());
        safe.put("model", cfg.model());
        safe.put("visionEnabled", cfg.sendImages());
        safe.put("hasApiKey", !cfg.apiKey().isBlank());
        sendJson(ex, 200, Json.write(safe));
    }

    // POST /auto-align
    // Body: {"calibration": {...}, "metrics": {...}, "images": [dataUrl, ...]}
    // Asks the configured vision model for adjusted seam-calibration values and
    // returns them clamped to safe bounds.
    private static void handleAutoAlign(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        String body;
        try {
            body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            sendJson(ex, 400, "{\"error\":\"Failed to read request body\"}");
            return;
        }

        try {
            String completion = new VisionAlignmentClient().suggestCalibration(body);
            String content = extractAssistantContent(completion);
            sendJson(ex, 200, clampCalibration(content, parseAutoAlignPayload(body)));
        } catch (Exception e) {
            sendJson(ex, 500, "{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        }
    }

    // POST /save-diagnostics
    // Body: {"clipId": "...",
    //        "frontDataUrl": "data:image/png;base64,...",
    //        "backDataUrl": "data:image/png;base64,...",
    //        "stitchedDataUrl": "data:image/png;base64,...",
    //        "previousDataUrl": "data:image/png;base64,...",   (optional)
    //        "calibrationJson": {...} | "...",                 (optional; object or JSON string)
    //        "metricsJson": {...} | "..."}                     (optional; object or JSON string)
    // Writes the raw lens captures, the current stitched frame, the previous stitched
    // frame (when supplied), a formatted diagnostics.json, and a PROMPT.md brief for
    // an external VLM into ~/Desktop/fusion-diag-<clipId>-<timestamp>/, then returns
    // 200 with {"dir":"<output_dir_path>"}.
    private static void handleSaveDiagnostics(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        String body;
        try {
            body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            sendJson(ex, 400, "{\"error\":\"Failed to read request body\"}");
            return;
        }

        Map<String, Object> payload;
        try {
            payload = Json.parseObject(body);
        } catch (RuntimeException e) {
            sendJson(ex, 400, "{\"error\":\"Request body is not valid JSON: " + escapeJson(e.getMessage()) + "\"}");
            return;
        }

        String clipId = stringField(payload, "clipId");
        String frontDataUrl = stringField(payload, "frontDataUrl");
        String backDataUrl = stringField(payload, "backDataUrl");
        String stitchedDataUrl = stringField(payload, "stitchedDataUrl");
        String previousDataUrl = stringField(payload, "previousDataUrl");
        if (clipId.isBlank() || frontDataUrl.isBlank() || backDataUrl.isBlank() || stitchedDataUrl.isBlank()) {
            sendJson(ex, 400, "{\"error\":\"Required fields: clipId, frontDataUrl, backDataUrl, stitchedDataUrl\"}");
            return;
        }

        try {
            Path dir = Path.of(System.getProperty("user.home"), "Desktop",
                    "fusion-diag-" + safeClipId(clipId) + "-" + System.currentTimeMillis());
            Files.createDirectories(dir);

            String capturedAt = Instant.now().toString();
            List<String> images = new ArrayList<>();
            writeDataUrl(dir, images, "front_raw.png", frontDataUrl);
            writeDataUrl(dir, images, "back_raw.png", backDataUrl);
            writeDataUrl(dir, images, "stitched_current.png", stitchedDataUrl);
            if (!previousDataUrl.isBlank()) {
                writeDataUrl(dir, images, "stitched_previous.png", previousDataUrl);
            }

            Map<String, Object> calibration = jsonField(payload, "calibrationJson");
            Map<String, Object> metrics = jsonField(payload, "metricsJson");
            Map<String, Object> diagnostics = new LinkedHashMap<>();
            diagnostics.put("clipId", clipId);
            diagnostics.put("capturedAt", capturedAt);
            diagnostics.put("images", images);
            diagnostics.put("calibration", calibration);
            diagnostics.put("metrics", metrics);
            Files.writeString(dir.resolve("diagnostics.json"), writePretty(diagnostics) + "\n", StandardCharsets.UTF_8);

            Files.writeString(dir.resolve("PROMPT.md"),
                    buildDiagnosticsPrompt(clipId, capturedAt, !previousDataUrl.isBlank(), calibration, metrics),
                    StandardCharsets.UTF_8);

            sendJson(ex, 200, "{\"dir\":\"" + escapeJson(dir.toString()) + "\"}");
        } catch (Exception e) {
            sendJson(ex, 500, "{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        }
    }

    // Decodes a "data:image/png;base64,..." URL (tolerating a bare base64 payload)
    // and writes the PNG bytes to <dir>/<fileName>, recording the file name for the
    // diagnostics manifest.
    private static void writeDataUrl(Path dir, List<String> images, String fileName, String dataUrl) throws IOException {
        int idx = dataUrl.indexOf("base64,");
        String b64 = (idx >= 0) ? dataUrl.substring(idx + "base64,".length()) : dataUrl;
        byte[] png;
        try {
            png = Base64.getDecoder().decode(b64.strip());
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid base64 data URL for " + fileName + ": " + e.getMessage());
        }
        if (png.length == 0) {
            throw new IOException("Empty image payload for " + fileName);
        }
        Files.write(dir.resolve(fileName), png);
        images.add(fileName);
    }

    // Restricts a clip id to filename-safe characters so the diagnostic directory
    // name can never escape the Desktop or carry path separators.
    private static String safeClipId(String clipId) {
        String safe = clipId.replaceAll("[^A-Za-z0-9._-]", "_");
        if (safe.length() > 48) {
            safe = safe.substring(0, 48);
        }
        return safe.isEmpty() ? "clip" : safe;
    }

    private static String stringField(Map<String, Object> payload, String key) {
        Object value = payload.get(key);
        return value instanceof String s ? s : "";
    }

    // Reads a field that may be a JSON object or a stringified JSON object. A
    // malformed string is preserved under a "raw" key so no diagnostic data is lost.
    private static Map<String, Object> jsonField(Map<String, Object> payload, String key) {
        Object value = payload.get(key);
        if (value instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : m.entrySet()) {
                out.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            return out;
        }
        if (value instanceof String s && !s.isBlank()) {
            try {
                return Json.parseObject(s);
            } catch (RuntimeException e) {
                Map<String, Object> raw = new LinkedHashMap<>();
                raw.put("raw", s);
                return raw;
            }
        }
        return new LinkedHashMap<>();
    }

    // Pretty-prints the Map/List/String/Number/Boolean/null shapes produced by
    // Json.parse with 2-space indentation; diagnostics.json is meant to be read by
    // a human or a VLM, not just machine-parsed.
    private static String writePretty(Object value) {
        StringBuilder sb = new StringBuilder();
        writePrettyValue(value, sb, 0);
        return sb.toString();
    }

    private static void writePrettyValue(Object value, StringBuilder sb, int indent) {
        String pad = "  ".repeat(indent);
        String inner = "  ".repeat(indent + 1);
        if (value == null) {
            sb.append("null");
        } else if (value instanceof String s) {
            sb.append(escapeJson(s));
        } else if (value instanceof Boolean b) {
            sb.append(b);
        } else if (value instanceof Number n) {
            sb.append(formatNumber(n.doubleValue()));
        } else if (value instanceof Map<?, ?> m) {
            if (m.isEmpty()) {
                sb.append("{}");
                return;
            }
            sb.append("{\n");
            boolean first = true;
            for (Map.Entry<?, ?> entry : m.entrySet()) {
                if (!first) {
                    sb.append(",\n");
                }
                first = false;
                sb.append(inner).append(escapeJson(String.valueOf(entry.getKey()))).append(": ");
                writePrettyValue(entry.getValue(), sb, indent + 1);
            }
            sb.append('\n').append(pad).append('}');
        } else if (value instanceof List<?> list) {
            if (list.isEmpty()) {
                sb.append("[]");
                return;
            }
            sb.append("[\n");
            boolean first = true;
            for (Object item : list) {
                if (!first) {
                    sb.append(",\n");
                }
                first = false;
                sb.append(inner);
                writePrettyValue(item, sb, indent + 1);
            }
            sb.append('\n').append(pad).append(']');
        }
    }

    // Renders a double as an integer when integral, otherwise with 6 decimal places.
    private static String formatNumber(double d) {
        if (d == Math.rint(d) && !Double.isInfinite(d) && Math.abs(d) < 1e15) {
            return Long.toString((long) d);
        }
        return String.format(Locale.ROOT, "%.6f", d);
    }

    // Renders a Map as a markdown bullet list ("- `key` = value"), or a
    // placeholder line when empty.
    private static String formatParamList(Map<String, Object> map) {
        if (map.isEmpty()) {
            return "_No values supplied._\n";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            sb.append("- `").append(entry.getKey()).append("` = ").append(formatValue(entry.getValue())).append('\n');
        }
        return sb.toString();
    }

    private static String formatValue(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof Number n) {
            return formatNumber(n.doubleValue());
        }
        if (value instanceof String s) {
            return s;
        }
        return Json.write(value);
    }

    // Builds the VLM brief: what each image shows, the active calibration values,
    // the seam metrics, and the diagnosis task with the expected JSON answer shape.
    private static String buildDiagnosticsPrompt(String clipId, String capturedAt, boolean hasPrevious,
                                                 Map<String, Object> calibration, Map<String, Object> metrics) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Fusion Studio Diagnostic Bundle: ").append(clipId).append('\n');
        sb.append('\n');
        sb.append("Captured (UTC): ").append(capturedAt).append('\n');
        sb.append('\n');
        sb.append("## Images in this directory\n\n");
        sb.append("| File | Description |\n");
        sb.append("| --- | --- |\n");
        sb.append("| `front_raw.png` | Front-lens fisheye capture (raw, ~195° FOV) |\n");
        sb.append("| `back_raw.png` | Back-lens fisheye capture (raw, ~195° FOV) |\n");
        sb.append("| `stitched_current.png` | Current equirectangular stitch result |\n");
        if (hasPrevious) {
            sb.append("| `stitched_previous.png` | Previous stitch result, for before/after comparison |\n");
        }
        sb.append('\n');
        sb.append("## Active calibration parameters\n\n");
        sb.append(formatParamList(calibration));
        sb.append('\n');
        sb.append("Key legend:\n");
        sb.append("- `lensFovDeg` — per-lens field of view in degrees.\n");
        sb.append("- `featherDeg` — width of the feather blend band across the back seam.\n");
        sb.append("- `backYawDeg` / `backPitchDeg` / `backRollDeg` — rotational offsets applied to the back lens before stitching.\n");
        sb.append("- `backGain`, `backRedGain`, `backGreenGain`, `backBlueGain`, `backSat` — back-lens exposure, white balance, and saturation match.\n");
        sb.append("- `frontGain`, `frontRedGain`, `frontGreenGain`, `frontBlueGain`, `frontSat` — front-lens exposure, white balance, and saturation.\n");
        sb.append("- `frontCenterX/Y`, `backCenterX/Y`, `frontRadius`, `backRadius` — lens projection centers and radii.\n");
        sb.append("- `edgeLift` — radial edge-brightness lift (0 disables it).\n");
        sb.append('\n');
        sb.append("## Seam metrics\n\n");
        sb.append(formatParamList(metrics));
        sb.append('\n');
        sb.append("## Task\n\n");
        sb.append("You are diagnosing a 360° dual-fisheye stitch. Compare the raw lens captures against the stitched result");
        if (hasPrevious) {
            sb.append(" (and the previous result, if present)");
        }
        sb.append(" and report:\n\n");
        sb.append("1. **Seam geometry** — Is the back hemisphere misaligned with the front (yaw, pitch, or roll offset)?\n");
        sb.append("   Is the feather band too narrow, too wide, or centered on the wrong seam line? Cite the visible\n");
        sb.append("   evidence: duplicate or missing objects, parallax discontinuities, double imaging, or hard edges\n");
        sb.append("   near the back seam (the far side of the frame in the equirectangular view).\n");
        sb.append("2. **Color/exposure mismatch** — Does the back hemisphere differ in brightness, white balance, or\n");
        sb.append("   saturation across the seam? State the direction and approximate magnitude of the needed correction.\n\n");
        sb.append("Answer with a single JSON object containing only the calibration fields you want changed, using\n");
        sb.append("these keys (downstream clamping enforces these safe ranges):\n\n");
        sb.append("- `lensFovDeg` 185–205, `featherDeg` 4–25, `backYawDeg`/`backPitchDeg`/`backRollDeg` -10 to 10,\n");
        sb.append("  `backGain` 0.6–1.4, `backRedGain`/`backBlueGain` 0.88–1.12, `backGreenGain` 0.85–1.15,\n");
        sb.append("  `backSat` 0.80–1.35.\n\n");
        sb.append("```json\n");
        sb.append("{\n");
        sb.append("  \"lensFovDeg\": 195,\n");
        sb.append("  \"featherDeg\": 12,\n");
        sb.append("  \"backYawDeg\": 0,\n");
        sb.append("  \"backPitchDeg\": 0,\n");
        sb.append("  \"backRollDeg\": 0,\n");
        sb.append("  \"backGain\": 1.0,\n");
        sb.append("  \"backRedGain\": 1.0,\n");
        sb.append("  \"backGreenGain\": 1.0,\n");
        sb.append("  \"backBlueGain\": 1.0,\n");
        sb.append("  \"backSat\": 1.0,\n");
        sb.append("  \"notes\": \"one-sentence summary of the diagnosis\"\n");
        sb.append("}\n");
        sb.append("```\n");
        return sb.toString();
    }

    // Pulls the assistant message content string out of a raw chat-completion response.
    private static String extractAssistantContent(String completionJson) throws IOException {
        Map<String, Object> root;
        try {
            root = Json.parseObject(completionJson);
        } catch (RuntimeException e) {
            throw new IOException("AI endpoint returned invalid JSON: " + e.getMessage());
        }
        List<?> choices = asList(root.get("choices"));
        if (choices.isEmpty()) {
            throw new IOException("AI endpoint returned no choices");
        }
        Map<String, Object> message = asMap(asMap(choices.get(0)).get("message"));
        Object content = message.get("content");
        if (!(content instanceof String s) || s.isBlank()) {
            throw new IOException("AI endpoint returned empty completion content");
        }
        return stripToJson(s);
    }

    // Qwen's chat template wraps internal reasoning in an HTML-style
    // pseudo-tag. The literal marker text is assembled from char codes so the
    // source stays stable even if tag text is stripped downstream in transit.
    private static final String LT = String.valueOf((char) 0x3C);
    private static final String GT = String.valueOf((char) 0x3E);
    private static final String TAG_THINK_OPEN = LT + "think" + GT;
    private static final String TAG_THINK_CLOSE = LT + "/think" + GT;

    // Strips chain-of-thought blocks, markdown fences, and surrounding prose,
    // then slices the content from the first '{' to the last '}' so that stray
    // text never breaks Json.parseObject downstream.
    private static String stripToJson(String content) {
        String s = content.strip();
        // Strip Qwen thinking-mode blocks in case a server ever
        // ignores enable_thinking and still emits them.
        int open = s.indexOf(TAG_THINK_OPEN);
        int close = s.lastIndexOf(TAG_THINK_CLOSE);
        if (open != -1 && close > open) {
            s = (s.substring(0, open) + s.substring(close + TAG_THINK_CLOSE.length())).strip();
        }
        // Strip markdown fences if the model wrapped its JSON in  anyway.
        if (s.startsWith("```")) {
            int firstBreak = s.indexOf('\n');
            int lastFence = s.lastIndexOf("```");
            if (firstBreak != -1 && lastFence > firstBreak) {
                s = s.substring(firstBreak + 1, lastFence).strip();
            }
        }
        // Slice from the first '{' to the last '}' so preamble text ("Here is the
        // adjusted calibration:") and trailing prose never reach the parser.
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start != -1 && end > start) {
            return s.substring(start, end + 1);
        }
        return s;
    }

    // Parses the AI-proposed JSON, clamps every numeric calibration field to a safe
    // range, and rebuilds the response object. Fields the model omitted (or sent as
    // non-numeric) are left out so the frontend keeps its current value. On pass 2+
    // runs without explicit user feedback, color/exposure fields are preserved from
    // the incoming calibration so the model can only refine geometry.
    private static String clampCalibration(String contentJson, Map<String, Object> payload) throws IOException {
        Map<String, Object> proposal;
        try {
            proposal = Json.parseObject(contentJson);
        } catch (RuntimeException e) {
            throw new IOException("AI output is not valid JSON: " + e.getMessage());
        }

        Map<String, Object> cal = new LinkedHashMap<>();
        putClamped(cal, proposal, "lensFovDeg", 185, 205);
        putClamped(cal, proposal, "featherDeg", 4, 25);
        putClamped(cal, proposal, "backYawDeg", -10, 10);
        putClamped(cal, proposal, "backPitchDeg", -10, 10);
        putClamped(cal, proposal, "backRollDeg", -10, 10);
        if (colorLocked(payload)) {
            Map<String, Object> current = asMap(payload.get("calibration"));
            for (String key : new String[]{"backGain", "backRedGain", "backGreenGain", "backBlueGain", "backSat"}) {
                Double preserved = coerceNumber(current.get(key));
                if (preserved != null) {
                    cal.put(key, preserved);
                }
            }
        } else {
            putClamped(cal, proposal, "backGain", 0.6, 1.4);
            putClamped(cal, proposal, "backRedGain", 0.88, 1.12);
            putClamped(cal, proposal, "backGreenGain", 0.85, 1.15);
            putClamped(cal, proposal, "backBlueGain", 0.88, 1.12);
            putClamped(cal, proposal, "backSat", 0.80, 1.35);
        }

        Object notes = proposal.get("notes");
        cal.put("notes", notes instanceof String s ? s : "");

        return Json.write(cal);
    }

    // Pass 2+ Auto-Align run (the payload carries "previousCalibration") without
    // explicit user feedback: the VLM refines geometry only, so color/exposure
    // values come from the incoming calibration instead of the proposal.
    private static boolean colorLocked(Map<String, Object> payload) {
        if (payload.get("previousCalibration") == null) {
            return false;
        }
        Object feedback = payload.get("userFeedback");
        return !(feedback instanceof String s && !s.isBlank());
    }

    // Parses the /auto-align request body so clampCalibration can distinguish
    // pass 2+ runs from the first pass; a malformed body degrades to an empty
    // map and clamping falls back to the AI proposal alone.
    private static Map<String, Object> parseAutoAlignPayload(String body) {
        try {
            return Json.parseObject(body);
        } catch (RuntimeException e) {
            return new LinkedHashMap<>();
        }
    }

    // Reads a numeric field from the proposal, clamps it to [min, max], and writes
    // it to the output map.
    private static void putClamped(Map<String, Object> out, Map<String, Object> proposal, String key, double min, double max) {
        Double value = coerceNumber(proposal.get(key));
        if (value == null || value.isNaN() || value.isInfinite()) {
            return;
        }
        out.put(key, Math.max(min, Math.min(max, value)));
    }

    // Coerces a JSON value (number or numeric string) to a finite double, else null.
    private static Double coerceNumber(Object value) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        if (value instanceof String s) {
            try {
                double d = Double.parseDouble(s.trim());
                return (Double.isNaN(d) || Double.isInfinite(d)) ? null : d;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : Map.of();
    }

    private static List<?> asList(Object value) {
        return value instanceof List ? (List<?>) value : List.of();
    }

    private static boolean handleCorsPreflight(HttpExchange ex) throws IOException {
        ex.getResponseHeaders().add("Access-Control-Allow-Origin", "*");
        ex.getResponseHeaders().add("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
        ex.getResponseHeaders().add("Access-Control-Allow-Headers", "Content-Type");
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.sendResponseHeaders(204, -1);
            ex.close();
            return true;
        }
        return false;
    }

    private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> map = new HashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) return map;
        for (String pair : rawQuery.split("&")) {
            int idx = pair.indexOf('=');
            if (idx > 0) {
                String k = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8);

                String v = URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8);
                map.put(k, v);
            }
        }
        return map;
    }

    // ================= 360 metadata (GSpherical) =================

    // Google GSpherical user-type UUID. Players (VLC, YouTube ingest) key off this
    // 128-bit value to locate the spherical-video XML descriptor in an MP4 'uuid' box.
    private static final byte[] GSPHERICAL_UUID = {
            (byte) 0xff, (byte) 0xcc, (byte) 0x82, (byte) 0x63,
            (byte) 0xf8, (byte) 0x55, (byte) 0x4a, (byte) 0x93,
            (byte) 0x88, (byte) 0x14, (byte) 0x58, (byte) 0x7a,
            (byte) 0x02, (byte) 0x52, (byte) 0x1f, (byte) 0x0e
    };

    // GSpherical descriptor written verbatim into the uuid box payload.
    private static final String GSPHERICAL_XML =
            "<rdf:SphericalVideo xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\" "
                    + "xmlns:GSpherical=\"http://ns.google.com/videos/1.0/spherical/\">"
                    + "<GSpherical:Spherical>true</GSpherical:Spherical>"
                    + "<GSpherical:Stitched>true</GSpherical:Stitched>"
                    + "<GSpherical:StitchingSoftware>FusionStudio-OSS</GSpherical:StitchingSoftware>"
                    + "<GSpherical:ProjectionType>equirectangular</GSpherical:ProjectionType>"
                    + "</rdf:SphericalVideo>";

    // Standard 76-byte ISO BMFF 'sv3d' (Spherical Video V2) box for equirectangular projection:
    // sv3d (76) -> svhd (25: "FusionStudio-OSS\0") + proj (43) -> prhd (24) + equi (20)
    private static byte[] buildSv3dBox() {
        byte[] creator = "FusionStudio-OSS\0".getBytes(StandardCharsets.US_ASCII); // 17 bytes
        int svhdLen = 12 + creator.length; // 29
        int prhdLen = 24; // 12 fullbox + 3x int32 (yaw, pitch, roll = 0)
        int equiLen = 28; // 12 fullbox + 4x int32 (top, bottom, left, right = 0)
        int projLen = 8 + prhdLen + equiLen; // 60
        int sv3dLen = 8 + svhdLen + projLen; // 97

        java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(sv3dLen).order(java.nio.ByteOrder.BIG_ENDIAN);
        // sv3d
        buf.putInt(sv3dLen).put("sv3d".getBytes(StandardCharsets.US_ASCII));
        // svhd (FullBox v0)
        buf.putInt(svhdLen).put("svhd".getBytes(StandardCharsets.US_ASCII)).putInt(0).put(creator);
        // proj
        buf.putInt(projLen).put("proj".getBytes(StandardCharsets.US_ASCII));
        // prhd (FullBox v0: yaw=0, pitch=0, roll=0)
        buf.putInt(prhdLen).put("prhd".getBytes(StandardCharsets.US_ASCII)).putInt(0).putInt(0).putInt(0).putInt(0);
        // equi (FullBox v0: top=0, bottom=0, left=0, right=0)
        buf.putInt(equiLen).put("equi".getBytes(StandardCharsets.US_ASCII)).putInt(0).putInt(0).putInt(0).putInt(0);
        return buf.array();
    }


    private static void injectSv3dBox(Path mp4Path) throws IOException {
        byte[] sv3d = buildSv3dBox();
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(mp4Path.toFile(), "rw")) {
            long fileLen = raf.length();
            long moovStart = findBox(raf, 0, fileLen, "moov");
            if (moovStart < 0) throw new IOException("No 'moov' box found");
            long moovLen = readBoxSize(raf, moovStart);

            // Walk video trak -> mdia -> minf -> stbl -> stsd -> hvc1/avc1
            long trakStart = findVideoTrak(raf, moovStart + 8, moovStart + moovLen);
            if (trakStart < 0) throw new IOException("No video 'trak' found");
            long mdiaStart = findBox(raf, trakStart + 8, trakStart + readBoxSize(raf, trakStart), "mdia");
            long minfStart = findBox(raf, mdiaStart + 8, mdiaStart + readBoxSize(raf, mdiaStart), "minf");
            long stblStart = findBox(raf, minfStart + 8, minfStart + readBoxSize(raf, minfStart), "stbl");
            long stsdStart = findBox(raf, stblStart + 8, stblStart + readBoxSize(raf, stblStart), "stsd");
            // First visual sample entry inside stsd starts at stsdStart + 16 (8 header + 4 version/flags + 4 entry_count)
            long sampleEntryStart = stsdStart + 16;
            long sampleEntryLen = readBoxSize(raf, sampleEntryStart);
            long insertAt = sampleEntryStart + sampleEntryLen;

            int tailLen = (int) (fileLen - insertAt);
            byte[] tail = new byte[tailLen];
            if (tailLen > 0) {
                raf.seek(insertAt);
                raf.readFully(tail);
            }
            raf.seek(insertAt);
            raf.write(sv3d);
            if (tailLen > 0) raf.write(tail);

            // Increment sizes of all ancestor boxes
            for (long boxPos : new long[]{sampleEntryStart, stsdStart, stblStart, minfStart, mdiaStart, trakStart, moovStart}) {
                long oldSize = readBoxSize(raf, boxPos);
                raf.seek(boxPos);
                raf.writeInt((int) (oldSize + sv3d.length));
            }
        }
    }

    private static long readBoxSize(java.io.RandomAccessFile raf, long pos) throws IOException {
        raf.seek(pos);
        return Integer.toUnsignedLong(raf.readInt());
    }

    private static long findBox(java.io.RandomAccessFile raf, long start, long end, String target) throws IOException {
        long pos = start;
        byte[] type = new byte[4];
        while (pos + 8 <= end) {
            raf.seek(pos);
            long len = Integer.toUnsignedLong(raf.readInt());
            raf.readFully(type);
            if (len == 1 && pos + 16 <= end) {
                len = raf.readLong();
            } else if (len == 0) {
                len = end - pos;
            }
            if (len < 8 || pos + len > end) return -1;
            if (target.equals(new String(type, StandardCharsets.US_ASCII))) return pos;
            pos += len;
        }
        return -1;
    }


    private static long findVideoTrak(java.io.RandomAccessFile raf, long start, long end) throws IOException {
        long pos = start;
        byte[] type = new byte[4];
        while (pos + 8 <= end) {
            raf.seek(pos);
            long len = Integer.toUnsignedLong(raf.readInt());
            raf.readFully(type);
            if (len < 8 || pos + len > end) return -1;
            if ("trak".equals(new String(type, StandardCharsets.US_ASCII)) && trakIsVideo(raf, pos, pos + len)) {
                return pos;
            }
            pos += len;
        }
        return -1;
    }

    private static boolean trakIsVideo(java.io.RandomAccessFile raf, long start, long end) throws IOException {
        long pos = start + 8;
        byte[] typeBytes = new byte[4];
        while (pos + 8 <= end) {
            raf.seek(pos);
            long len = Integer.toUnsignedLong(raf.readInt());
            raf.readFully(typeBytes);
            String type = new String(typeBytes, StandardCharsets.US_ASCII);
            if (len < 8 || pos + len > end) return false;
            if ("mdia".equals(type)) {
                long m = pos + 8;
                long mdiaEnd = pos + len;
                while (m + 8 <= mdiaEnd) {
                    raf.seek(m);
                    long mLen = Integer.toUnsignedLong(raf.readInt());
                    raf.readFully(typeBytes);
                    if (mLen < 8 || m + mLen > mdiaEnd) return false;
                    if ("hdlr".equals(new String(typeBytes, StandardCharsets.US_ASCII)) && m + 20 <= mdiaEnd) {
                        raf.seek(m + 16);
                        raf.readFully(typeBytes);
                        return "vide".equals(new String(typeBytes, StandardCharsets.US_ASCII));
                    }
                    m += mLen;
                }
            }
            pos += len;
        }
        return false;
    }

    
    private static String findMatchingWav(String backMp4Path) {
        if (backMp4Path == null || backMp4Path.isBlank()) return null;
        Path mp4 = Path.of(backMp4Path);
        Path dir = mp4.getParent();
        if (dir == null) return null;
        String name = mp4.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        for (String ext : new String[]{".WAV", ".wav"}) {
            Path candidate = dir.resolve(base + ext);
            if (Files.exists(candidate) && Files.isRegularFile(candidate)) {
                return candidate.toAbsolutePath().toString();
            }
        }
        return null;
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }

    // Builds the ffmpeg filter chain for the front lens ([0:v]): the exposure gain
    // folded into the per-channel rr/gg/bb white-balance mix plus an eq=saturation
    // adjustment, each emitted only when it differs from neutral so the default
    // pipeline stays untouched.
    private static String frontColorChain(StitchMapGenerator.Calibration cal) {
        StringBuilder chain = new StringBuilder();
        // Locale.ROOT keeps the decimal point ASCII even under comma-decimal
        // locales (e.g. de_DE), which would otherwise break the filter syntax.
        if (cal.frontGain() != 1.0 || cal.frontRedGain() != 1.0 || cal.frontGreenGain() != 1.0 || cal.frontBlueGain() != 1.0) {
            chain.append(String.format(Locale.ROOT, "colorchannelmixer=rr=%.3f:gg=%.3f:bb=%.3f",
                    cal.frontGain() * cal.frontRedGain(),
                    cal.frontGain() * cal.frontGreenGain(),
                    cal.frontGain() * cal.frontBlueGain()));
        }
        if (cal.frontSat() != 1.0) {
            if (chain.length() > 0) chain.append(',');
            chain.append(String.format(Locale.ROOT, "eq=saturation=%.3f", cal.frontSat()));
        }
        return chain.toString();
    }

    // Builds the stitch filter graph shared by /export and /export-overcapture:
    // color-correct each lens, remap both into the equirect output space with the
    // precomputed X/Y PGMs, optionally apply the radial edge-lift gain maps, then
    // feather-blend the back hemisphere over the front. When the lift is active,
    // the gain PGMs (inputs 7/8) feed lut2 right after remap. lut2 requires both
    // inputs to carry the same plane count, so each remap is converted to a
    // planar RGB format (gbrp front / rgba back) and the PGM is converted to
    // match: every channel is multiplied by gain = y/128 (128 = 1.0x), exactly
    // like the shader's col.rgb *= 1.0 + uEdgeLift * pow(alpha / (PI/2), 2.0).
    private static String stitchFilterChain(StitchMapGenerator.Calibration cal, boolean edgeLift) {
        // The single quotes are part of the FFmpeg filtergraph syntax: they keep
        // the commas inside clip() from being parsed as filter separators.
        String frontTail = edgeLift
                ? ",format=gbrp[fl];[7:v]format=gbrp[lf];[fl][lf]lut2='clip(x*(y/128),0,255)'[f_eq]"
                : "[f_eq]";
        String backTail = edgeLift
                ? ",format=rgba[bl];[8:v]format=rgba[lb];[bl][lb]lut2='clip(x*(y/128),0,255)'[b_eq]"
                : ",format=rgba[b_eq]";
        return frontFilterHead(cal) + "[2:v][3:v]remap" + frontTail + ";"
                + "[1:v]" + backColorChain(cal) + "[b_col];[b_col][4:v][5:v]remap" + backTail + ";"
                + "[b_eq][6:v]alphamerge[b_alpha];[f_eq][b_alpha]overlay=0:0:format=auto";
    }

    // Builds the head of the filter graph for the front lens: a plain "[0:v]"
    // passthrough when the gains/saturation are neutral, or "[0:v]<chain>[f_col];[f_col]"
    // so downstream filters consume the color-corrected pad.
    private static String frontFilterHead(StitchMapGenerator.Calibration cal) {
        String chain = frontColorChain(cal);
        return chain.isEmpty() ? "[0:v]" : "[0:v]" + chain + "[f_col];[f_col]";
    }

    // Builds the ffmpeg filter chain for the back lens ([1:v]): the exposure gain
    // folded into the per-channel rr/gg/bb white-balance mix (always applied so the
    // back stays matched to the front) plus an eq=saturation adjustment when it
    // differs from neutral.
    private static String backColorChain(StitchMapGenerator.Calibration cal) {
        // Locale.ROOT: see frontColorChain — comma decimals break FFmpeg.
        StringBuilder chain = new StringBuilder(String.format(Locale.ROOT, "colorchannelmixer=rr=%.3f:gg=%.3f:bb=%.3f",
                cal.backGain() * cal.backRedGain(),
                cal.backGain() * cal.backGreenGain(),
                cal.backGain() * cal.backBlueGain()));
        if (cal.backSat() != 1.0) {
            chain.append(String.format(Locale.ROOT, ",eq=saturation=%.3f", cal.backSat()));
        }
        return chain.toString();
    }

    private static StitchMapGenerator.Calibration parseCalibration(Map<String, String> params) {
        var d = StitchMapGenerator.Calibration.defaults();
        return new StitchMapGenerator.Calibration(
                parseDoubleOrDefault(params.get("lensFovDeg"), d.lensFovDeg()),
                parseDoubleOrDefault(params.get("featherDeg"), d.featherDeg()),
                parseDoubleOrDefault(params.get("backYawDeg"), d.backYawDeg()),
                parseDoubleOrDefault(params.get("backPitchDeg"), d.backPitchDeg()),
                parseDoubleOrDefault(params.get("backRollDeg"), d.backRollDeg()),
                parseDoubleOrDefault(params.get("backGain"), d.backGain()),
                parseDoubleOrDefault(params.get("backRedGain"), d.backRedGain()),
                parseDoubleOrDefault(params.get("backGreenGain"), d.backGreenGain()),
                parseDoubleOrDefault(params.get("backBlueGain"), d.backBlueGain()),
                parseDoubleOrDefault(params.get("edgeLift"), d.edgeLift()),
                parseDoubleOrDefault(params.get("frontGain"), d.frontGain()),
                parseDoubleOrDefault(params.get("frontRedGain"), d.frontRedGain()),
                parseDoubleOrDefault(params.get("frontGreenGain"), d.frontGreenGain()),
                parseDoubleOrDefault(params.get("frontBlueGain"), d.frontBlueGain()),
                parseDoubleOrDefault(params.get("frontSat"), d.frontSat()),
                parseDoubleOrDefault(params.get("backSat"), d.backSat()),
                parseDoubleOrDefault(params.get("frontCenterX"), d.frontCenterX()),
                parseDoubleOrDefault(params.get("frontCenterY"), d.frontCenterY()),
                parseDoubleOrDefault(params.get("backCenterX"), d.backCenterX()),
                parseDoubleOrDefault(params.get("backCenterY"), d.backCenterY()),
                parseDoubleOrDefault(params.get("frontRadius"), d.frontRadius()),
                parseDoubleOrDefault(params.get("backRadius"), d.backRadius())
        );
    }

    private static double parseDoubleOrDefault(String raw, double fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            double v = Double.parseDouble(raw.trim());
            return Double.isFinite(v) ? v : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

}