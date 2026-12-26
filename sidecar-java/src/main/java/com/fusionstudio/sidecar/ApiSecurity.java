package com.fusionstudio.sidecar;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Set;

/** Separate UI capability: never accepted by the MCP listener. */
final class ApiSecurity {
    static final String UI_TOKEN = token();
    private static final Set<String> ORIGINS = Set.of("http://localhost:1420", "http://127.0.0.1:1420", "tauri://localhost", "http://tauri.localhost", "https://tauri.localhost");
    static String token() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
    static boolean matches(String expected, String supplied) {
        return supplied != null && supplied.length() < 256 && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), supplied.getBytes(StandardCharsets.UTF_8));
    }
    static boolean loopbackHost(HttpExchange ex) {
        return ("127.0.0.1:" + ex.getLocalAddress().getPort()).equals(ex.getRequestHeaders().getFirst("Host"));
    }
    static boolean preflight(HttpExchange ex) throws IOException {
        String origin = ex.getRequestHeaders().getFirst("Origin");
        if (!loopbackHost(ex) || (origin != null && !ORIGINS.contains(origin))) return reject(ex);
        if (origin != null) {
            ex.getResponseHeaders().set("Access-Control-Allow-Origin", origin);
            ex.getResponseHeaders().set("Vary", "Origin");
        }
        ex.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
        ex.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type, X-Fusion-UI-Token");
        if ("OPTIONS".equals(ex.getRequestMethod())) {
            ex.sendResponseHeaders(204, -1); ex.close(); return true;
        }
        return !matches(UI_TOKEN, ex.getRequestHeaders().getFirst("X-Fusion-UI-Token")) && reject(ex);
    }
    private static boolean reject(HttpExchange ex) throws IOException {
        ex.sendResponseHeaders(403, -1); ex.close(); return true;
    }
}
