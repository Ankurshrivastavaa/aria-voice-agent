package com.aura.aria;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A tiny JSON reader/writer.
 *
 * The project deliberately has zero external dependencies, so it builds with
 * nothing but a JDK ({@code javac}) and also runs from the Maven build.
 * This class only supports the JSON shapes this app actually exchanges:
 * objects, arrays, strings, numbers, booleans and null.
 */
final class Json {

    private Json() {
    }

    // ------------------------------------------------------------------ read

    /** Parses JSON text into Map / List / String / Double / Boolean / null. */
    static Object parse(String text) {
        Parser p = new Parser(text == null ? "" : text);
        Object value = p.value();
        p.skipWhitespace();
        return value;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> parseObject(String text) {
        Object value = parse(text);
        if (value instanceof Map) {
            return (Map<String, Object>) value;
        }
        return new LinkedHashMap<>();
    }

    static String str(Map<String, Object> map, String key, String fallback) {
        Object v = map.get(key);
        return v instanceof String s && !s.isBlank() ? s : fallback;
    }

    static double num(Map<String, Object> map, String key, double fallback) {
        Object v = map.get(key);
        return v instanceof Number n ? n.doubleValue() : fallback;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> obj(Map<String, Object> map, String key) {
        Object v = map.get(key);
        return v instanceof Map ? (Map<String, Object>) v : new LinkedHashMap<>();
    }

    private static final class Parser {
        private final String s;
        private int i;

        Parser(String s) {
            this.s = s;
        }

        void skipWhitespace() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
                i++;
            }
        }

        Object value() {
            skipWhitespace();
            if (i >= s.length()) {
                return null;
            }
            char c = s.charAt(i);
            return switch (c) {
                case '{' -> object();
                case '[' -> array();
                case '"' -> string();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", null);
                default -> number();
            };
        }

        private Object literal(String word, Object result) {
            if (s.startsWith(word, i)) {
                i += word.length();
                return result;
            }
            i++;
            return null;
        }

        private Map<String, Object> object() {
            Map<String, Object> map = new LinkedHashMap<>();
            i++; // {
            skipWhitespace();
            if (i < s.length() && s.charAt(i) == '}') {
                i++;
                return map;
            }
            while (i < s.length()) {
                skipWhitespace();
                String key = string();
                skipWhitespace();
                if (i < s.length() && s.charAt(i) == ':') {
                    i++;
                }
                map.put(key, value());
                skipWhitespace();
                if (i < s.length() && s.charAt(i) == ',') {
                    i++;
                } else {
                    break;
                }
            }
            if (i < s.length() && s.charAt(i) == '}') {
                i++;
            }
            return map;
        }

        private List<Object> array() {
            List<Object> list = new ArrayList<>();
            i++; // [
            skipWhitespace();
            if (i < s.length() && s.charAt(i) == ']') {
                i++;
                return list;
            }
            while (i < s.length()) {
                list.add(value());
                skipWhitespace();
                if (i < s.length() && s.charAt(i) == ',') {
                    i++;
                } else {
                    break;
                }
            }
            if (i < s.length() && s.charAt(i) == ']') {
                i++;
            }
            return list;
        }

        private String string() {
            StringBuilder out = new StringBuilder();
            if (i < s.length() && s.charAt(i) == '"') {
                i++;
            }
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') {
                    break;
                }
                if (c == '\\' && i < s.length()) {
                    char e = s.charAt(i++);
                    switch (e) {
                        case 'n' -> out.append('\n');
                        case 't' -> out.append('\t');
                        case 'r' -> out.append('\r');
                        case 'b' -> out.append('\b');
                        case 'f' -> out.append('\f');
                        case 'u' -> {
                            if (i + 4 <= s.length()) {
                                out.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                                i += 4;
                            }
                        }
                        default -> out.append(e);
                    }
                } else {
                    out.append(c);
                }
            }
            return out.toString();
        }

        private Double number() {
            int start = i;
            while (i < s.length() && "-+0123456789.eE".indexOf(s.charAt(i)) >= 0) {
                i++;
            }
            try {
                return Double.parseDouble(s.substring(start, i));
            } catch (NumberFormatException ex) {
                return 0.0;
            }
        }
    }

    // ----------------------------------------------------------------- write

    /** Escapes a string for inclusion inside JSON double quotes. */
    static String esc(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(value.length() + 8);
        for (char c : value.toCharArray()) {
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }

    static String quote(String value) {
        return "\"" + esc(value) + "\"";
    }

    /** Serialises a parsed JSON value (Map/List/String/Number/Boolean/null). */
    static String stringify(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof String str) {
            return quote(str);
        }
        if (value instanceof Boolean || value instanceof Number) {
            if (value instanceof Double d && d == Math.rint(d)) {
                return String.valueOf(d.longValue());
            }
            return String.valueOf(value);
        }
        if (value instanceof Map<?, ?> map) {
            StringBuilder out = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!first) {
                    out.append(",");
                }
                first = false;
                out.append(quote(String.valueOf(entry.getKey())))
                        .append(":").append(stringify(entry.getValue()));
            }
            return out.append("}").toString();
        }
        if (value instanceof List<?> list) {
            StringBuilder out = new StringBuilder("[");
            boolean first = true;
            for (Object item : list) {
                if (!first) {
                    out.append(",");
                }
                first = false;
                out.append(stringify(item));
            }
            return out.append("]").toString();
        }
        return quote(String.valueOf(value));
    }
}
