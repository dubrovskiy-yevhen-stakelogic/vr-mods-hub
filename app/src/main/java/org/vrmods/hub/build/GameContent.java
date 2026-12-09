package org.vrmods.hub.build;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;

/**
 * {@code files/game-content.json} (GAME-BUILD-PACK.md section 3): every stock entry the rebuild keeps, without its bytes.
 * Also holds the small shared helpers of the rebuild classes (JSON field access, hex, the rdr1 ownership profile).
 * Pure Java: no android.*, no org.json.
 */
public final class GameContent {
    public static final int MAX_ENTRIES_PER_APK = 50_000;
    public static final int MAX_ENTRIES_TOTAL = 100_000;
    public static final int MAX_APKS = 16;
    public static final String REVISION_PATH = "assets/vrmods-hub/revision.json";
    public static final String MANIFEST_PATH = "AndroidManifest.xml";

    /** One kept stock entry. */
    public static final class Entry {
        public final String name; public final int method; public final long crc32, csize, size; public final String rawSha256;
        Entry(String name, int method, long crc32, long csize, long size, String rawSha256) {
            this.name = name; this.method = method; this.crc32 = crc32; this.csize = csize; this.size = size; this.rawSha256 = rawSha256;
        }
    }
    /** One input/output APK: "base" or a split name. */
    public static final class Apk {
        public final String split; public final List<Entry> entries; public final Set<String> drop;
        private final Map<String, Entry> byName = new HashMap<>();
        Apk(String split, List<Entry> entries, Set<String> drop) {
            this.split = split; this.entries = Collections.unmodifiableList(entries); this.drop = Collections.unmodifiableSet(drop);
            for (Entry e : entries) byName.put(e.name, e);
        }
        public Entry entry(String name) { return byName.get(name); }
        public boolean isBase() { return "base".equals(split); }
    }

    public final String packageName; public final long baseVersionCode; public final List<Apk> apks;
    private GameContent(String packageName, long baseVersionCode, List<Apk> apks) {
        this.packageName = packageName; this.baseVersionCode = baseVersionCode; this.apks = Collections.unmodifiableList(apks);
    }
    public Apk apk(String split) { for (Apk a : apks) if (a.split.equals(split)) return a; return null; }
    public Apk base() { return apk("base"); }
    /** The non-base split names, sorted. */
    public List<String> splits() { List<String> r = new ArrayList<>(); for (Apk a : apks) if (!a.isBase()) r.add(a.split); return r; }

    private static final Pattern SPLIT = Pattern.compile("[A-Za-z0-9_]{1,32}");

