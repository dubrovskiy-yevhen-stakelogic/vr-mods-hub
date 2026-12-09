package org.vrmods.hub.build;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Small strict JSON reader and the canonical writer used by every JSON file inside a game-build pack
 * (docs/GAME-BUILD-PACK.md section 2.1). Pure Java: no android.*, no org.json.
 *
 * <p>Value model: object = {@code Map<String,Object>} (insertion order kept, duplicate keys rejected),
 * array = {@code List<Object>}, string = {@code String}, integer = {@code Long} in 0..2^53-1,
 * {@code Boolean}. {@code null}, signs, fractions and exponents are rejected by the reader.
 * The reader accepts insignificant whitespace and every standard string escape, so it can also read
 * non-canonical files (for example the authority trust file or the kit build.json);
 * {@link #parseCanonical(byte[])} additionally requires the exact canonical bytes.</p>
 */
public final class Json {
    public static final long MAX_INTEGER = 9007199254740991L;
    private static final int MAX_DEPTH = 64;

    /** Parse or canonical-form failure. The message is a short English detail, never a UI key. */
    public static final class JsonException extends IOException {
        public JsonException(String detail) { super(detail); }
    }

    private Json() { }

    // ---------------------------------------------------------------- reader

    /** Parses UTF-8 JSON bytes (no BOM). Exactly one value, optionally surrounded by whitespace. */
    public static Object parse(byte[] bytes) throws JsonException {
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException error) {
            throw new JsonException("invalid UTF-8");
        }
        return parse(text);
    }

    public static Object parse(String text) throws JsonException {
        if (!text.isEmpty() && text.charAt(0) == 0xFEFF) throw new JsonException("BOM not allowed");
        Reader reader = new Reader(text);
        reader.skipSpace();
        Object value = reader.value(0);
        reader.skipSpace();
        if (reader.pos != text.length()) throw new JsonException("trailing data at " + reader.pos);
        return value;
    }

    /** Parses and requires {@code canonical(value)} to equal the input bytes exactly. */
    public static Object parseCanonical(byte[] bytes) throws JsonException {
        Object value = parse(bytes);
        byte[] canonical;
        try { canonical = canonical(value); } catch (IllegalArgumentException error) { throw new JsonException("not canonical: " + error.getMessage()); }
        if (!java.util.Arrays.equals(canonical, bytes)) throw new JsonException("not canonical");
        return value;
    }

    private static final class Reader {
        final String s; int pos;
        Reader(String s) { this.s = s; }
        void skipSpace() { while (pos < s.length()) { char c = s.charAt(pos); if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++; else break; } }
        JsonException fail(String what) { return new JsonException(what + " at " + pos); }
        Object value(int depth) throws JsonException {
            if (depth > MAX_DEPTH) throw fail("nesting too deep");
            if (pos >= s.length()) throw fail("unexpected end");
            char c = s.charAt(pos);
            if (c == '{') return object(depth);
            if (c == '[') return array(depth);
            if (c == '"') return string();
            if (c >= '0' && c <= '9') return number();
            if (s.startsWith("true", pos)) { pos += 4; return Boolean.TRUE; }
            if (s.startsWith("false", pos)) { pos += 5; return Boolean.FALSE; }
            if (s.startsWith("null", pos)) throw fail("null not allowed");
            throw fail("unexpected character");
        }
        Map<String, Object> object(int depth) throws JsonException {
            pos++;
            Map<String, Object> map = new LinkedHashMap<>();
            skipSpace();
            if (pos < s.length() && s.charAt(pos) == '}') { pos++; return map; }
            while (true) {
                skipSpace();
                if (pos >= s.length() || s.charAt(pos) != '"') throw fail("expected key");
                String key = string();
                skipSpace();
                if (pos >= s.length() || s.charAt(pos) != ':') throw fail("expected ':'");
                pos++;
                skipSpace();
                Object value = value(depth + 1);
                if (map.containsKey(key)) throw fail("duplicate key");
                map.put(key, value);
                skipSpace();
                if (pos >= s.length()) throw fail("unexpected end");
                char c = s.charAt(pos++);
                if (c == '}') return map;
                if (c != ',') throw fail("expected ',' or '}'");
            }
        }
        List<Object> array(int depth) throws JsonException {
            pos++;
            List<Object> list = new ArrayList<>();
            skipSpace();
            if (pos < s.length() && s.charAt(pos) == ']') { pos++; return list; }
            while (true) {
                skipSpace();
                list.add(value(depth + 1));
                skipSpace();
                if (pos >= s.length()) throw fail("unexpected end");
                char c = s.charAt(pos++);
                if (c == ']') return list;
                if (c != ',') throw fail("expected ',' or ']'");
            }
        }
        String string() throws JsonException {
            pos++;
            StringBuilder out = new StringBuilder();
            while (true) {
                if (pos >= s.length()) throw fail("unterminated string");
                char c = s.charAt(pos++);
                if (c == '"') return out.toString();
                if (c < 0x20) throw fail("control character in string");
                if (c != '\\') { out.append(c); continue; }
                if (pos >= s.length()) throw fail("unterminated escape");
                char e = s.charAt(pos++);
                switch (e) {
                    case '"': out.append('"'); break;
                    case '\\': out.append('\\'); break;
                    case '/': out.append('/'); break;
                    case 'b': out.append('\b'); break;
                    case 'f': out.append('\f'); break;
                    case 'n': out.append('\n'); break;
                    case 'r': out.append('\r'); break;
                    case 't': out.append('\t'); break;
                    case 'u': {
                        if (pos + 4 > s.length()) throw fail("short unicode escape");
                        int v = 0;
                        for (int i = 0; i < 4; i++) { int d = Character.digit(s.charAt(pos++), 16); if (d < 0) throw fail("bad unicode escape"); v = v * 16 + d; }
                        out.append((char) v);
                        break;
                    }
                    default: throw fail("bad escape");
                }
            }
        }
        Long number() throws JsonException {
            int start = pos;
            while (pos < s.length() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') pos++;
            if (pos < s.length()) { char c = s.charAt(pos); if (c == '.' || c == 'e' || c == 'E') throw fail("only unsigned integers allowed"); }
            String digits = s.substring(start, pos);
            if (digits.length() > 1 && digits.charAt(0) == '0') throw fail("leading zero");
            if (digits.length() > 16) throw fail("integer too large");
            long v = Long.parseLong(digits);
            if (v > MAX_INTEGER) throw fail("integer too large");
            return v;
        }
    }

    // ---------------------------------------------------------------- canonical writer

    /**
     * Canonical bytes: keys sorted by byte order recursively, no whitespace, printable ASCII strings with only
     * {@code \"} and {@code \\} escaped, unsigned integers up to 2^53-1, booleans, one trailing {@code \n}.
     * Accepts Map (String keys), List, Object[], String, Long/Integer/Short/Byte, Boolean.
     * Any other value (null, negative or too large integer, non-printable-ASCII string) is a programming error:
     * {@link IllegalArgumentException}.
     */
    public static byte[] canonical(Object value) {
        StringBuilder out = new StringBuilder();
        write(out, value, 0);
        out.append('\n');
        return out.toString().getBytes(StandardCharsets.US_ASCII);
    }

    /** {@link #canonical(Object)} as a String (includes the trailing newline). */
    public static String canonicalString(Object value) {
        return new String(canonical(value), StandardCharsets.US_ASCII);
    }

    private static void write(StringBuilder out, Object value, int depth) {
        if (depth > MAX_DEPTH) throw new IllegalArgumentException("nesting too deep");
        if (value instanceof Map) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) value).entrySet()) {
                if (!(e.getKey() instanceof String)) throw new IllegalArgumentException("non-string key");
                String key = (String) e.getKey();
                checkAscii(key);
                if (sorted.put(key, e.getValue()) != null) throw new IllegalArgumentException("duplicate key");
            }
            out.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> e : sorted.entrySet()) {
                if (!first) out.append(',');
                first = false;
                writeString(out, e.getKey());
                out.append(':');
                write(out, e.getValue(), depth + 1);
            }
            out.append('}');
        } else if (value instanceof List || value instanceof Object[]) {
            List<?> list = value instanceof List ? (List<?>) value : java.util.Arrays.asList((Object[]) value);
            out.append('[');
            for (int i = 0; i < list.size(); i++) { if (i > 0) out.append(','); write(out, list.get(i), depth + 1); }
            out.append(']');
        } else if (value instanceof String) {
            checkAscii((String) value);
            writeString(out, (String) value);
        } else if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte) {
            long v = ((Number) value).longValue();
            if (v < 0 || v > MAX_INTEGER) throw new IllegalArgumentException("integer out of range");
            out.append(v);
        } else if (value instanceof Boolean) {
            out.append(((Boolean) value) ? "true" : "false");
        } else {
            throw new IllegalArgumentException(value == null ? "null not allowed" : "unsupported type " + value.getClass().getSimpleName());
        }
    }

    private static void checkAscii(String text) {
        for (int i = 0; i < text.length(); i++) { char c = text.charAt(i); if (c < 0x20 || c > 0x7e) throw new IllegalArgumentException("non-printable-ASCII string"); }
    }

    private static void writeString(StringBuilder out, String text) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) { char c = text.charAt(i); if (c == '"' || c == '\\') out.append('\\'); out.append(c); }
        out.append('"');
    }

    // ---------------------------------------------------------------- typed access helpers

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asObject(Object value) throws JsonException {
        if (!(value instanceof Map)) throw new JsonException("expected object");
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    public static List<Object> asArray(Object value) throws JsonException {
        if (!(value instanceof List)) throw new JsonException("expected array");
        return (List<Object>) value;
    }

    public static String asString(Object value) throws JsonException {
        if (!(value instanceof String)) throw new JsonException("expected string");
        return (String) value;
    }

    public static long asLong(Object value) throws JsonException {
        if (!(value instanceof Long || value instanceof Integer)) throw new JsonException("expected integer");
        return ((Number) value).longValue();
    }

    public static boolean asBoolean(Object value) throws JsonException {
        if (!(value instanceof Boolean)) throw new JsonException("expected boolean");
        return (Boolean) value;
    }

    public static Map<String, Object> object(Map<String, Object> map, String key) throws JsonException { return asObject(require(map, key)); }
    public static List<Object> array(Map<String, Object> map, String key) throws JsonException { return asArray(require(map, key)); }
    public static String string(Map<String, Object> map, String key) throws JsonException { return asString(require(map, key)); }
    public static long integer(Map<String, Object> map, String key) throws JsonException { return asLong(require(map, key)); }
    public static boolean bool(Map<String, Object> map, String key) throws JsonException { return asBoolean(require(map, key)); }

    private static Object require(Map<String, Object> map, String key) throws JsonException {
        Object value = map.get(key);
        if (value == null) throw new JsonException("missing field " + key);
        return value;
    }

    /** Requires the object's key set to equal {@code required} plus any subset of {@code optional}. */
    public static void requireKeys(Map<String, Object> map, List<String> required, List<String> optional) throws JsonException {
        for (String key : required) if (!map.containsKey(key)) throw new JsonException("missing field " + key);
        for (String key : map.keySet()) if (!required.contains(key) && (optional == null || !optional.contains(key))) throw new JsonException("unknown field " + key);
    }

    /** Convenience builder for canonical writers: {@code Json.map("a", 1L, "b", "x")}. */
    public static Map<String, Object> map(Object... keyValues) {
        if (keyValues.length % 2 != 0) throw new IllegalArgumentException("odd key/value count");
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) map.put((String) keyValues[i], keyValues[i + 1]);
        return map;
    }

    public static List<Object> emptyList() { return Collections.emptyList(); }
}
