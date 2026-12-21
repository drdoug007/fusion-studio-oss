package com.fusionstudio.sidecar;

import com.fusionstudio.sidecar.gpmf.GpmfExtractor;
import com.fusionstudio.sidecar.gpmf.GpmfExtractor.TelemetryData;
import com.fusionstudio.sidecar.gpmf.MadgwickAHRS;
import com.fusionstudio.sidecar.gpmf.MadgwickAHRS.OrientationSample;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public final class Main {

    // Matches GoPro Fusion naming: GPFR0001.MP4 / GPBK0001.MP4 (or chaptered GF010001 / GB010001)
    private static final Pattern FUSION_PATTERN = Pattern.compile("^(GPFR|GPBK|GF\\d{2}|GB\\d{2})(\\d{4})\\.MP4$", Pattern.CASE_INSENSITIVE);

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
            json.append("{\"id\":\"").append(escapeJson(id)).append("\",")
                .append("\"front\":\"").append(escapeJson(fronts.get(id).toString())).append("\",")
                .append("\"back\":\"").append(escapeJson(backs.get(id).toString())).append("\"}");
        }
        json.append(']');
        sendJson(ex, 200, json.toString());
    }

    // GET /telemetry?file=/path/to/GPFR0001.MP4&beta=0.05
    private static void handleTelemetry(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        Map<String, String> params = parseQuery(ex.getRequestURI().getRawQuery());
        String fileStr = params.get("file");
        if (fileStr == null || fileStr.isBlank()) {
            sendJson(ex, 400, "{\"error\":\"Missing 'file' query parameter\"}");
            return;
        }
        float beta = Float.parseFloat(params.getOrDefault("beta", "0.05"));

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

            StringBuilder json = new StringBuilder(sampled.size() * 64 + 32);
            json.append("{\"count\":").append(sampled.size()).append(",\"samples\":[");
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

    // GET /export?front=...&back=...&out=...
    private static void handleExport(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        Map<String, String> params = parseQuery(ex.getRequestURI().getRawQuery());
        String front = params.get("front");
        String back = params.get("back");
        String out = params.get("out");

        if (front == null || back == null || out == null) {
            sendJson(ex, 400, "{\"error\":\"Required params: front, back, out\"}");
            return;
        }

        String ffmpegBin = Files.exists(Path.of("/opt/homebrew/bin/ffmpeg")) ? "/opt/homebrew/bin/ffmpeg" : "ffmpeg";
        List<String> cmd = List.of(
                ffmpegBin, "-y",
                "-i", front,
                "-i", back,
                "-filter_complex", "[0:v][1:v]hstack=inputs=2,v360=dfisheye:equirect:ih_fov=195:iv_fov=195[v]",
                "-map", "[v]",
                "-map", "0:a?",
                "-c:v", "hevc_videotoolbox",
                "-b:v", "60M",
                "-tag:v", "hvc1",
                "-c:a", "aac",
                "-b:a", "320k",
                out
        );

        try {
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
        }
    }

    // POST /export-overcapture?front=...&back=...&out=...&lensFovDeg=195
    // Body: one "timeSec,yawDeg,pitchDeg,rollDeg,fovDeg" line per virtual camera keyframe.
    private static void handleExportOvercapture(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        Map<String, String> params = parseQuery(ex.getRequestURI().getRawQuery());
        String front = params.get("front");
        String back = params.get("back");
        String out = params.get("out");
        String lensFovDeg = params.getOrDefault("lensFovDeg", "195");

        if (front == null || back == null || out == null) {
            sendJson(ex, 400, "{\"error\":\"Required params: front, back, out\"}");
            return;
        }

        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);

        Path cmdFile = Files.createTempFile("fusion_cmd_", ".txt");
        try {
            StringBuilder script = new StringBuilder();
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
                script.append(String.format(
                                "%s v360@cam yaw %s, v360@cam pitch %s, v360@cam roll %s, v360@cam h_fov %s;",
                                timeSec, yaw, pitch, roll, fov))
                        .append('\n');
            }
            Files.writeString(cmdFile, script.toString());

            String ffmpegBin = Files.exists(Path.of("/opt/homebrew/bin/ffmpeg")) ? "/opt/homebrew/bin/ffmpeg" : "ffmpeg";
            List<String> cmd = List.of(
                    ffmpegBin, "-y",
                    "-i", front,
                    "-i", back,
                    "-filter_complex", "[0:v][1:v]hstack=inputs=2,v360=dfisheye:equirect:ih_fov=" + lensFovDeg + ":iv_fov=" + lensFovDeg
                            + ",sendcmd=f=" + cmdFile + ",v360@cam=equirect:flat:w=1920:h=1080:h_fov=95[v]",
                    "-map", "[v]",
                    "-map", "0:a?",
                    "-c:v", "hevc_videotoolbox",
                    "-b:v", "35M",
                    "-tag:v", "hvc1",
                    "-c:a", "aac",
                    "-b:a", "320k",
                    out
            );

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

    private static boolean handleCorsPreflight(HttpExchange ex) throws IOException {
        ex.getResponseHeaders().add("Access-Control-Allow-Origin", "*");
        ex.getResponseHeaders().add("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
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

    private static String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }
}