    /** Parses and validates the canonical bytes. Any problem → {@code game.invalidPack}. */
    public static GameContent parse(byte[] bytes) throws IOException {
        Map<String, Object> root = obj(parseJson(bytes), "game-content");
        keys(root, "apks", "baseVersionCode", "formatVersion", "packageName");
        if (num(root, "formatVersion") != 1) throw fail("game.invalidPack", "game-content formatVersion");
        String pkg = str(root, "packageName");
        long code = num(root, "baseVersionCode");
        List<Object> apkList = arr(root, "apks");
        if (apkList.isEmpty() || apkList.size() > MAX_APKS) throw fail("game.invalidPack", "game-content apks count");
        List<Apk> apks = new ArrayList<>(); String previous = null; int total = 0;
        for (Object item : apkList) {
            Map<String, Object> a = obj(item, "apk");
            keys(a, "drop", "entries", "split");
            String split = str(a, "split");
            if (!"base".equals(split) && !SPLIT.matcher(split).matches()) throw fail("game.invalidPack", "game-content split name " + split);
            if (previous != null && previous.compareTo(split) >= 0) throw fail("game.invalidPack", "game-content apks not sorted/unique");
            previous = split;
            Set<String> drop = new LinkedHashSet<>();
            for (Object d : arr(a, "drop")) {
                if (!(d instanceof String) || !safePath((String) d) || !drop.add((String) d)) throw fail("game.invalidPack", "game-content drop " + d);
            }
            List<Object> list = arr(a, "entries");
            if (list.size() > MAX_ENTRIES_PER_APK || (total += list.size()) > MAX_ENTRIES_TOTAL) throw fail("game.invalidPack", "game-content too many entries");
            List<Entry> entries = new ArrayList<>(); Set<String> names = new HashSet<>();
            for (Object o : list) {
                Map<String, Object> e = obj(o, "entry");
                keys(e, "crc32", "csize", "method", "name", "rawSha256", "size");
                String name = str(e, "name");
                long method = num(e, "method"), csize = num(e, "csize"), size = num(e, "size");
                String crc = str(e, "crc32"), raw = str(e, "rawSha256");
                if (!safePath(name) || name.endsWith("/") || !names.add(name) || drop.contains(name)) throw fail("game.invalidPack", "game-content entry name " + name);
                if (method != 0 && method != 8) throw fail("game.invalidPack", "game-content method " + name);
                if (!crc.matches("[0-9a-f]{8}") || !isHex64(raw)) throw fail("game.invalidPack", "game-content hashes " + name);
                if (csize > 0xFFFFFFFEL || size > 0xFFFFFFFEL || (method == 0 && csize != size)) throw fail("game.invalidPack", "game-content sizes " + name);
                if ("base".equals(split) && (MANIFEST_PATH.equals(name) || REVISION_PATH.equals(name) || ownedPath(name)))
                    throw fail("game.invalidPack", "game-content base lists a mod-owned path " + name);
                entries.add(new Entry(name, (int) method, Long.parseLong(crc, 16), csize, size, raw));
            }
            apks.add(new Apk(split, entries, drop));
        }
        GameContent content = new GameContent(pkg, code, apks);
        if (content.base() == null) throw fail("game.invalidPack", "game-content has no base");
        return content;
    }

    /** Cross-checks against the schema-2 manifest (section 3 "Cross-check" and the splits rule). */
    public void checkAgainst(Map<String, Object> manifest) throws IOException {
        if (!packageName.equals(str(manifest, "packageName")) || baseVersionCode != num(manifest, "baseVersionCode"))
            throw fail("game.invalidPack", "game-content identity");
        List<String> declared = new ArrayList<>();
        for (Object s : arr(manifest, "splits")) declared.add((String) s);
        if (!declared.equals(splits())) throw fail("game.invalidPack", "game-content splits " + splits() + " != manifest " + declared);
        Map<String, Object> engine = obj(manifest.get("engine"), "engine");
        Entry e = base().entry(str(engine, "path"));
        if (e == null || e.method != 0 || e.size != num(engine, "size") || !e.rawSha256.equals(str(engine, "sha256")))
            throw fail("game.invalidPack", "game-content engine entry");
        for (Object o : arr(manifest, "entries")) {
            String path = str(obj(o, "entry"), "path");
            if (base().entry(path) != null || base().drop.contains(path)) throw fail("game.invalidPack", "payload entry overlaps stock content " + path);
        }
    }

    // ---- rdr1 ownership profile (section 2.2) ----
    private static final Set<String> OWNED_LIBS = new HashSet<>(Arrays.asList(
            "lib/arm64-v8a/librdrvr.so", "lib/arm64-v8a/libVkLayer_RDR2_raw_worker28.so", "lib/arm64-v8a/libopenxr_loader.so"));
    /** True for a path the rdr1 payload may add (and which a rebuild therefore skips in an installed base). */
    public static boolean ownedPath(String path) {
        if (!safePath(path)) return false;
        if (OWNED_LIBS.contains(path) || "classes4.dex".equals(path)) return true;
        if (path.startsWith("assets/rdrvr/") && path.length() > "assets/rdrvr/".length() && !path.endsWith("/")) return true;
        return path.matches("assets/licenses/[A-Za-z0-9._-]+\\.txt");
    }
    /** v1 signature files and the stamp file, always skipped (class 2). */
    public static boolean signatureFile(String name) {
        return name.matches("META-INF/[^/]+\\.(SF|RSA|DSA|EC|MF)") || "stamp-cert-sha256".equals(name);
    }
    /** schema-1 safePath: relative, '/'-separated, no '.'/'..' segment, no '\', ':' or control characters. */
    public static boolean safePath(String name) {
        if (name == null || name.isEmpty() || name.length() > 1024 || name.startsWith("/") || name.contains("\\") || name.contains(":")) return false;
        for (int i = 0; i < name.length(); i++) if (name.charAt(i) < 0x20 || name.charAt(i) == 0x7f) return false;
        for (String seg : name.split("/", -1)) if (seg.equals(".") || seg.equals("..")) return false;
        return !name.contains("//");
    }

