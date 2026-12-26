package com.fusionstudio.sidecar;

import com.fusionstudio.sidecar.ai.Json;
import com.fusionstudio.sidecar.ai.VisionAlignmentClient;
import com.fusionstudio.sidecar.gpmf.GpmfExtractor;
import com.fusionstudio.sidecar.gpmf.GpmfExtractor.TelemetryData;
import com.fusionstudio.sidecar.gpmf.MadgwickAHRS;
import com.fusionstudio.sidecar.gpmf.MadgwickAHRS.OrientationSample;
import com.fusionstudio.sidecar.render.StitchMapGenerator;
import com.fusionstudio.sidecar.gpmf.FusionCalibration;
import com.fusionstudio.sidecar.gpmf.StabilizationFrame;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.security.MessageDigest;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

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
    private static final ReentrantLock MTP_LOCK = new ReentrantLock();

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && "--inspect-calibration".equals(args[0])) {
            var profile = FusionCalibration.read(Path.of(args[1]));
            System.out.println(Json.write(profile.map(FusionCalibration.Profile::json).orElse(Map.of("available", false))));
            return;
        }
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
        server.createContext("/lens-calibration", Main::handleLensCalibration);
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
        server.createContext("/preprocess-cache", Main::handlePreprocessCache);
        server.createContext("/save-diagnostics", Main::handleSaveDiagnostics);
        server.createContext("/test-pattern", Main::handleTestPattern);
        server.createContext("/devices", Main::handleDevices);
        server.createContext("/import-device", Main::handleImportDevice);

        McpServer mcp = new McpServer();
        server.createContext("/mcp-control", mcp::control);
        server.start();
        int port = server.getAddress().getPort();
        // Tauri listens on stdout for this exact handshake line
        System.out.println("UI_AUTH:" + ApiSecurity.UI_TOKEN);
        System.out.println("READY:" + port);
        System.out.flush();
    }

    private static void handleHealth(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        sendJson(ex, 200, "{\"status\":\"ok\",\"java\":\"" + Runtime.version() + "\"}");
    }

    private static void handleDevices(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Json.write(Map.of("error", "Method not allowed")));
            return;
        }
        try {
            List<String> frontVolumes = new ArrayList<>();
            List<String> backVolumes = new ArrayList<>();
            var clips = new HashSet<String>();
            long totalBytes = 0;
            Path volumes = Path.of("/Volumes");
            if (Files.isDirectory(volumes)) {
                try (Stream<Path> mounted = Files.list(volumes)) {
                    for (Path volume : mounted.sorted().toList()) {
                        for (String folder : List.of("100GFRNT", "100GBACK")) {
                            Path source = volume.resolve("DCIM").resolve(folder);
                            if (!Files.isDirectory(source) || !Files.isReadable(source)) continue;
                            (folder.equals("100GFRNT") ? frontVolumes : backVolumes).add(source.toString());
                            for (Path file : deviceMediaFiles(source)) {
                                totalBytes += Files.size(file);
                                Matcher match = FUSION_PATTERN.matcher(file.getFileName().toString());
                                if (match.matches()) {
                                    String prefix = match.group(1).toUpperCase(Locale.ROOT);
                                    // Count a front/back pair once, retaining chapter numbers.
                                    clips.add((prefix.startsWith("GP") ? "" : prefix.substring(2) + "_")
                                            + match.group(2));
                                }
                            }
                        }
                    }
                }
            }
            boolean usbDetected = usbFusionCameraDetected();
            String gphoto2 = findGphoto2();
            if (frontVolumes.isEmpty() && backVolumes.isEmpty() && usbDetected && gphoto2 != null
                    && MTP_LOCK.tryLock()) {
                try {
                    var fronts = new HashSet<String>();
                    var backs = new HashSet<String>();
                    for (MtpFile file : listMtpFiles(releaseMacPtpAndFindGphoto2())) {
                        totalBytes += file.size();
                        Matcher match = FUSION_PATTERN.matcher(file.name());
                        if (!match.matches()) continue;
                        String prefix = match.group(1).toUpperCase(Locale.ROOT);
                        String id = (prefix.startsWith("GP") ? "" : prefix.substring(2) + "_") + match.group(2);
                        (prefix.startsWith("GPFR") || prefix.startsWith("GF") ? fronts : backs).add(id);
                    }
                    fronts.retainAll(backs);
                    clips.addAll(fronts);
                } catch (IOException ignored) {
                    // Keep USB presence visible even when the camera is busy or locked.
                } finally {
                    MTP_LOCK.unlock();
                }
            }
            sendJson(ex, 200, Json.write(Map.of("frontVolumes", frontVolumes, "backVolumes", backVolumes,
                    "usbCameraDetected", usbDetected, "gphoto2Available", gphoto2 != null,
                    "clipCount", clips.size(), "totalBytes", totalBytes)));
        } catch (IOException e) {
            sendJson(ex, 500, Json.write(Map.of("error", e.toString())));
        }
    }

    private static boolean usbFusionCameraDetected() {
        Process process = null;
        try {
            process = new ProcessBuilder("/usr/sbin/ioreg", "-p", "IOUSB", "-l")
                    .redirectErrorStream(true).start();
            Process running = process;
            CompletableFuture<FfmpegResult> output = CompletableFuture.supplyAsync(
                    () -> drainAndWait(running), FFMPEG_OUTPUT_EXECUTOR);
            if (!process.waitFor(10, TimeUnit.SECONDS)) return false;
            FfmpegResult result = output.join();
            String usb = result.log().toLowerCase(Locale.ROOT);
            return result.exitCode() == 0 && (usb.contains("gopro") || usb.contains("fusion"));
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
        }
    }

    private static List<Path> deviceMediaFiles(Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.filter(Files::isRegularFile).filter(file -> {
                String name = file.getFileName().toString().toUpperCase(Locale.ROOT);
                return name.endsWith(".MP4") || name.endsWith(".LRV") || name.endsWith(".WAV");
            }).sorted().toList();
        }
    }

    private static Path deviceImportPath(String value) {
        if (value.isBlank()) throw new IllegalArgumentException("Required fields: frontDir, backDir, destDir");
        if (value.equals("~")) value = System.getProperty("user.home");
        else if (value.startsWith("~/")) value = System.getProperty("user.home") + value.substring(1);
        return Path.of(value).toAbsolutePath().normalize();
    }

    private record MtpFile(String folder, String name, int number, long size, boolean back) {}

    private static String findGphoto2() {
        for (String path : List.of("/opt/homebrew/bin/gphoto2", "/usr/local/bin/gphoto2")) {
            if (Files.isExecutable(Path.of(path))) return path;
        }
        for (String directory : System.getenv().getOrDefault("PATH", "").split(":")) {
            if (directory.isBlank()) continue;
            Path candidate = Path.of(directory, "gphoto2");
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) return candidate.toString();
        }
        return null;
    }

    private static String releaseMacPtpAndFindGphoto2() throws IOException {
        String binary = findGphoto2();
        if (binary == null) throw new IOException("gphoto2 is not installed. Install it with brew install gphoto2.");
        try {
            runDeviceCommand(List.of("/usr/bin/killall", "-9", "PTPCamera", "ptpcamerad"), 5);
        } catch (IOException ignored) {
            // No running daemon (or no permission to stop it) is not fatal.
        }
        return binary;
    }

    private static FfmpegResult runDeviceCommand(List<String> command, long timeoutSeconds) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("LC_ALL", "C"); // Stable English folder headers and size units.
        Process process = builder.start();
        CompletableFuture<FfmpegResult> output = CompletableFuture.supplyAsync(
                () -> drainAndWait(process), FFMPEG_OUTPUT_EXECUTOR);
        try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                throw new IOException("Device command timed out after " + timeoutSeconds + " seconds");
            }
            return output.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Device command interrupted", e);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private static List<MtpFile> listMtpFiles(String binary) throws IOException {
        FfmpegResult result = runDeviceCommand(List.of(binary, "--list-files"), 10);
        if (result.exitCode() != 0) throw new IOException("Camera listing failed: " + result.log());
        Pattern folderPattern = Pattern.compile("folder '([^']+)'", Pattern.CASE_INSENSITIVE);
        Pattern filePattern = Pattern.compile("^#(\\d+)\\s+(.+?\\.(?:MP4|LRV|WAV))(?:\\s+(.*))?$", Pattern.CASE_INSENSITIVE);
        Pattern sizePattern = Pattern.compile("([0-9]+(?:\\.[0-9]+)?)\\s*(GB|MB|KB|B|bytes)\\b", Pattern.CASE_INSENSITIVE);
        List<MtpFile> files = new ArrayList<>();
        String folder = "";
        for (String line : result.log().split("\\R")) {
            Matcher header = folderPattern.matcher(line);
            if (header.find()) {
                folder = header.group(1);
                continue;
            }
            String upper = folder.toUpperCase(Locale.ROOT);
            if (!upper.endsWith("/100GFRNT") && !upper.endsWith("/100GBACK")) continue;
            Matcher file = filePattern.matcher(line.trim());
            if (!file.matches()) continue;
            String name = file.group(2);
            if (name.contains("/") || name.contains("\\")) throw new IOException("Invalid camera filename");
            long size = 0;
            Matcher sizeMatch = sizePattern.matcher(file.group(3) == null ? "" : file.group(3));
            if (sizeMatch.find()) {
                long multiplier = switch (sizeMatch.group(2).toUpperCase(Locale.ROOT)) {
                    case "KB" -> 1024L;
                    case "MB" -> 1024L * 1024;
                    case "GB" -> 1024L * 1024 * 1024;
                    default -> 1L;
                };
                size = (long) (Double.parseDouble(sizeMatch.group(1)) * multiplier);
            }
            files.add(new MtpFile(folder, name, Integer.parseInt(file.group(1)), size, upper.endsWith("/100GBACK")));
        }
        return files;
    }

    private static Map<String, Object> importMtpDevice(Path destination) throws IOException {
        if (!MTP_LOCK.tryLock()) throw new IOException("Camera is busy. Retry when the current device operation finishes.");
        try {
            String binary = releaseMacPtpAndFindGphoto2();
            List<MtpFile> files = listMtpFiles(binary);
            if (files.isEmpty()) throw new IOException("No Fusion media found on the MTP camera");
            Files.createDirectories(destination.resolve("100GFRNT"));
            Files.createDirectories(destination.resolve("100GBACK"));
            int copied = 0;
            long bytes = 0;
            for (MtpFile file : files) {
                Path output = destination.resolve(file.back() ? "100GBACK" : "100GFRNT").resolve(file.name());
                if (Files.exists(output)) continue; // Same behavior as gphoto2 --skip-existing.
                // Stage downloads so an interrupted transfer cannot be mistaken for a completed file.
                Path staging = Files.createTempDirectory(output.getParent(), ".fusion-mtp-");
                Path pending = staging.resolve(file.name());
                try {
                    FfmpegResult result = runDeviceCommand(List.of(binary, "--folder", file.folder(),
                            "--get-file", Integer.toString(file.number()), "--filename", pending.toString(),
                            "--skip-existing"), 3600);
                    if (result.exitCode() != 0 || !Files.isRegularFile(pending)) {
                        throw new IOException("Camera download failed for " + file.name() + ": " + result.log());
                    }
                    long downloaded = Files.size(pending);
                    Files.move(pending, output);
                    copied++;
                    bytes += downloaded;
                } finally {
                    Files.deleteIfExists(pending);
                    Files.deleteIfExists(staging);
                }
            }
            return Map.of("dir", destination.toString(), "copiedFiles", copied, "bytes", bytes);
        } finally {
            MTP_LOCK.unlock();
        }
    }

    private static void handleImportDevice(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Json.write(Map.of("error", "Method not allowed")));
            return;
        }
        Map<String, Object> payload;
        try {
            payload = Json.parseObject(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            sendJson(ex, 400, Json.write(Map.of("error", "Invalid JSON body")));
            return;
        }
        try {
            Path destination = deviceImportPath(stringField(payload, "destDir"));
            if (booleanField(payload, "useMtp") || (stringField(payload, "frontDir").isBlank()
                    && stringField(payload, "backDir").isBlank())) {
                sendJson(ex, 200, Json.write(importMtpDevice(destination)));
                return;
            }
            Path front = deviceImportPath(stringField(payload, "frontDir"));
            Path back = deviceImportPath(stringField(payload, "backDir"));
            if (!Files.isDirectory(front) || !Files.isDirectory(back)) {
                throw new IllegalArgumentException("frontDir and backDir must be existing directories");
            }
            int copiedFiles = 0;
            long bytes = 0;
            for (boolean isBack : new boolean[]{false, true}) {
                Path source = isBack ? back : front;
                Path target = destination.resolve(isBack ? "100GBACK" : "100GFRNT");
                Files.createDirectories(target);
                for (Path file : deviceMediaFiles(source)) {
                    Path output = target.resolve(file.getFileName());
                    long size = Files.size(file);
                    if (Files.exists(output) && Files.size(output) == size) continue;
                    Path pending = Files.createTempFile(target, ".fusion-import-", ".part");
                    try {
                        Files.copy(file, pending, StandardCopyOption.REPLACE_EXISTING);
                        if (Files.size(pending) != size) throw new IOException("Source changed while copying " + file);
                        Files.move(pending, output, StandardCopyOption.REPLACE_EXISTING);
                    } finally {
                        Files.deleteIfExists(pending);
                    }
                    copiedFiles++;
                    bytes += size;
                }
            }
            sendJson(ex, 200, Json.write(Map.of("dir", destination.toString(), "copiedFiles", copiedFiles, "bytes", bytes)));
        } catch (IllegalArgumentException e) {
            sendJson(ex, 400, Json.write(Map.of("error", e.toString())));
        } catch (IOException e) {
            sendJson(ex, 500, Json.write(Map.of("error", e.toString())));
        }
    }

    private static void handleTestPattern(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod()) && !"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, "{\"error\":\"Method not allowed\"}");
            return;
        }
        try {
            Path root = createTestPattern();
            sendJson(ex, 200, "{\"dir\":\"" + escapeJson(root.toString()) + "\"}");
        } catch (Exception e) {
            sendJson(ex, 500, "{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        }
    }

    // Serialize cache creation; publish each MP4 only after a successful encode.
    private static synchronized Path createTestPattern() throws IOException {
        Path root = Path.of(System.getProperty("java.io.tmpdir"), "fusion_test_pattern");
        Path front = root.resolve("100GFRNT/GPFR9999.MP4");
        Path back = root.resolve("100GBACK/GPBK9999.MP4");
        Files.createDirectories(front.getParent());
        Files.createDirectories(back.getParent());
        if (!Files.exists(front) || !Files.exists(back)) {
            for (boolean isBack : new boolean[]{false, true}) {
                Path output = isBack ? back : front;
                Path png = output.resolveSibling(isBack ? "back.png" : "front.png");
                Path pending = output.resolveSibling("rendering.mp4");
                try {
                    writeRgbPng(png, 676, 656, renderTestPattern(isBack));
                    Process process = new ProcessBuilder("/opt/homebrew/bin/ffmpeg", "-y",
                            "-loop", "1", "-framerate", "30000/1001", "-i", png.toString(),
                            "-t", "5", "-vf", "scale=2704:2624:flags=lanczos,setsar=1",
                            "-c:v", "libx264", "-preset", "ultrafast", "-crf", "18",
                            "-pix_fmt", "yuvj420p", "-color_range", "pc", "-an",
                            "-movflags", "+faststart", pending.toString())
                            .redirectErrorStream(true).start();
                    FfmpegResult result = drainAndWait(process);
                    if (result.exitCode() != 0) {
                        throw new IOException("Test pattern encode failed: " + result.log());
                    }
                    Files.move(pending, output, StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(pending);
                    Files.deleteIfExists(png);
                }
            }
        }
        return root;
    }

    // Invert the viewport's equidistant lens mapping to sample one shared world
    // pattern. PNG rows run downward; the back lens rotates 180 degrees about Y.
    private static byte[] renderTestPattern(boolean back) {
        int width = 676;
        int height = 656;
        double aspect = 2704.0 / 2624.0;
        double halfFov = Math.toRadians(195.0) * 0.5;
        int stride = 1 + width * 3;
        byte[] rgbRows = new byte[height * stride]; // Each row starts with PNG filter 0.
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                double dx = (x + 0.5) / width - 0.5;
                double dy = (0.5 - (y + 0.5) / height) / aspect;
                double radius = Math.hypot(dx, dy);
                if (radius > 0.453) continue;
                double alpha = radius / 0.453 * halfFov;
                double scale = radius == 0.0 ? 0.0 : Math.sin(alpha) / radius;
                double worldX = dx * scale * (back ? -1.0 : 1.0);
                double worldY = dy * scale;
                double worldZ = Math.cos(alpha) * (back ? -1.0 : 1.0);
                double longitude = Math.toDegrees(Math.atan2(worldX, worldZ));
                double latitude = Math.toDegrees(Math.asin(Math.max(-1.0, Math.min(1.0, worldY))));
                int rgb = testPatternColor(longitude, latitude);
                if (back) {
                    // Deliberate exposure loss plus a cool channel bias.
                    int r = (int) Math.round(((rgb >> 16) & 255) * 0.82 * 0.80);
                    int g = (int) Math.round(((rgb >> 8) & 255) * 0.82 * 0.83);
                    int b = (int) Math.round((rgb & 255) * 0.82 * 0.90);
                    rgb = (r << 16) | (g << 8) | b;
                }
                int offset = y * stride + 1 + x * 3;
                rgbRows[offset] = (byte) (rgb >> 16);
                rgbRows[offset + 1] = (byte) (rgb >> 8);
                rgbRows[offset + 2] = (byte) rgb;
            }
        }
        return rgbRows;
    }

    private static void writeRgbPng(Path out, int width, int height, byte[] rgbRows) throws IOException {
        if (width <= 0 || height <= 0 || (1L + width * 3L) * height != rgbRows.length) {
            throw new IllegalArgumentException("Invalid PNG dimensions or RGB row length");
        }
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        Deflater deflater = new Deflater(); // PNG requires a zlib-wrapped DEFLATE stream.
        try {
            deflater.setInput(rgbRows);
            deflater.finish();
            byte[] buffer = new byte[8192];
            while (!deflater.finished()) {
                int count = deflater.deflate(buffer);
                compressed.write(buffer, 0, count);
            }
        } finally {
            deflater.end();
        }
        ByteArrayOutputStream header = new ByteArrayOutputStream(13);
        try (DataOutputStream ihdr = new DataOutputStream(header)) {
            ihdr.writeInt(width);
            ihdr.writeInt(height);
            ihdr.write(new byte[]{8, 2, 0, 0, 0}); // RGB8, DEFLATE, adaptive filters, no interlace.
        }
        try (DataOutputStream png = new DataOutputStream(Files.newOutputStream(out))) {
            png.write(new byte[]{(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a});
            writePngChunk(png, "IHDR", header.toByteArray());
            writePngChunk(png, "IDAT", compressed.toByteArray());
            writePngChunk(png, "IEND", new byte[0]);
        }
    }

    private static void writePngChunk(DataOutputStream out, String type, byte[] data) throws IOException {
        byte[] typeBytes = type.getBytes(StandardCharsets.US_ASCII);
        CRC32 crc = new CRC32();
        crc.update(typeBytes);
        crc.update(data);
        out.writeInt(data.length);
        out.write(typeBytes);
        out.write(data);
        out.writeInt((int) crc.getValue());
    }

    private static int testPatternColor(double longitude, double latitude) {
        int rgb = latitude >= 0.0 ? 0x709CC4 : 0x786447;
        if (Math.abs(latitude) < 7.0) {
            int[] swatches = {0xC85050, 0xC8B450, 0x50B464, 0x50B4B4, 0x5064C8, 0xB450B4};
            int sector = Math.min(5, (int) Math.floor((longitude + 180.0) / 60.0));
            rgb = swatches[sector];
        }
        if (Math.abs(latitude - 15.0 * Math.rint(latitude / 15.0)) < 0.35
                || Math.abs(longitude - 15.0 * Math.rint(longitude / 15.0)) < 0.35) {
            rgb = 0xFFFFFF;
        }
        // X-shaped seam markers centered on the horizon at +/-90 degrees.
        for (int seam : new int[]{-90, 90}) {
            double offset = longitude - seam;
            if (Math.abs(offset) < 10.0 && Math.abs(latitude) < 10.0
                    && Math.abs(Math.abs(offset) - Math.abs(latitude)) < 0.7) {
                rgb = seam < 0 ? 0x00FFFF : 0xFFFF00;
            }
        }
        return rgb;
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
            String key = "sync-v4|" + front + "|" + back;
            double syncOffset = 0; // Untrimmed proxies allow immediate manual sync without re-encoding.
            double sourceOffset = 0;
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
                // Decode with ffmpeg from the masters: sibling LRVs have independent
                // timecode origins and cannot inherit the masters' frame seeks.
                // Only the scaled, encoded proxy enters the frontend.
                String frontSrc = front;
                String backSrc = back;
                Process pFront = null;
                Process pBack = null;
                if (needFront) {
                    pFront = new ProcessBuilder(
                            ffmpegBin, "-y", "-ss", String.format(Locale.ROOT, "%.9f", TimecodeSync.sourceTime(0, syncOffset, false)), "-i", frontSrc,
                            "-vf", "scale=1024:1024", "-pix_fmt", "yuv420p",
                            "-c:v", "hevc_videotoolbox", "-b:v", "6M", "-tag:v", "hvc1",
                            "-c:a", "aac", "-b:a", "128k",
                            frontProxy.toString()
                    ).redirectErrorStream(true).start();
                }
                if (needBack) {
                    pBack = new ProcessBuilder(
                            ffmpegBin, "-y", "-ss", String.format(Locale.ROOT, "%.9f", TimecodeSync.sourceTime(0, syncOffset, true)), "-i", backSrc,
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
            result.put("frontStartSec", TimecodeSync.sourceTime(0, sourceOffset, false));
            result.put("backStartSec", TimecodeSync.sourceTime(0, sourceOffset, true));
            sendJson(ex, 200, Json.write(result));
        } catch (Exception e) {
            sendJson(ex, 500, "{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        }
    }

    // Prefers a sibling GoPro .LRV/.lrv preview (same base name, .MP4/.mp4
    // extension swapped for .LRV/.lrv) over the multi-gigabyte .MP4 master,
    // since it carries the same frames at far lower bitrate. Falls back to the
    // original path when no preview exists.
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
        String hash = sha256Hex12("sync-v4|" + front + "|" + back);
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

    // Frame size (px) of the raw rgb24 frames autoBalance measures from each lens.
    private static final int BALANCE_FRAME_PX = 256;

    // Median R, G, B, and Rec. 601 luma of one measured mid-clip frame over the
    // well-exposed pixels inside the fisheye circle.
    private record LensStats(double medR, double medG, double medB, double medLuma) {
    }

    // The per-lens colorchannelmixer stages produced by autoBalance: front and
    // back are moved symmetrically toward the common midpoint (1/sqrt(ratio) and
    // sqrt(ratio) per channel) so neither lens is pushed past the safe clamp.
    private record BalanceGains(String frontFilter, String backFilter) {
    }

    // Pulls one 256x256 rgb24 frame at t=2s out of the clip as raw bytes on
    // stdout — the same mid-clip frame the autoBalance medians are measured from.
    private static byte[] extractBalanceFrame(String ffmpegBin, String input, double sourceSec) throws IOException {
        Process p = new ProcessBuilder(
                ffmpegBin, "-y", "-ss", String.format(Locale.ROOT, "%.9f", sourceSec), "-i", input,
                "-f", "rawvideo", "-pix_fmt", "rgb24", "-s", "256x256", "-frames:v", "1", "-"
        ).redirectErrorStream(false).start();
        byte[] frame = p.getInputStream().readAllBytes();
        int exit;
        try {
            exit = p.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while extracting balance frame from " + input, e);
        }
        p.getErrorStream().readAllBytes(); // drain stderr before the process closes
        if (exit != 0 || frame.length < BALANCE_FRAME_PX * BALANCE_FRAME_PX * 3) {
            throw new IOException("Could not extract a balance frame from " + input + " (exit " + exit + ")");
        }
        return frame;
    }

    // Median R, G, B, and Rec. 601 luma over the non-glare pixels (18 < luma <
    // 185, the same mask the viewport's seam metrics use) inside the fisheye
    // circle (normalized radius < 0.44), so the vignette ring and blown-out
    // glare never skew the balance measurement. Sample ground/horizon rows only.
    private static LensStats lensStatsFromFrame(byte[] rgb) {
        int n = BALANCE_FRAME_PX;
        int half = n / 2;
        List<Double> r = new ArrayList<>();
        List<Double> g = new ArrayList<>();
        List<Double> b = new ArrayList<>();
        List<Double> l = new ArrayList<>();
        for (int y = 90; y < 235; y++) {
            for (int x = 0; x < n; x++) {
                double dx = x - (half - 0.5);
                double dy = y - (half - 0.5);
                if (Math.sqrt(dx * dx + dy * dy) >= 0.44 * n) continue; // outside the fisheye circle
                int idx = (y * n + x) * 3;
                int rv = rgb[idx] & 0xff;
                int gv = rgb[idx + 1] & 0xff;
                int bv = rgb[idx + 2] & 0xff;
                double luma = 0.299 * rv + 0.587 * gv + 0.114 * bv; // Rec. 601, matching the viewport
                if (!(luma > 18 && luma < 185)) continue; // black vignette / blown-out glare
                r.add((double) rv);
                g.add((double) gv);
                b.add((double) bv);
                l.add(luma);
            }
        }
        return new LensStats(median(r), median(g), median(b), median(l));
    }

    // 50th percentile, mirroring the viewport's median(): robust to flare pixels.
    private static double median(List<Double> values) {
        if (values.isEmpty()) return 0.0;
        List<Double> sorted = new ArrayList<>(values);
        sorted.sort(Comparator.naturalOrder());
        int mid = sorted.size() >> 1;
        return sorted.size() % 2 == 1 ? sorted.get(mid) : (sorted.get(mid - 1) + sorted.get(mid)) * 0.5;
    }

    // Measures both lenses with one mid-clip frame each and returns the symmetric
    // colorchannelmixer gains ({front, back} per channel), or null when either
    // frame carries no well-exposed pixels (the caller keeps the unbalanced
    // chain in that case).
    private static BalanceGains computeAutoBalance(String ffmpegBin, String front, String back, double frontStart, double backStart) throws IOException {
        LensStats f = lensStatsFromFrame(extractBalanceFrame(ffmpegBin, front, 2 + frontStart));
        LensStats b = lensStatsFromFrame(extractBalanceFrame(ffmpegBin, back, 2 + backStart));
        if (f.medLuma() <= 0.0 || b.medLuma() <= 0.0) {
            return null;
        }
        double frontMedLuma = f.medLuma();
        double backMedLuma = b.medLuma();
        double ratio = frontMedLuma / Math.max(backMedLuma, 1.0);
        double sqrtRatio = Math.sqrt(ratio);
        double frontGain = Math.max(0.80, Math.min(1.25, 1.0 / sqrtRatio));
        double backGain = Math.max(0.80, Math.min(1.35, sqrtRatio));
        return new BalanceGains(
                String.format(Locale.ROOT, "colorchannelmixer=rr=%.3f:gg=%.3f:bb=%.3f", frontGain, frontGain, frontGain),
                String.format(Locale.ROOT, "colorchannelmixer=rr=%.3f:gg=%.3f:bb=%.3f", backGain, backGain, backGain));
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

    // GET /preprocess-cache?dir=/path/to/footage
    // Reports the disk footprint of generated prepared pairs: total bytes and
    // regular-file count across <dir>/.fusionstudio/prepared and the
    // ~/.config/fusionstudio/prepared fallback (0/0 when neither exists).
    // DELETE /preprocess-cache?dir=/path/to/footage
    // Deletes every prepared file in both locations and reports the now-empty
    // state.
    private static void handlePreprocessCache(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        Map<String, String> params = parseQuery(ex.getRequestURI().getRawQuery());
        String dirStr = params.get("dir");
        if (dirStr == null || dirStr.isBlank()) {
            sendJson(ex, 400, "{\"error\":\"Missing 'dir' query parameter\"}");
            return;
        }
        String method = ex.getRequestMethod().toUpperCase(Locale.ROOT);
        if (!"GET".equals(method) && !"DELETE".equals(method)) {
            sendJson(ex, 405, "{\"error\":\"Method not allowed\"}");
            return;
        }
        try {
            Path local = Path.of(dirStr).toAbsolutePath().resolve(".fusionstudio").resolve("prepared");
            Path global = Path.of(System.getProperty("user.home"), ".config", "fusionstudio", "prepared");
            if ("GET".equals(method)) {
                long bytes = 0;
                int files = 0;
                for (Path root : List.of(local, global)) {
                    if (Files.isDirectory(root)) {
                        try (Stream<Path> walk = Files.walk(root)) {
                            for (Path p : walk.filter(Files::isRegularFile).toList()) {
                                bytes += Files.size(p);
                                files++;
                            }
                        }
                    }
                }
                sendJson(ex, 200, "{\"bytes\":" + bytes + ",\"files\":" + files + "}");
            } else {
                for (Path root : List.of(local, global)) {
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
                        Files.createDirectories(root);
                    }
                }
                sendJson(ex, 200, "{\"bytes\":0,\"files\":0}");
            }
        } catch (Exception e) {
            sendJson(ex, 500, "{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        }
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
        boolean autoBalance = booleanField(payload, "autoBalance");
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

            double frontStart = TimecodeSync.sourceStart(payload, false);
            double backStart = TimecodeSync.sourceStart(payload, true);
            // Keep prepared files untrimmed so the per-clip offset remains editable.
            double backOffsetSec = 0; // Preserve original source clocks in prepared files.

            String ffmpegBin = Files.exists(Path.of("/opt/homebrew/bin/ffmpeg")) ? "/opt/homebrew/bin/ffmpeg" : "ffmpeg";
            String chain = preprocessFilterChain(denoise, sharpen, resolution);

            // autoBalance: measure one mid-clip frame from each lens and fold a
            // symmetric meet-in-the-middle exposure match into the
            // per-lens filter chain, so the prepared pair is color-matched on
            // disk (the same sqrt(ratio) split the viewport recommends).
            String frontChain = chain;
            String backChain = chain;
            if (autoBalance) {
                try {
                    BalanceGains balance = computeAutoBalance(ffmpegBin, front, back, frontStart, backStart);
                    if (balance != null) {
                        frontChain = balance.frontFilter() + "," + chain;
                        backChain = balance.backFilter() + "," + chain;
                    }
                } catch (Exception ignored) {
                    // Best-effort: when a frame cannot be measured (clip shorter
                    // than the seek point, decode failure) the pair is still
                    // prepared without the match rather than failing the encode.
                }
            }

            // Encode both lenses concurrently (mirrors /proxy): two VideoToolbox
            // sessions run in parallel since they write to different outputs.
            Process pFront = new ProcessBuilder(
                    ffmpegBin, "-y", "-ss", String.format(Locale.ROOT, "%.9f", TimecodeSync.sourceTime(0, backOffsetSec, false)), "-i", front,
                    "-vf", frontChain, "-pix_fmt", "yuv420p",
                    "-c:v", "hevc_videotoolbox", "-b:v", "45M", "-tag:v", "hvc1", "-an",
                    "-map_metadata", "-1", "-write_tmcd", "0",
                    prepared.front().toString()
            ).redirectErrorStream(true).start();
            List<String> backCmd = new ArrayList<>(List.of(ffmpegBin, "-y"));
            TimecodeSync.addInput(backCmd, back, 0, backOffsetSec, true);
            backCmd.addAll(List.of(
                    "-vf", backChain, "-pix_fmt", "yuv420p",
                    "-c:v", "hevc_videotoolbox", "-b:v", "45M", "-tag:v", "hvc1", "-an",
                    "-map_metadata", "-1", "-write_tmcd", "0",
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
                .append(",\"orientationFrame\":\"camera-to-world-y-up-v2\"")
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
    // Optional syncOffsetSec controls the manual per-source seek correction.
    // are the already-synced prepared pair.
    // Optional stabilize=true: bake the Madgwick gyro orientation into a 30 fps
    // v360 reset_rot sendcmd script so the exported equirect is horizon-leveled
    // exactly like the live viewport.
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

        boolean stabilize = "true".equalsIgnoreCase(params.get("stabilize"));
        // ffmpeg encodes to a .tmp.mp4 sibling first; the finished file is moved
        // atomically onto the requested output only after a clean exit, so a
        // failed encode never leaves a truncated file at the final path.
        Path outPath = Path.of(out);
        Path tmpOutPath = tmpSibling(outPath);

        Path stabFile = null;
        try {
            // Validate the trim range before anything else parses it, so a
            // malformed startSec/endSec is a clean 400 instead of an uncaught
            // NumberFormatException.
            TrimRange range = parseTrimRange(startSec, endSec);

            if (stabilize) {
                String originalFront = params.getOrDefault("sourceFront", front);
                String originalBack = params.getOrDefault("sourceBack", back);
                TelemetryData telemetry;
                try {
                    telemetry = new GpmfExtractor().extract(Path.of(originalFront));
                } catch (IllegalArgumentException e) {
                    throw new IOException("Stabilization requested but no GPMF telemetry track was found in the front clip");
                }
                List<OrientationSample> orientations = new MadgwickAHRS(0.05f).computeOrientations(telemetry);
                if (orientations.isEmpty()) {
                    throw new IOException("Stabilization requested but no gyro samples were found in the front clip");
                }
                stabFile = Files.createTempFile("fusion_stab_", ".txt");
                double frontTrim = TimecodeSync.sourceStart(params, false);
                Files.writeString(stabFile, buildStabilizeScript(orientations, range.startSec() + frontTrim,
                        Double.isNaN(range.endSec()) ? Double.NaN : range.endSec() + frontTrim));
            }

            String bitrate = Math.max(20, Math.round((width * (long) height) / 122880.0)) + "M";
            var cal = parseCalibration(params);
            var maps = StitchMapGenerator.generateOrGetCached(width, height, cal, requestedLensCalibration(params), "2".equals(params.get("lensMode")));

            String ffmpegBin = Files.exists(Path.of("/opt/homebrew/bin/ffmpeg")) ? "/opt/homebrew/bin/ffmpeg" : "ffmpeg";
            String wavPath = findMatchingWav(params.getOrDefault("sourceBack", back));
            List<String> cmd = new ArrayList<>();
            cmd.add(ffmpegBin);
            cmd.add("-y");
            // Inputs 0 and 1: front and back MP4 (with optional -ss seeking)
            addSeekAndInputs(cmd, startSec, front, back, null, params);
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
                TimecodeSync.addInputAt(cmd, wavPath, range.startSec() + TimecodeSync.sourceStart(params, true));
            }
            // When stabilizing, the stitched equirect is re-projected through
            // v360 with the sendcmd-driven reset rotation (the same correction
            // the live viewport applies via uGyroQuat), which re-levels the
            // horizon frame by frame.
            String stabTail = stabilize
                    ? stabilizationTail(stabFile)
                    : "[v]";
            cmd.add("-filter_complex");
            cmd.add(finishExportFilter(stitchFilterChain(cal, cal.edgeLift() > 0.0) + stabTail));

            cmd.add("-map");
            cmd.add("[v]");
            if (wavPath != null) {
                cmd.add("-map");
                cmd.add(wavInput + ":a");
            } else {
                cmd.add("-map");
                cmd.add("0:a?");
            }

            cmd.add("-shortest");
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
            cmd.add(tmpOutPath.toString());

            Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String log = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int exit = proc.waitFor();
            if (exit == 0) {
                // Embed the GSpherical XML descriptor so VLC/YouTube treat the
                // output as 360-degree spherical video, then atomically publish
                // the finished file onto the requested output path.
                injectSv3dBox(tmpOutPath);
                Files.move(tmpOutPath, outPath, StandardCopyOption.REPLACE_EXISTING);
                sendJson(ex, 200, "{\"status\":\"completed\",\"output\":\"" + escapeJson(out) + "\"}");
            } else {
                Files.deleteIfExists(tmpOutPath);
                sendJson(ex, 500, "{\"error\":\"FFmpeg exited with code " + exit + "\",\"log\":\"" + escapeJson(log) + "\"}");
            }
        } catch (IllegalArgumentException e) {
            // malformed startSec/endSec (or other client input) -> HTTP 400
            sendJson(ex, 400, "{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        } catch (Exception e) {
            sendJson(ex, 500, "{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        } finally {
            if (stabFile != null) {
                try {
                    Files.deleteIfExists(stabFile);
                } catch (IOException ignored) {
                    // best-effort cleanup
                }
            }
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

        // ffmpeg encodes to a .tmp.mp4 sibling first; the finished file is moved
        // atomically onto the requested output only after a clean exit.
        Path outPath = Path.of(out);
        Path tmpOutPath = tmpSibling(outPath);

        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);

        Path cmdFile = Files.createTempFile("fusion_cmd_", ".txt");
        try {
            // Validate the trim range before anything else parses it, so a
            // malformed startSec/endSec is a clean 400 instead of an uncaught
            // NumberFormatException.
            TrimRange range = parseTrimRange(startSec, endSec);
            double startOffset = range.startSec();
            String script = buildOvercaptureCurve(body, startOffset);
            Files.writeString(cmdFile, script);

            String bitrate = Math.max(20, Math.round((width * (long) height) / 122880.0)) + "M";
            var cal = parseCalibration(params);
            var maps = StitchMapGenerator.generateOrGetCached(3840, 1920, cal, requestedLensCalibration(params), "2".equals(params.get("lensMode")));

            String ffmpegBin = Files.exists(Path.of("/opt/homebrew/bin/ffmpeg")) ? "/opt/homebrew/bin/ffmpeg" : "ffmpeg";
            String wavPath = findMatchingWav(params.getOrDefault("sourceBack", back));
            List<String> cmd = new ArrayList<>();
            cmd.add(ffmpegBin);
            cmd.add("-y");
            // Inputs 0 and 1: front and back MP4 (with optional -ss seeking)
            addSeekAndInputs(cmd, startSec, front, back, null, params);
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
                TimecodeSync.addInputAt(cmd, wavPath, startOffset + TimecodeSync.sourceStart(params, true));
            }
            cmd.add("-filter_complex");
            cmd.add(finishExportFilter(stitchFilterChain(cal, cal.edgeLift() > 0.0)
                    + ",sendcmd=f=" + cmdFile + ",v360@cam=equirect:flat:w=" + width + ":h=" + height + ":h_fov=95:reset_rot=1[v]"));

            cmd.add("-map");
            cmd.add("[v]");
            if (wavPath != null) {
                cmd.add("-map");
                cmd.add(wavInput + ":a");
            } else {
                cmd.add("-map");
                cmd.add("0:a?");
            }

            cmd.add("-shortest");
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
            if (!Double.isNaN(range.endSec())) {
                cmd.add("-t");
                cmd.add(String.format("%.3f", range.endSec() - startOffset));
            }
            cmd.add(tmpOutPath.toString());

            Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String log = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int exit = proc.waitFor();
            if (exit == 0) {
                // Atomically publish the finished file onto the requested path.
                Files.move(tmpOutPath, outPath, StandardCopyOption.REPLACE_EXISTING);
                sendJson(ex, 200, "{\"status\":\"completed\",\"output\":\"" + escapeJson(out) + "\"}");
            } else {
                Files.deleteIfExists(tmpOutPath);
                sendJson(ex, 500, "{\"error\":\"FFmpeg exited with code " + exit + "\",\"log\":\"" + escapeJson(log) + "\"}");
            }
        } catch (IllegalArgumentException e) {
            // malformed startSec/endSec or keyframe body -> HTTP 400
            sendJson(ex, 400, "{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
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

    // Bake renderer Y-up body orientations into v360 Y-down sampling rotations
    // (YXZ order), matching the viewport's inverse-quaternion ray mapping. Timestamps are relative to the
    // export start (-ss already moved the inputs' timeline origin).
    private static String buildStabilizeScript(List<OrientationSample> orientations, double startSec, double endSec) {
        double first = orientations.getFirst().timestampSec();
        double last = orientations.getLast().timestampSec();
        double clipStart = Math.max(first, startSec);
        double clipEnd = (Double.isNaN(endSec) || endSec > last) ? last : endSec;
        if (clipEnd <= clipStart) return "";

        double step = 1.0 / 30.0;
        StringBuilder script = new StringBuilder();
        for (double t = 0.0; t <= (clipEnd - clipStart) + step / 2.0; t += step) {
            double[] q = sampleOrientation(orientations, clipStart + t);
            double[] angles = StabilizationFrame.v360Angles(q);
            script.append(String.format(Locale.ROOT,
                            "%.3f v360@stab yaw %.3f, v360@stab pitch %.3f, v360@stab roll %.3f;",
                            t, angles[0], angles[1], angles[2]))
                    .append('\n');
        }
        return script.toString();
    }

    // Viewport-matched orientation lookup: clamp to the first/last sample outside
    // the recorded range, SLERP between the surrounding samples inside it.
    private static double[] sampleOrientation(List<OrientationSample> samples, double timeSec) {
        OrientationSample first = samples.getFirst();
        if (timeSec <= first.timestampSec()) {
            return new double[]{first.w(), first.x(), first.y(), first.z()};
        }
        OrientationSample last = samples.getLast();
        if (timeSec >= last.timestampSec()) {
            return new double[]{last.w(), last.x(), last.y(), last.z()};
        }
        int lo = 0;
        int hi = samples.size() - 1;
        while (lo + 1 < hi) {
            int mid = (lo + hi) >>> 1;
            if (samples.get(mid).timestampSec() <= timeSec) lo = mid;
            else hi = mid;
        }
        OrientationSample a = samples.get(lo);
        OrientationSample b = samples.get(hi);
        double span = b.timestampSec() - a.timestampSec();
        double alpha = span > 1e-6 ? (timeSec - a.timestampSec()) / span : 0.0;
        return slerpQuat(new double[]{a.w(), a.x(), a.y(), a.z()},
                         new double[]{b.w(), b.x(), b.y(), b.z()}, alpha);
    }

    // Spherical linear interpolation with shortest-path sign handling; when the
    // quaternions are nearly parallel, plain linear blending is accurate enough.
    private static double[] slerpQuat(double[] a, double[] b, double alpha) {
        double dot = a[0] * b[0] + a[1] * b[1] + a[2] * b[2] + a[3] * b[3];
        double[] bb = b;
        if (dot < 0.0) {
            dot = -dot;
            bb = new double[]{b[0], -b[1], -b[2], -b[3]};
        }
        if (dot > 0.9995) {
            double[] lin = new double[4];
            for (int i = 0; i < 4; i++) lin[i] = a[i] + (bb[i] - a[i]) * alpha;
            return lin;
        }
        double theta = Math.acos(Math.min(1.0, dot));
        double sinTheta = Math.sin(theta);
        double wa = Math.sin((1.0 - alpha) * theta) / sinTheta;
        double wb = Math.sin(alpha * theta) / sinTheta;
        double[] out = new double[4];
        for (int i = 0; i < 4; i++) out[i] = wa * a[i] + wb * bb[i];
        return out;
    }

    // Commands must run before the named filter so frame zero uses its command.
    static String stabilizationTail(Path script) {
        return ",format=gbrp,sendcmd=f=" + script
                + ",v360@stab=equirect:equirect:interp=lanczos:reset_rot=1:rorder=ypr[v]";
    }

    /** Convert RGB working pixels to limited-range BT.709 YUV before encoding.
     * v360/colorchannelmixer can leave a GBR matrix on their output frames;
     * allowing VideoToolbox to pick YUV420 implicitly inherited that wrong tag.
     * This is a color conversion and explicit signaling, not a GoPro grade. */
    static String exportColorFilter() {
        return "format=gbrp,scale=in_range=full:out_range=tv:out_color_matrix=bt709,format=yuv420p,"
                + "setparams=range=limited:color_primaries=bt709:color_trc=bt709:colorspace=bt709";
    }

    static String finishExportFilter(String graph) {
        if (!graph.endsWith("[v]")) throw new IllegalArgumentException("Expected final video pad");
        return graph.substring(0,graph.length()-3) + "," + exportColorFilter() + "[v]";
    }

    // Seek both inputs from their common recording start; reset PTS via input -ss.
    private static void addSeekAndInputs(List<String> cmd, String startSec, String front, String back,
                                         String wavPath, Map<String, String> params) {
        double start = startSec == null || startSec.isBlank() ? 0 : Double.parseDouble(startSec);
        TimecodeSync.addInputAt(cmd, front, start + TimecodeSync.sourceStart(params, false));
        TimecodeSync.addInputAt(cmd, back, start + TimecodeSync.sourceStart(params, true));
        if (wavPath != null) {
            TimecodeSync.addInputAt(cmd, wavPath, start + TimecodeSync.sourceStart(params, true));
        }
    }

    // The parsed and validated optional trim range: startSec defaults to 0 and
    // endSec stays NaN when absent (no -t duration is emitted).
    private record TrimRange(double startSec, double endSec) {
    }

    // Parses the optional startSec/endSec query params and validates them: both
    // must be finite, non-negative seconds, and end must be strictly after
    // start. Throws IllegalArgumentException (mapped to HTTP 400 by the callers)
    // on malformed input.
    private static TrimRange parseTrimRange(String startRaw, String endRaw) {
        double start = 0.0;
        double end = Double.NaN;
        if (startRaw != null && !startRaw.isBlank()) {
            start = parseTrimSeconds("startSec", startRaw);
        }
        if (endRaw != null && !endRaw.isBlank()) {
            end = parseTrimSeconds("endSec", endRaw);
            if (end <= start) {
                throw new IllegalArgumentException("'endSec' must be greater than 'startSec'");
            }
        }
        return new TrimRange(start, end);
    }

    private static double parseTrimSeconds(String name, String raw) {
        double v;
        try {
            v = Double.parseDouble(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("'" + name + "' must be a number of seconds, got: " + raw);
        }
        if (!Double.isFinite(v) || v < 0.0) {
            throw new IllegalArgumentException("'" + name + "' must be a finite value >= 0, got: " + raw);
        }
        return v;
    }

    // The temporary sibling ffmpeg encodes to before the finished file is moved
    // atomically onto the requested output: "x.mp4" -> "x.tmp.mp4" (the name is
    // left untouched when it lacks a .mp4 suffix).
    private static Path tmpSibling(Path outPath) {
        String name = outPath.getFileName().toString();
        String base = name.toLowerCase(Locale.ROOT).endsWith(".mp4")
                ? name.substring(0, name.length() - 4)
                : name;
        return outPath.resolveSibling(base + ".tmp.mp4");
    }

    // Appends the output duration (-t) when an end time is given. The duration is
    // endSec minus startSec, since -ss already moved each input's timeline origin.
    // Callers must run parseTrimRange first so the values are guaranteed numeric.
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
        return ApiSecurity.preflight(ex);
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
                + "[b_eq][6:v]alphamerge[b_alpha];[f_eq][b_alpha]overlay=0:0:format=auto:shortest=1";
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

    private static FusionCalibration.Profile readLensPair(Map<String, String> params) throws IOException {
        String front = params.getOrDefault("sourceFront", params.get("front"));
        String back = params.getOrDefault("sourceBack", params.get("back"));
        if (front == null || back == null) throw new IOException("Front and Back original paths are required");
        var f = FusionCalibration.read(Path.of(front));
        var b = FusionCalibration.read(Path.of(back));
        if (f.isEmpty() || b.isEmpty()) throw new IOException("No supported static Fusion lens metadata in both originals");
        if (!f.get().front().equals(b.get().front()) || !f.get().back().equals(b.get().back())
                || !f.get().geometry().equals(b.get().geometry())) throw new IOException("Front/Back calibration metadata disagree");
        return f.get();
    }

    private static FusionCalibration.Profile requestedLensCalibration(Map<String, String> params) throws IOException {
        if (!"1".equals(params.get("lensMode")) && !"2".equals(params.get("lensMode"))) return null;
        return readLensPair(params);
    }

    private static void handleLensCalibration(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        if (!"GET".equals(ex.getRequestMethod())) { sendJson(ex, 405, "{}"); return; }
        try {
            sendJson(ex, 200, Json.write(readLensPair(parseQuery(ex.getRequestURI().getRawQuery())).json()));
        } catch (Exception e) {
            sendJson(ex, 200, Json.write(Map.of("available", false, "status", String.valueOf(e.getMessage()))));
        }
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
