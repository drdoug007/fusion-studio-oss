package com.fusionstudio.sidecar;

import java.util.*;

/** Validates the bounded in-memory image bridge without loading image libraries. */
final class McpPreview {
    static final int MAX_CONTROL_BYTES = 2 * 1024 * 1024;
    static final int MAX_IMAGE_BASE64 = 512 * 1024;

    static List<Object> content(Object value, Map<String,Object> captureState) {
        if (!(value instanceof Map<?,?> capture) || !(capture.get("images") instanceof List<?> images) || images.size()!=3) throw new IllegalArgumentException();
        List<Object> content = new ArrayList<>();
        content.add(Map.of("type","text","text",com.fusionstudio.sidecar.ai.Json.write(Map.of(
            "state",captureState,"projection","equirectangular","overlays",false,
            "adaptiveSeamPreview",Boolean.TRUE.equals(capture.get("adaptiveSeamPreview")),
            "note","Front and Back are raw preview pixels; stitched includes current calibration and stabilization. Times are source seconds. Playback is unchanged."))));
        String[] names={"front","back","stitched"};
        for (int i=0;i<3;i++) {
            if (!(images.get(i) instanceof Map<?,?> image) || !names[i].equals(image.get("view")) || !(image.get("data") instanceof String data)) throw new IllegalArgumentException();
            int width=dimension(image.get("width")),height=dimension(image.get("height"));
            int maxWidth=i==2?1280:640;
            if(width>maxWidth || height>640 || (i==2 && (width!=1280 || height!=640))) throw new IllegalArgumentException();
            if (data.length()>MAX_IMAGE_BASE64 || data.length()<8) throw new IllegalArgumentException();
            byte[] jpeg=Base64.getDecoder().decode(data);
            if(jpeg.length<4 || (jpeg[0]&255)!=255 || (jpeg[1]&255)!=216 || (jpeg[2]&255)!=255 || (jpeg[jpeg.length-2]&255)!=255 || (jpeg[jpeg.length-1]&255)!=217) throw new IllegalArgumentException();
            Object time=image.get("sourceTimeSec");
            if (!(time instanceof Number n) || !Double.isFinite(n.doubleValue()) || n.doubleValue()<0 || n.doubleValue()>1e9) throw new IllegalArgumentException();
            content.add(Map.of("type","text","text",names[i]+" · "+width+"×"+height+" · source "+n.doubleValue()+" s"));
            content.add(Map.of("type","image","mimeType","image/jpeg","data",data));
        }
        return List.copyOf(content);
    }
    private static int dimension(Object value) {
        if (!(value instanceof Number n) || !Double.isFinite(n.doubleValue()) || n.doubleValue()<1 || n.doubleValue()!=n.intValue()) throw new IllegalArgumentException();
        return n.intValue();
    }
}
