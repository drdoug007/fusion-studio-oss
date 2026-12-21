package com.fusionstudio.sidecar.ai;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;

public final class VisionAlignmentClient {

    public record AiConfig(String endpointUrl, String model, String apiKey, boolean sendImages) {}

    private static final Path CONFIG_PATH = Path.of(
            System.getProperty("user.home"), ".config", "fusionstudio", "ai.properties"
    );

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public AiConfig loadConfig() {
        Properties props = new Properties();
        ensureDefaultConfigFile();
        if (Files.exists(CONFIG_PATH)) {
            try (InputStream in = Files.newInputStream(CONFIG_PATH)) {
                props.load(in);
            } catch (IOException ignored) {}
        }

        String url = envOrProp("FUSION_AI_URL", props, "endpoint.url", "http://localhost:8000/v1/chat/completions");
        String model = envOrProp("FUSION_AI_MODEL", props, "model", "Qwen4-35B-A3B-4bit");
        String key = envOrProp("FUSION_AI_API_KEY", props, "api.key", "");
        boolean sendImages = Boolean.parseBoolean(envOrProp("FUSION_AI_VISION", props, "vision.enabled", "false"));
        return new AiConfig(url, model, key, sendImages);
    }

    public String suggestCalibration(String frontendPayloadJson) throws IOException, InterruptedException {
        AiConfig cfg = loadConfig();

        String systemPrompt = """
                You are calibrating a GoPro Fusion dual-fisheye 360 camera stitch.
                Given the current calibration JSON, numeric seam diagnostics (lumaRatio = frontLuma/backLuma, verticalShiftPx across the 90-degree seam), and optional seam crop images:
                Return ONLY a valid JSON object with adjusted values inside safe bounds:
                {"lensFovDeg": number (185..205), "featherDeg": number (4..25), "backYawDeg": number (-10..10), "backPitchDeg": number (-10..10), "backRollDeg": number (-10..10), "backGain": number (0.6..1.4), "notes": "short explanation"}
                """;

        // Build OpenAI-compatible chat completion body without reflection
        String requestBody = """
                {
                  "model": "%s",
                  "temperature": 0.1,
                  "max_tokens": 256,
                  "response_format": { "type": "json_object" },
                  "messages": [
                    { "role": "system", "content": "%s" },
                    { "role": "user", "content": %s }
                  ]
                }
                """.formatted(
                escapeJson(cfg.model()),
                escapeJson(systemPrompt),
                buildUserMessageContent(frontendPayloadJson, cfg.sendImages())
        );

        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(URI.create(cfg.endpointUrl()))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8));

        if (!cfg.apiKey().isBlank()) {
            reqBuilder.header("Authorization", "Bearer " + cfg.apiKey());
        }

        HttpResponse<String> resp = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("AI endpoint returned HTTP " + resp.statusCode() + ": " + resp.body());
        }
        return resp.body();
    }

    private String buildUserMessageContent(String frontendPayloadJson, boolean includeImages) {
        // Expects frontendPayloadJson to contain {"metrics": {...}, "calibration": {...}, "images": ["data:image/png;base64,...", ...]}
        if (!includeImages || !frontendPayloadJson.contains("\"data:image/")) {
            return "\"" + escapeJson("Analyze these stitch seam metrics and current calibration:\n" + frontendPayloadJson) + "\"";
        }
        // Extract base64 data URLs if vision is enabled
        StringBuilder parts = new StringBuilder("[{\"type\":\"text\",\"text\":\"")
                .append(escapeJson("Calibrate this dual-fisheye stitch using the seam crops and metrics:\n" + stripImagesField(frontendPayloadJson)))
                .append("\"}");

        int idx = 0;
        while ((idx = frontendPayloadJson.indexOf("data:image/", idx)) != -1) {
            int end = frontendPayloadJson.indexOf('"', idx);
            if (end == -1) break;
            String dataUrl = frontendPayloadJson.substring(idx, end);
            parts.append(",{\"type\":\"image_url\",\"image_url\":{\"url\":\"")
                 .append(escapeJson(dataUrl))
                 .append("\"}}");
            idx = end + 1;
        }
        parts.append(']');
        return parts.toString();
    }

    private String stripImagesField(String json) {
        int imgIdx = json.indexOf("\"images\"");
        return imgIdx > 0 ? json.substring(0, imgIdx) + "}" : json;
    }

    private void ensureDefaultConfigFile() {
        if (Files.exists(CONFIG_PATH)) return;
        try {
            Files.createDirectories(CONFIG_PATH.getParent());
            String template = """
                    # FusionStudio AI Seam Calibration Config
                    endpoint.url=http://localhost:8000/v1/chat/completions
                    model=Qwen4-35B-A3B-4bit
                    api.key=
                    vision.enabled=false
                    """;
            Files.writeString(CONFIG_PATH, template, StandardCharsets.UTF_8);
        } catch (IOException ignored) {}
    }

    private static String envOrProp(String envKey, Properties props, String propKey, String fallback) {
        String env = System.getenv(envKey);
        if (env != null && !env.isBlank()) return env.trim();
        String val = props.getProperty(propKey);
        return (val != null && !val.isBlank()) ? val.trim() : fallback;
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }
}

