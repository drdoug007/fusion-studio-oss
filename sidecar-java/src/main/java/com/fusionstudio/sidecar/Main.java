package com.fusionstudio.sidecar;

import com.fusionstudio.sidecar.ai.Json;
import com.fusionstudio.sidecar.ai.VisionAlignmentClient;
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
import java.util.LinkedHashMap;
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
        server.createContext("/ai-config", Main::handleAiConfig);
        server.createContext("/auto-align", Main::handleAutoAlign);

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
            String backPath = backs.get(id).toString();
            String wavPath = findMatchingWav(backPath);
            json.append("{\"id\":\"").append(escapeJson(id)).append("\",")
                .append("\"front\":\"").append(escapeJson(fronts.get(id).toString())).append("\",")
                .append("\"back\":\"").append(escapeJson(backPath)).append("\"");
            if (wavPath != null) {
                json.append(",\"wav\":\"").append(escapeJson(wavPath)).append("\"");
            }
            json.append('}');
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

    // GET /export?front=...&back=...&out=...&lensFovDeg=195
    private static void handleExport(HttpExchange ex) throws IOException {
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

        String ffmpegBin = Files.exists(Path.of("/opt/homebrew/bin/ffmpeg")) ? "/opt/homebrew/bin/ffmpeg" : "ffmpeg";
        String wavPath = findMatchingWav(back);
        List<String> cmd = new ArrayList<>();
        cmd.add(ffmpegBin);
        cmd.add("-y");
        cmd.add("-i");
        cmd.add(front);
        cmd.add("-i");
        cmd.add(back);
        if (wavPath != null) {
            cmd.add("-i");
            cmd.add(wavPath);
        }
        cmd.add("-filter_complex");
        cmd.add("[0:v][1:v]hstack=inputs=2,v360=dfisheye:equirect:ih_fov=" + lensFovDeg + ":iv_fov=" + lensFovDeg + "[v]");
        cmd.add("-map");
        cmd.add("[v]");
        if (wavPath != null) {
            cmd.add("-map");
            cmd.add("2:a");
        } else {
            cmd.add("-map");
            cmd.add("0:a?");
        }
        cmd.add("-c:v");
        cmd.add("hevc_videotoolbox");
        cmd.add("-b:v");
        cmd.add("60M");
        cmd.add("-tag:v");
        cmd.add("hvc1");
        cmd.add("-c:a");
        cmd.add("aac");
        cmd.add("-b:a");
        cmd.add(wavPath != null ? "384k" : "320k");
        // 360-degree metadata so players (YouTube, VLC) treat the output as
        // spherical equirectangular video rather than a flat frame.
        cmd.add("-metadata:s:v:0");
        cmd.add("spherical=1");
        cmd.add("-metadata:s:v:0");
        cmd.add("projection=equirectangular");
        cmd.add("-metadata:s:v:0");
        cmd.add("stereo_mode=mono");
        cmd.add(out);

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
            String wavPath = findMatchingWav(back);
            List<String> cmd = new ArrayList<>();
            cmd.add(ffmpegBin);
            cmd.add("-y");
            cmd.add("-i");
            cmd.add(front);
            cmd.add("-i");
            cmd.add(back);
            if (wavPath != null) {
                cmd.add("-i");
                cmd.add(wavPath);
            }
            cmd.add("-filter_complex");
            cmd.add("[0:v][1:v]hstack=inputs=2,v360=dfisheye:equirect:ih_fov=" + lensFovDeg + ":iv_fov=" + lensFovDeg
                    + ",sendcmd=f=" + cmdFile + ",v360@cam=equirect:flat:w=1920:h=1080:h_fov=95[v]");
            cmd.add("-map");
            cmd.add("[v]");
            if (wavPath != null) {
                cmd.add("-map");
                cmd.add("2:a");
            } else {
                cmd.add("-map");
                cmd.add("0:a?");
            }
            cmd.add("-c:v");
            cmd.add("hevc_videotoolbox");
            cmd.add("-b:v");
            cmd.add("35M");
            cmd.add("-tag:v");
            cmd.add("hvc1");
            cmd.add("-c:a");
            cmd.add("aac");
            cmd.add("-b:a");
            cmd.add(wavPath != null ? "384k" : "320k");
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
            sendJson(ex, 200, clampCalibration(content));
        } catch (Exception e) {
            sendJson(ex, 500, "{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        }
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
    // non-numeric) are left out so the frontend keeps its current value.
    private static String clampCalibration(String contentJson) throws IOException {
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
        putClamped(cal, proposal, "backGain", 0.6, 1.4);

        Object notes = proposal.get("notes");
        cal.put("notes", notes instanceof String s ? s : "");

        return Json.write(cal);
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
}