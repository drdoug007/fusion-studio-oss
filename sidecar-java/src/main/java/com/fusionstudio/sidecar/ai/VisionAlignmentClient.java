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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Client for an OpenAI-compatible chat-completions endpoint used to propose
 * seam-calibration adjustments from luma/shift diagnostics and optional seam
 * crop images.
 *
 * <p>Configuration is read from {@code ~/.config/fusionstudio/ai.properties}
 * with {@code FUSION_AI_*} environment overrides. The raw API key never leaves
 * this class: only a boolean "is a key configured" flag is surfaced to callers.
 */
public final class VisionAlignmentClient {

    public record AiConfig(String endpointUrl, String model, String apiKey, boolean sendImages) {}

    private static final Path CONFIG_PATH = Path.of(
            System.getProperty("user.home"), ".config", "fusionstudio", "ai.properties"
    );

    private static final String SYSTEM_PROMPT = """
            You are calibrating a GoPro Fusion dual-fisheye 360 camera stitch.
            Given the current calibration JSON, numeric seam diagnostics (lumaRatio = frontLuma/backLuma, verticalShiftPx across the 90-degree seam), and optional seam crop images:
            Return ONLY a valid JSON object with adjusted values inside safe bounds:
            {"lensFovDeg": number (185..205), "featherDeg": number (4..25), "backYawDeg": number (-10..10), "backPitchDeg": number (-10..10), "backRollDeg": number (-10..10), "backGain": number (0.6..1.4), "notes": "short explanation"}
            Keep "notes" under 15 words. Do not wrap the JSON in markdown fences or extra prose.
            """;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public AiConfig loadConfig() {
        Properties props = new Properties();
        ensureDefaultConfigFile();
        if (Files.exists(CONFIG_PATH)) {
            try (InputStream in = Files.newInputStream(CONFIG_PATH)) {
                props.load(in);
            } catch (IOException ignored) {
                // Fall back to defaults/env if the config file is unreadable.
            }
        }
        String url = envOrProp("FUSION_AI_URL", props, "endpoint.url", "http://localhost:8000/v1/chat/completions");
        String model = envOrProp("FUSION_AI_MODEL", props, "model", "Qwen4-35B-A3B-4bit");
        String key = envOrProp("FUSION_AI_API_KEY", props, "api.key", "");
        boolean sendImages = Boolean.parseBoolean(envOrProp("FUSION_AI_VISION", props, "vision.enabled", "false"));
        return new AiConfig(url, model, key, sendImages);
    }

    /**
     * Sends the current calibration, seam diagnostics, and (when vision is
     * enabled) seam crop images to the configured endpoint, and returns the raw
     * chat-completion response body.
     */
    public String suggestCalibration(String frontendPayloadJson) throws IOException, InterruptedException {
        AiConfig cfg = loadConfig();
        String requestBody = Json.write(buildRequest(cfg, frontendPayloadJson));

        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create(cfg.endpointUrl()))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8));
        if (!cfg.apiKey().isBlank()) {
            req.header("Authorization", "Bearer " + cfg.apiKey());
        }

        HttpResponse<String> resp = httpClient.send(req.build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("AI endpoint returned HTTP " + resp.statusCode() + ": " + resp.body());
        }
        return resp.body();
    }

    // --- Request construction ---

    private static Map<String, Object> buildRequest(AiConfig cfg, String frontendPayloadJson) {
        Map<String, Object> payload = parsePayload(frontendPayloadJson);

        // Text turn carries the numeric calibration + seam diagnostics. The base64
        // crops are deliberately kept out of the text and sent as image_url parts
        // instead, so they never leak into the prompt as opaque tokens.
        Map<String, Object> diagnostics = new LinkedHashMap<>();
        diagnostics.put("calibration", payload.get("calibration"));
        diagnostics.put("metrics", payload.get("metrics"));
        String text = "Calibrate this dual-fisheye stitch. Current calibration and seam diagnostics:\n"
                + Json.write(diagnostics);

        List<Object> content = new ArrayList<>();
        content.add(textPart(text));

        if (cfg.sendImages()) {
            for (Object image : asList(payload.get("images"))) {
                content.add(imagePart(image));
            }
        }

        Map<String, Object> systemMessage = new LinkedHashMap<>();
        systemMessage.put("role", "system");
        systemMessage.put("content", SYSTEM_PROMPT);

        Map<String, Object> userMessage = new LinkedHashMap<>();
        userMessage.put("role", "user");
        // Plain string when there is no image to attach; multimodal parts otherwise.
        userMessage.put("content", content.size() == 1 ? text : content);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", cfg.model());
        body.put("temperature", 0.1);
        body.put("max_tokens", 1024);
        body.put("response_format", Map.of("type", "json_object"));
        // Disable Qwen's thinking mode so the completion budget goes to the JSON
        // answer instead of an internal reasoning block.
        body.put("chat_template_kwargs", Map.of("enable_thinking", false));
        body.put("messages", List.of(systemMessage, userMessage));
        return body;
    }

    private static Map<String, Object> parsePayload(String json) {
        try {
            return Json.parseObject(json);
        } catch (RuntimeException e) {
            // Malformed input from the frontend: degrade to an empty diagnostics
            // object rather than failing the whole request.
            return new LinkedHashMap<>();
        }
    }

    private static Map<String, Object> textPart(String text) {
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("type", "text");
        part.put("text", text);
        return part;
    }

    private static Map<String, Object> imagePart(Object dataUrl) {
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("type", "image_url");
        Map<String, Object> url = new LinkedHashMap<>();
        url.put("url", dataUrl);
        part.put("image_url", url);
        return part;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object value) {
        return value instanceof List ? (List<Object>) value : List.of();
    }

    // --- Config file helpers ---

    private static void ensureDefaultConfigFile() {
        if (Files.exists(CONFIG_PATH)) {
            return;
        }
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
        } catch (IOException ignored) {
            // A non-writable home should never stop the sidecar from starting.
        }
    }

    private static String envOrProp(String envKey, Properties props, String propKey, String fallback) {
        String env = System.getenv(envKey);
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        String val = props.getProperty(propKey);
        return (val != null && !val.isBlank()) ? val.trim() : fallback;
    }
}
