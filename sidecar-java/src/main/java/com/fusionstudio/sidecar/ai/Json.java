package com.fusionstudio.sidecar.ai;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal, dependency-free JSON reader/writer for the AI sidecar.
 *
 * <p>Native-image safe: pure string scanning with no reflection and no external
 * libraries. {@link #parse} returns nested {@link Map}/{@link List} with
 * {@link String}/{@link Double}/{@link Boolean}/null leaves; {@link #write}
 * serializes that shape back to compact JSON. {@link LinkedHashMap} preserves
 * insertion order so request/response key order is stable.
 */
public final class Json {

    private Json() {}

    // ================= Reader =================

    /**
     * Parses a JSON document into nested {@link Map}/{@link List}/{@link String}/
     * {@link Double}/{@link Boolean}/null values. Throws {@link IllegalArgumentException}
     * on malformed input.
     */
    public static Object parse(String json) {
        Parser parser = new Parser(json);
        Object value = parser.readValue();
        parser.skipWhitespace();
        if (!parser.atEnd()) {
            throw parser.error("Trailing content after JSON value");
        }
        return value;
    }

    /** Parses and returns the root as an object map, or an empty map if the root is not an object. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String json) {
        Object root = parse(json);
        return root instanceof Map ? (Map<String, Object>) root : new LinkedHashMap<>();
    }

    private static final class Parser {
        private final String src;
        private int pos;

        Parser(String src) {
            this.src = src;
        }

        boolean atEnd() {
            return pos >= src.length();
        }

        IllegalArgumentException error(String msg) {
            return new IllegalArgumentException("JSON parse error at index " + pos + ": " + msg);
        }

        void skipWhitespace() {
            while (pos < src.length() && Character.isWhitespace(src.charAt(pos))) {
                pos++;
            }
        }

        Object readValue() {
            skipWhitespace();
            if (atEnd()) {
                throw error("Unexpected end of input");
            }
            char c = src.charAt(pos);
            return switch (c) {
                case '{' -> readObject();
                case '[' -> readArray();
                case '"' -> readString();
                case 't', 'f' -> readBoolean();
                case 'n' -> readNull();
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        yield readNumber();
                    }
                    throw error("Unexpected character '" + c + "'");
                }
            };
        }

        private Map<String, Object> readObject() {
            Map<String, Object> map = new LinkedHashMap<>();
            pos++; // consume '{'
            skipWhitespace();
            if (!atEnd() && src.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWhitespace();
                String key = readString();
                skipWhitespace();
                if (atEnd() || src.charAt(pos) != ':') {
                    throw error("Expected ':' after key '" + key + "'");
                }
                pos++; // consume ':'
                map.put(key, readValue());
                skipWhitespace();
                if (!atEnd() && src.charAt(pos) == ',') {
                    pos++;
                    continue;
                }
                if (!atEnd() && src.charAt(pos) == '}') {
                    pos++;
                    return map;
                }
                throw error("Expected ',' or '}' in object");
            }
        }

        private List<Object> readArray() {
            List<Object> list = new ArrayList<>();
            pos++; // consume '['
            skipWhitespace();
            if (!atEnd() && src.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(readValue());
                skipWhitespace();
                if (!atEnd() && src.charAt(pos) == ',') {
                    pos++;
                    continue;
                }
                if (!atEnd() && src.charAt(pos) == ']') {
                    pos++;
                    return list;
                }
                throw error("Expected ',' or ']' in array");
            }
        }

        private String readString() {
            if (atEnd() || src.charAt(pos) != '"') {
                throw error("Expected '\"' at start of string");
            }
            pos++; // consume opening quote
            StringBuilder sb = new StringBuilder();
            while (true) {
                if (pos >= src.length()) {
                    throw error("Unterminated string");
                }
                char c = src.charAt(pos);
                if (c == '"') {
                    pos++;
                    return sb.toString();
                }
                if (c == '\\') {
                    pos++;
                    if (pos >= src.length()) {
                        throw error("Unterminated escape sequence");
                    }
                    char e = src.charAt(pos);
                    switch (e) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case '/' -> sb.append('/');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 >= src.length()) {
                                throw error("Invalid unicode escape");
                            }
                            sb.append((char) Integer.parseInt(src.substring(pos + 1, pos + 5), 16));
                            pos += 4;
                        }
                        default -> throw error("Invalid escape sequence");
                    }
                    pos++;
                } else {
                    sb.append(c);
                    pos++;
                }
            }
        }

        private Object readNumber() {
            int start = pos;
            if (!atEnd() && src.charAt(pos) == '-') {
                pos++;
            }
            while (!atEnd() && isDigit(src.charAt(pos))) {
                pos++;
            }
            if (!atEnd() && src.charAt(pos) == '.') {
                pos++;
                while (!atEnd() && isDigit(src.charAt(pos))) {
                    pos++;
                }
            }
            if (!atEnd() && (src.charAt(pos) == 'e' || src.charAt(pos) == 'E')) {
                pos++;
                if (!atEnd() && (src.charAt(pos) == '+' || src.charAt(pos) == '-')) {
                    pos++;
                }
                while (!atEnd() && isDigit(src.charAt(pos))) {
                    pos++;
                }
            }
            return Double.parseDouble(src.substring(start, pos));
        }

        private Object readBoolean() {
            if (src.startsWith("true", pos)) {
                pos += 4;
                return Boolean.TRUE;
            }
            if (src.startsWith("false", pos)) {
                pos += 5;
                return Boolean.FALSE;
            }
            throw error("Invalid literal");
        }

        private Object readNull() {
            if (src.startsWith("null", pos)) {
                pos += 4;
                return null;
            }
            throw error("Invalid literal");
        }

        private static boolean isDigit(char c) {
            return c >= '0' && c <= '9';
        }
    }

    // ================= Writer =================

    /** Serializes a Map/List/String/Number/Boolean/null value to compact JSON. */
    public static String write(Object value) {
        StringBuilder sb = new StringBuilder();
        writeValue(value, sb);
        return sb.toString();
    }

    private static void writeValue(Object value, StringBuilder sb) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof String s) {
            writeString(s, sb);
        } else if (value instanceof Boolean b) {
            sb.append(b.toString());
        } else if (value instanceof Number n) {
            writeNumber(n, sb);
        } else if (value instanceof Map<?, ?> m) {
            writeObject(m, sb);
        } else if (value instanceof List<?> l) {
            writeArray(l, sb);
        } else {
            throw new IllegalArgumentException("Cannot serialize value of type " + value.getClass().getName());
        }
    }

    private static void writeObject(Map<?, ?> map, StringBuilder sb) {
        sb.append('{');
        boolean first = true;
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            writeString(String.valueOf(entry.getKey()), sb);
            sb.append(':');
            writeValue(entry.getValue(), sb);
        }
        sb.append('}');
    }

    private static void writeArray(List<?> list, StringBuilder sb) {
        sb.append('[');
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            writeValue(list.get(i), sb);
        }
        sb.append(']');
    }

    private static void writeNumber(Number n, StringBuilder sb) {
        double d = n.doubleValue();
        if (d == Math.rint(d) && !Double.isInfinite(d) && Math.abs(d) < 1e15) {
            sb.append(Long.toString((long) d));
        } else {
            sb.append(n.toString());
        }
    }

    private static void writeString(String s, StringBuilder sb) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append("\\u");
                        sb.append(String.format("%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }
}
