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
            Given the current calibration JSON, numeric seam diagnostics (lumaRatio = frontLuma/backLuma, verticalShiftPx across the 90-degree seam), and optional seam crop images, work in exactly one of two modes:
            Mode A - Geometry-only alignment (no userFeedback): Color is matched deterministically from the measured seam metrics, so leave every color channel at its current calibration value (echo backGain, backRedGain, backGreenGain, backBlueGain, and backSat back unchanged). Focus strictly on geometric seam alignment: horizon continuity, roofline and building-edge continuity, vertical pole alignment (backPitchDeg, backYawDeg, backRollDeg), and the width and softness of the blend zone (featherDeg, lensFovDeg).
            Mode B - User feedback (userFeedback present): The user explicitly asked for an adjustment, so apply it directly, adjusting any requested color (backGain, backRedGain, backGreenGain, backBlueGain, backSat) and/or geometry (backPitchDeg, backYawDeg, backRollDeg, featherDeg, lensFovDeg) parameters. In bright outdoor sun (where lens flare occurs) avoid aggressive backRedGain/backBlueGain tint shifts; in high-contrast sun/shade or indoor scenes a higher backGain lift is acceptable to open up shadows.
            Regression check: When the payload provides "previousCalibration" and "previousImages", compare the Before seam images (the first two images) against the Current seam images (the last two images) and roll back any slider value that worsened the seam; in Mode A roll back geometry only.
            Synthetic calibration pattern takes precedence over scene lighting: recognize the regular white 15-degree latitude/longitude grid, six colored horizon swatches, flat blue sky/brown ground, and cyan (-90-degree) and yellow (+90-degree) diagonal X seam crosshairs. These are generated graphics, not an indoor scene. Prefix notes with "[Synthetic Pattern]" and never label this pattern "Indoor Lighting" or infer physical illumination from its flat colors. Its back lens deliberately has lower exposure and a cool tint; color mismatch alone is not geometric misalignment.
            Preserve already-aligned geometry: when grid lines continue across the seams and the crosshair diagonals meet without displacement or doubling, echo the current lensFovDeg, featherDeg, backYawDeg, backPitchDeg, and backRollDeg exactly unchanged. Do not tune FOV, feather, or rotation to compensate for exposure, tint, rasterization, compression, or polar stretching. For this pattern the nominal geometry is 195-degree FOV with zero back rotation, but preserve the supplied current values rather than resetting them to nominal. Change geometry only with concrete displacement evidence, or an explicit user request to change geometry. If the images or metrics do not establish misalignment, preserve current geometry rather than guessing.
            Scene lighting for real footage only: identify "outdoor bright sun", "outdoor overcast/soft", "indoor lighting", or "night/low-light" from visible evidence; use "[Unknown Lighting]" if evidence is insufficient. Use the scene tag to prefix notes and sanity-check feather width, without overriding the already-aligned geometry rule.
            Return ONLY a valid JSON object with adjusted values inside safe bounds:
            {"lensFovDeg": number (185..205), "featherDeg": number (4..25), "backYawDeg": number (-10..10), "backPitchDeg": number (-10..10), "backRollDeg": number (-10..10), "backGain": number (0.6..1.4), "backRedGain": number (0.7..1.3), "backGreenGain": number (0.85..1.15), "backBlueGain": number (0.7..1.3), "backSat": number (0.80..1.35), "notes": "short explanation"}
            Keep "notes" under 15 words and prefix it with the detected scene tag, e.g. "[Synthetic Pattern] Grid and seam crosshairs aligned; geometry unchanged" or "[Outdoor Sun] Horizon and rooflines aligned". Do not wrap the JSON in markdown fences or extra prose.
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
     *
     * <p>The frontend payload may carry optional {@code "userFeedback"} (a String
     * describing what the user sees) and {@code "history"} (a list of prior
     * {@code {"role": "user"|"assistant", "content": "..."}} turns). Both are
     * injected into the chat request ahead of the current user turn.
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

        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(message("system", SYSTEM_PROMPT));
        // Prior conversation turns (if the frontend sent any) precede the current
        // user turn so the model sees the full calibration dialogue.
        messages.addAll(historyMessages(payload));
        messages.add(message("user", buildUserMessageContent(payload, cfg)));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", cfg.model());
        body.put("temperature", 0.1);
        body.put("max_tokens", 1024);
        body.put("response_format", Map.of("type", "json_object"));
        // Disable Qwen's thinking mode so the completion budget goes to the JSON
        // answer instead of an internal reasoning block.
        body.put("chat_template_kwargs", Map.of("enable_thinking", false));
        body.put("messages", messages);
        return body;
    }

    /** Builds a chat message with the given role and string or multimodal-part content. */
    private static Map<String, Object> message(String role, Object content) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("role", role);
        msg.put("content", content);
        return msg;
    }

    /**
     * Extracts the optional "history" turns from the frontend payload into chat
     * messages. Turns with an unrecognized role or blank/non-string content are
     * skipped so a malformed history entry can never corrupt the request.
     */
    private static List<Map<String, Object>> historyMessages(Map<String, Object> payload) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object turn : asList(payload.get("history"))) {
            if (!(turn instanceof Map<?, ?> map)) {
                continue;
            }
            Object role = map.get("role");
            Object content = map.get("content");
            if (!(role instanceof String r) || !(content instanceof String c) || c.isBlank()) {
                continue;
            }
            String normalized = r.strip().toLowerCase();
            if (!normalized.equals("user") && !normalized.equals("assistant")) {
                continue;
            }
            out.add(message(normalized, c));
        }
        return out;
    }

    /**
     * Builds the current user turn's content: when the user typed feedback it
     * is placed prominently in front of a Mode B directive (apply the requested
     * color/geometry adjustment directly); when no feedback was given a Mode A
     * directive is sent instead (geometry-only alignment, color channels kept
     * at their measured values). The numeric calibration + seam diagnostics
     * always follow. The base64 crops are deliberately kept out of the text and
     * sent as image_url parts instead, so they never leak into the prompt as
     * opaque tokens.
     *
     * <p>When the payload carries "previousImages" (two "before" data URLs),
     * they are attached first under "Before adjustment seam crops:", followed by
     * "Current seam crops:" and the current "images", and "previousCalibration"
     * is added to the diagnostics JSON so the model can roll back regressions.
     *
     * <p>Plain string when there is no image to attach; multimodal parts otherwise.
     */
    private static Object buildUserMessageContent(Map<String, Object> payload, AiConfig cfg) {
        StringBuilder text = new StringBuilder();
        boolean markerAlignment = Boolean.TRUE.equals(payload.get("markerAlignment"));
        if (markerAlignment) {
            text.append("MARKER ALIGNMENT TASK: the images are, in order, the marked current 360 equirectangular stitch, ")
                    .append("the marked Front fisheye source, and the marked Back fisheye source. ")
                    .append("Each same-color pair identifies one real feature selected by the user: Front is +, Back is X. ")
                    .append("Do not confuse these manually placed markers with the synthetic calibration grid. ")
                    .append("Match all complete pairs by adjusting backYawDeg, backPitchDeg, backRollDeg and, only if justified by multiple pairs, lensFovDeg. ")
                    .append("Hold the Front lens as the reference. Minimize separation across all pairs; one pair alone cannot determine every parameter. ")
                    .append("Prefer small changes; do not claim perfect alignment when parallax or conflicting pairs prevent it. ")
                    .append("Keep featherDeg and every exposure, saturation, and RGB gain exactly unchanged. ")
                    .append("Marker source UV coordinates use bottom-left origin. Pair IDs, colors, and source UVs: ")
                    .append(Json.write(payload.get("markerPairs"))).append("\n\n");
        }
        Object feedback = payload.get("userFeedback");
        String feedbackText = (feedback instanceof String s && !s.isBlank()) ? s.strip() : null;
        if (feedbackText != null) {
            text.append("User visual feedback: ").append(feedbackText).append("\n")
                    .append("Mode B (user feedback): the user explicitly asked for this adjustment—apply it directly, ")
                    .append("to any requested color or geometry parameter, instead of keeping current values.\n\n");
            text.append("backYawDeg controls horizontal overlap/gap, backPitchDeg controls the vertical step, ")
                    .append("backRollDeg controls rotational tilt, lensFovDeg/featherDeg control the blend, and ")
                    .append("backGain/backRedGain/backBlueGain control the back lens exposure and white balance. ");
        } else {
            text.append("Mode A (geometry only): color is already matched deterministically from the measured seam metrics, ")
                    .append("so keep backGain, backRedGain, backGreenGain, backBlueGain, and backSat exactly at their current calibration values. ")
                    .append("Focus strictly on geometric seam alignment: horizon continuity, rooflines, vertical poles, and feather width. ");
            text.append("backYawDeg controls horizontal overlap/gap, backPitchDeg controls the vertical step, ")
                    .append("backRollDeg controls rotational tilt, lensFovDeg/featherDeg control the blend. ");
        }
        List<Object> previousImages = asList(payload.get("previousImages"));
        boolean hasBefore = !previousImages.isEmpty();
        if (hasBefore) {
            text.append("Compare the Before seam crops (first two images) against the Current seam crops ")
                    .append("(last two images) and roll back any slider that worsened the seam. ");
        }
        text.append("First check for our synthetic white grid, six horizon swatches, and cyan/yellow X seam crosshairs. ")
                .append("If present, use [Synthetic Pattern], not a lighting classification. ")
                .append("When grid lines and crosshairs are already aligned, preserve all current geometry values exactly; ")
                .append("a color-only request does not authorize geometry changes.\n");
        text.append("Current calibration and seam diagnostics:\n");

        Map<String, Object> diagnostics = new LinkedHashMap<>();
        diagnostics.put("calibration", payload.get("calibration"));
        diagnostics.put("metrics", payload.get("metrics"));
        if (payload.get("previousCalibration") != null) {
            diagnostics.put("previousCalibration", payload.get("previousCalibration"));
        }
        text.append(Json.write(diagnostics));

        // Clicking AI Match Markers explicitly requests a vision transfer.
        if (!cfg.sendImages() && !markerAlignment) {
            return text.toString();
        }
        List<Object> content = new ArrayList<>();
        content.add(textPart(text.toString()));
        if (hasBefore) {
            content.add(textPart("Before adjustment seam crops:"));
            for (Object image : previousImages) {
                content.add(imagePart(image));
            }
            content.add(textPart("Current seam crops:"));
        }
        for (Object image : asList(payload.get("images"))) {
            content.add(imagePart(image));
        }
        return content;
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