    // ---- JSON (build/Json) ----
    static Object parseJson(byte[] bytes) throws IOException {
        try { return Json.parseCanonical(bytes); }
        catch (IOException | RuntimeException e) { throw fail("game.invalidPack", "json: " + e.getMessage()); }
    }
    /** Canonical bytes (section 2.1). */
    static byte[] canonicalJson(Object value) { return Json.canonical(value); }
    @SuppressWarnings("unchecked")
    static Map<String, Object> obj(Object o, String what) throws IOException {
        if (!(o instanceof Map)) throw fail("game.invalidPack", what + " is not an object");
        return (Map<String, Object>) o;
    }
    @SuppressWarnings("unchecked")
    static List<Object> arr(Map<String, Object> m, String key) throws IOException {
        Object o = m.get(key);
        if (!(o instanceof List)) throw fail("game.invalidPack", key + " is not an array");
        return (List<Object>) o;
    }
    static String str(Map<String, Object> m, String key) throws IOException {
        Object o = m.get(key);
        if (!(o instanceof String)) throw fail("game.invalidPack", key + " is not a string");
        return (String) o;
    }
    static long num(Map<String, Object> m, String key) throws IOException {
        Object o = m.get(key);
        if (!(o instanceof Long || o instanceof Integer || o instanceof Short || o instanceof Byte || o instanceof java.math.BigInteger))
            throw fail("game.invalidPack", key + " is not an integer");
        if (o instanceof java.math.BigInteger && ((java.math.BigInteger) o).bitLength() > 53) throw fail("game.invalidPack", key + " out of range");
        long v = ((Number) o).longValue();
        if (v < 0 || v > 9007199254740991L) throw fail("game.invalidPack", key + " out of range");
        return v;
    }
    static boolean has(Map<String, Object> m, String key) { return m.containsKey(key); }
    /** Exactly these keys (optional ones may be absent). Unknown keys → invalidPack. */
    static void keys(Map<String, Object> m, String... allowed) throws IOException {
        Set<String> ok = new HashSet<>(Arrays.asList(allowed));
        for (String k : m.keySet()) if (!ok.contains(k)) throw fail("game.invalidPack", "unknown field " + k);
    }

    // ---- misc ----
    static boolean isHex64(String s) { return s != null && s.length() == 64 && s.matches("[0-9a-f]{64}"); }
    public static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
        return sb.toString();
    }
    public static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    public static String sha256(byte[] bytes) { return hex(sha256().digest(bytes)); }
    public static String sha256(InputStream in, long max) throws IOException {
        MessageDigest md = sha256(); byte[] buf = new byte[1 << 16]; long n = 0; int r;
        while ((r = in.read(buf)) > 0) { if ((n += r) > max) throw new IOException("too large"); md.update(buf, 0, r); }
        return hex(md.digest());
    }
    /**
     * A message-key error: {@code getMessage()} is exactly the key (e.g. {@code game.contentMismatch}), like the schema-1
     * {@code personal.*} errors; the technical detail is kept in the cause for logs and the PC harness.
     */
    public static IOException fail(String key, String detail) {
        return new IOException(key, detail == null ? null : new IOException(detail));
    }
    /** "key: detail" for logs. */
    public static String describe(Throwable t) {
        if (t == null) return "";
        String s = String.valueOf(t.getMessage());
        return t.getCause() != null && t.getCause().getMessage() != null ? s + ": " + t.getCause().getMessage() : s;
    }
}
