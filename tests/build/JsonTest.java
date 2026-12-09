import org.vrmods.hub.build.Json;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** Host tests for org.vrmods.hub.build.Json (docs/GAME-BUILD-PACK.md 2.1). */
public final class JsonTest {
    private static int checks;
    private static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); checks++; }
    private static byte[] b(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    private static void rejects(String text, String what) {
        try { Json.parse(b(text)); } catch (Json.JsonException expected) { checks++; return; }
        throw new AssertionError("accepted: " + what);
    }
    private static void notCanonical(String text, String what) {
        try { Json.parseCanonical(b(text)); } catch (Json.JsonException expected) { checks++; return; }
        throw new AssertionError("accepted as canonical: " + what);
    }
    private static void writerRejects(Object value, String what) {
        try { Json.canonical(value); } catch (IllegalArgumentException expected) { checks++; return; }
        throw new AssertionError("writer accepted: " + what);
    }

    public static void main(String[] args) throws Exception {
        // reader: lenient whitespace, strict values
        Map<String, Object> o = Json.asObject(Json.parse(b(" {\n \"b\" : [1, true, false, \"x\\\"y\\\\z\\u0041\\/\"],\r\n\t\"a\": {} } ")));
        check(Json.array(o, "b").equals(Arrays.asList(1L, true, false, "x\"y\\zA/")), "values and escapes");
        check(Json.object(o, "a").isEmpty(), "empty object");
        check(Json.parse(b("9007199254740991")).equals(9007199254740991L), "max safe integer");
        check(Json.parse(b("0")).equals(0L), "zero");
        rejects("null", "null");
        rejects("{\"a\":null}", "nested null");
        rejects("-1", "negative");
        rejects("1.5", "fraction");
        rejects("1e3", "exponent");
        rejects("01", "leading zero");
        rejects("9007199254740992", "beyond 2^53-1");
        rejects("{\"a\":1,\"a\":2}", "duplicate key");
        rejects("{\"a\":1}x", "trailing data");
        rejects("{\"a\":1,}", "trailing comma");
        rejects("[1,]", "trailing array comma");
        rejects("\"a\nb\"", "raw control character");
        rejects("\"\\x\"", "bad escape");
        rejects("{'a':1}", "single quotes");
        rejects("", "empty");
        try { Json.parse(new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, '1'}); throw new AssertionError("BOM accepted"); } catch (Json.JsonException expected) { checks++; }
        try { Json.parse(new byte[] {'"', (byte) 0xC3, '"'}); throw new AssertionError("bad UTF-8 accepted"); } catch (Json.JsonException expected) { checks++; }
        StringBuilder deep = new StringBuilder(); for (int i = 0; i < 100; i++) deep.append('['); for (int i = 0; i < 100; i++) deep.append(']');
        rejects(deep.toString(), "too deep");

        // writer: sorted keys, minimal escapes, trailing newline
        Map<String, Object> m = Json.map("z", 1, "a", Json.map("y", true, "B", "q\"\\"), "m", Arrays.asList(3L, "s", false));
        String c = Json.canonicalString(m);
        check(c.equals("{\"a\":{\"B\":\"q\\\"\\\\\",\"y\":true},\"m\":[3,\"s\",false],\"z\":1}\n"), "canonical bytes: " + c);
        check(Arrays.equals(Json.canonical(Json.parse(b(c))), b(c)), "round trip");
        check(Json.parseCanonical(b(c)) instanceof Map, "parseCanonical accepts canonical");
        check(Json.canonicalString(new Object[] {1L, "a/b"}).equals("[1,\"a/b\"]\n"), "Object[] and unescaped slash");
        writerRejects(null, "null");
        writerRejects(-1L, "negative");
        writerRejects(9007199254740992L, "too large");
        writerRejects("caf\u00e9", "non-ASCII");
        writerRejects("tab\t", "control");
        writerRejects(1.5, "double");
        writerRejects(Json.map("k", null), "null value");

        notCanonical("{\"a\":1}", "missing newline");
        notCanonical("{\"a\":1}\n\n", "two newlines");
        notCanonical("{\"b\":1,\"a\":2}\n", "unsorted");
        notCanonical("{\"a\": 1}\n", "whitespace");
        notCanonical("{\"a\":\"\\u0041\"}\n", "needless escape");
        notCanonical("{\"a\":\"\\/\"}\n", "escaped slash");
        notCanonical("{\"a\":\"\\n\"}\n", "control character");
        notCanonical("{\"a\":\"caf\u00e9\"}\n", "non-ASCII");

        // helpers
        Map<String, Object> row = Json.asObject(Json.parse(b("{\"a\":1,\"b\":\"x\",\"c\":true}")));
        Json.requireKeys(row, List.of("a", "b"), List.of("c"));
        checks++;
        try { Json.requireKeys(row, List.of("a", "b"), null); throw new AssertionError("unknown field accepted"); } catch (Json.JsonException expected) { checks++; }
        try { Json.requireKeys(row, List.of("a", "d"), List.of("b", "c")); throw new AssertionError("missing field accepted"); } catch (Json.JsonException expected) { checks++; }
        try { Json.integer(row, "b"); throw new AssertionError("type confusion"); } catch (Json.JsonException expected) { checks++; }
        check(Json.integer(row, "a") == 1 && Json.string(row, "b").equals("x") && Json.bool(row, "c"), "typed helpers");
        System.out.println("PASS " + checks + " Json checks");
    }
}
