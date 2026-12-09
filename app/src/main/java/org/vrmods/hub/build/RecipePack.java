package org.vrmods.hub.build;

import java.io.Closeable;
import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Reader and strict validator for a signed schema-2 game-build pack ({@code .vrmod}), docs/GAME-BUILD-PACK.md
 * sections 1, 2, 3 (light cross-checks) and 6 (asset names). Pure Java: no android.*, no org.json.
 *
 * <p>Validator order in {@link #open}: (1) member limits and names, (2) RSA-SHA256 signature over the raw
 * manifest bytes with the pinned key {@code keyId}, (3) duplicate-free canonical parse, then the
 * {@code minHubVersionCode} gate, (4) strict fields, source references, build.json agreement and
 * game-content cross-checks, (5) identity against the catalog target and the installed revision.
 * Step (6), the per-file hash and size check, runs while a consumer reads through
 * {@link #open(FileRef)} / {@link #read(FileRef, int)}.</p>
 *
 * <p>Every failure is a {@link Failure} whose message is a frozen {@code game.*} key (section 12).</p>
 */
public final class RecipePack implements Closeable {
    public static final String KIND = "game-build";
    public static final String MOD_ID = "rdr1";
    public static final String PACKAGE = "com.rockstargames.rdr";
    public static final String ABI = "arm64-v8a";
    public static final String MANIFEST = "manifest.json";
    public static final String SIGNATURE = "manifest.sig";
    public static final String BUILD_JSON = "assets/rdrvr/build.json";
    public static final String REVISION_JSON = "assets/vrmods-hub/revision.json";
    /** Saves the Hub adds to a base it builds (flow c1, section 14); never a payload entry. */
    public static final String HUB_RESERVED = "assets/rdrvr/save-import/";
    /** build.json feature: the mod imports {@code assets/rdrvr/save-import/*} from its own APK at the first start (section 14). */
    public static final String FEATURE_APK_SAVE_IMPORT = "apk-save-import-1";
    /** build.json feature: the mod writes {@code Documents/RDR1VR/saves} at every start (section 14). */
    public static final String FEATURE_DOCUMENTS_SAVES = "documents-saves-1";
    private static final Pattern FEATURE = Pattern.compile("[a-z0-9-]{1,40}");
    public static final int MAX_MEMBERS = 128;
    public static final long MAX_TOTAL = 256L * 1024 * 1024;
    public static final int MAX_MANIFEST = 128 * 1024;
    public static final int MAX_SIGNATURE = 8192;
    public static final long MAX_ENTRY = 256L * 1024 * 1024;
    public static final int MAX_GAME_CONTENT = 4 * 1024 * 1024;
    public static final int MAX_FILL = 4 * 1024 * 1024;
    public static final int MAX_ANDROID_MANIFEST = 1024 * 1024;
    public static final int MAX_DELTA = 1024 * 1024;
    public static final long MAX_ZIP32 = 0xFFFFFFFEL;

    public static final Pattern HEX64 = Pattern.compile("[0-9a-f]{64}");
    public static final Pattern VERSION = Pattern.compile("[0-9][A-Za-z0-9._-]{0,63}");
    public static final Pattern VARIANT = Pattern.compile("variant-[0-9]{1,3}");
    public static final Pattern SPLIT = Pattern.compile("[A-Za-z0-9_]{1,32}");
    public static final Pattern KEY_ID = Pattern.compile("[A-Za-z0-9._-]{1,80}");
    private static final Pattern FILE_NAME = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern CRC32 = Pattern.compile("[0-9a-f]{8}");
    private static final Pattern LICENSE = Pattern.compile("assets/licenses/[A-Za-z0-9._-]{1,64}\\.txt");
    private static final Pattern SIGNATURE_FILE = Pattern.compile("META-INF/[^/]+\\.(SF|RSA|DSA|EC|MF)");
    private static final List<String> OWNED_FIXED = Collections.unmodifiableList(Arrays.asList(
            "lib/arm64-v8a/librdrvr.so", "lib/arm64-v8a/libVkLayer_RDR2_raw_worker28.so", "lib/arm64-v8a/libopenxr_loader.so", "classes4.dex"));

    private static final List<String> TOP_REQUIRED = Arrays.asList("abi", "baseVersionCode", "buildId", "engine", "engineVariant", "entries",
            "gameContent", "kind", "manifest", "minHubVersionCode", "modId", "packageName", "schemaVersion", "splits", "stockSignerSha256", "version");
    private static final List<String> SIGNED_FIELDS = Arrays.asList("keyId", "sequence");

    // ------------------------------------------------------------------ public types

    /** Resolves a pinned authority public key by id; returns null for an unknown id. */
    public interface Trust { PublicKey key(String keyId); }

    /** A validation failure. {@link #getMessage()} and {@link #key} are the message key; {@link #detail} is English, for logs only. */
    public static final class Failure extends IOException {
        public final String key;
        public final String detail;
        public Failure(String key, String detail) { super(key); this.key = key; this.detail = detail; }
        @Override public String toString() { return "RecipePack.Failure[" + key + ": " + detail + "]"; }
    }

    /** What the device expects: the catalog {@code gameBuild} target, the Hub version and the installed revision. */
    public static final class Expect {
        public long hubVersionCode;
        public String packageName = PACKAGE;
        public long baseVersionCode;
        public String engineVariant;
        public String enginePath;
        public String engineSha256;
        public long engineSize;
        /** Target split set; null skips the comparison. */
        public List<String> splits;
        /** {@code sequence} from the installed rdr1 revision.json; 0 when the installed base has none (kit build). */
        public long installedSequence;
        public String installedBuildId = "";
        /** Version parsed from the release asset name; empty skips the comparison. */
        public String assetVersion = "";

        /** Fills the target fields from a parsed catalog {@code gameBuild.targets[i]} object (section 7). */
        public static Expect fromTarget(Map<String, Object> target, long hubVersionCode) throws Failure {
            try {
                Expect e = new Expect();
                e.hubVersionCode = hubVersionCode;
                e.packageName = Json.string(target, "packageName");
                e.engineVariant = Json.string(target, "engineVariant");
                e.baseVersionCode = Json.integer(target, "baseVersionCode");
                e.enginePath = Json.string(target, "enginePath");
                e.engineSize = Json.integer(target, "engineSize");
                e.engineSha256 = Json.string(target, "engineSha256");
                List<String> splits = new ArrayList<>();
                for (Object split : Json.array(target, "splits")) splits.add(Json.asString(split));
                e.splits = splits;
                return e;
            } catch (Json.JsonException error) {
                throw new Failure("game.invalidPack", "catalog target: " + error.getMessage());
            }
        }
    }

    /** A referenced pack member with its expected uncompressed hash and size. */
    public static final class FileRef {
        public final String source, sha256; public final long size;
        FileRef(String source, String sha256, long size) { this.source = source; this.sha256 = sha256; this.size = size; }
    }

    public static final class Delta {
        public final String fromSha256; public final FileRef file;
        Delta(String fromSha256, FileRef file) { this.fromSha256 = fromSha256; this.file = file; }
    }

    public static final class Entry {
        public final String path, sha256, method;
        public final long size;
        /** The bytes stored in the pack: final bytes, or the holed bytes when {@link #fill} is present. */
        public final FileRef source;
        /** Null when the source bytes are the final bytes. */
        public final FileRef fill;
        Entry(String path, String sha256, long size, String method, FileRef source, FileRef fill) {
            this.path = path; this.sha256 = sha256; this.size = size; this.method = method; this.source = source; this.fill = fill;
        }
        public boolean stored() { return "stored".equals(method); }
    }

    /** The validated manifest. Lists are unmodifiable and in manifest order. */
    public static final class Manifest {
        public byte[] raw;
        public Map<String, Object> json;
        public String keyId = "";
        public long sequence;
        public String version, buildId, packageName, abi, engineVariant;
        public long minHubVersionCode, baseVersionCode;
        public String enginePath, engineSha256;
        public long engineSize;
        public List<String> stockSignerSha256, splits;
        public FileRef gameContent;
        public String manifestSha256;
        public long manifestSize;
        public List<String> acceptInstalled;
        public List<Delta> deltas;
        public List<Entry> entries;
        /** build.json {@code features} (optional, sorted as given); empty for older kits. */
        public List<String> features = Collections.emptyList();
        /** The payload's mod imports saves the Hub packs into the base ({@link #FEATURE_APK_SAVE_IMPORT}). */
        public boolean saveImport;

        /** Every member path referenced by a {@code source} field, in field order. */
        public List<String> sources() {
            List<String> all = new ArrayList<>();
            all.add(gameContent.source);
            for (Delta d : deltas) all.add(d.file.source);
            for (Entry e : entries) { all.add(e.source.source); if (e.fill != null) all.add(e.fill.source); }
            return all;
        }
        public Entry entry(String path) { for (Entry e : entries) if (e.path.equals(path)) return e; return null; }
        public Delta delta(String fromSha256) { for (Delta d : deltas) if (d.fromSha256.equals(fromSha256)) return d; return null; }
    }

    // ------------------------------------------------------------------ instance

    private final ZipFile zip;
    private final Manifest manifest;
    private final byte[] signature;

    private RecipePack(ZipFile zip, Manifest manifest, byte[] signature) { this.zip = zip; this.manifest = manifest; this.signature = signature; }

    public Manifest manifest() { return manifest; }
    public byte[] rawManifest() { return manifest.raw.clone(); }
    public byte[] signature() { return signature.clone(); }

    /**
     * Opens and validates a pack (steps 1-5). {@code expect} may be null on the PC (identity skipped).
     * On success the caller owns the returned pack and must close it.
     */
    public static RecipePack open(File file, Trust trust, Expect expect) throws IOException {
        ZipFile zip;
        try { zip = new ZipFile(file); } catch (IOException error) { throw new Failure("game.invalidPack", "not a ZIP: " + error.getMessage()); }
        boolean ok = false;
        try {
            // 1. members
            Map<String, ZipEntry> members = members(zip);
            // 2. signature over the raw bytes
            byte[] raw = readMember(zip, members.get(MANIFEST), MAX_MANIFEST);
            byte[] sig = readMember(zip, members.get(SIGNATURE), MAX_SIGNATURE);
            String keyId = scanKeyId(raw);
            PublicKey key = keyId == null || trust == null ? null : trust.key(keyId);
            if (key == null) throw new Failure("game.untrustedPack", "unknown authority " + keyId);
            if (!verifySignature(key, raw, sig)) throw new Failure("game.untrustedPack", "bad signature");
            // 3 + 4. canonical parse, hub gate, strict fields
            Manifest m = validate(raw, true, expect == null ? Long.MAX_VALUE : expect.hubVersionCode);
            if (!keyId.equals(m.keyId)) throw new Failure("game.untrustedPack", "keyId mismatch");
            // 4. references: every files/* exactly once, sizes match the declared sizes
            Set<String> fileMembers = new HashSet<>();
            for (String name : members.keySet()) if (name.startsWith("files/")) fileMembers.add(name);
            Set<String> referenced = new HashSet<>();
            for (String source : m.sources()) if (!referenced.add(source)) throw new Failure("game.invalidPack", "source referenced twice " + source);
            if (!referenced.equals(fileMembers)) throw new Failure("game.invalidPack", "unreferenced or missing files/* member");
            for (FileRef ref : refs(m)) if (members.get(ref.source).getSize() != ref.size) throw new Failure("game.invalidPack", "size mismatch " + ref.source);
            RecipePack pack = new RecipePack(zip, m, sig);
            pack.checkBuildJson();
            pack.checkGameContent();
            // 5. identity
            if (expect != null) checkIdentity(m, expect);
            ok = true;
            return pack;
        } catch (Failure failure) {
            throw failure;
        } catch (IOException | RuntimeException error) {
            throw new Failure("game.invalidPack", error.getClass().getSimpleName() + ": " + error.getMessage());
        } finally {
            if (!ok) try { zip.close(); } catch (IOException ignored) { }
        }
    }

    @Override public void close() throws IOException { zip.close(); }

    /** Step 6: a stream of the member that fails with {@code game.invalidPack} on a size or hash mismatch at EOF. */
    public InputStream open(FileRef ref) throws IOException {
        ZipEntry entry = zip.getEntry(ref.source);
        if (entry == null) throw new Failure("game.invalidPack", "missing " + ref.source);
        try { return new VerifyingStream(zip.getInputStream(entry), ref); }
        catch (IOException | RuntimeException error) { throw new Failure("game.invalidPack", "open " + ref.source + ": " + error.getMessage()); }
    }

    /** Step 6 for small members: fully read and verified bytes. */
    public byte[] read(FileRef ref, int max) throws IOException {
        if (ref.size > max) throw new Failure("game.invalidPack", "too large " + ref.source);
        byte[] out = new byte[(int) ref.size];
        try (InputStream in = open(ref)) {
            int done = 0;
            while (done < out.length) { int n = in.read(out, done, out.length - done); if (n < 0) break; done += n; }
            if (in.read() != -1 || done != out.length) throw new Failure("game.invalidPack", "size mismatch " + ref.source);
        }
        return out;
    }

    /** Verified bytes of {@code files/game-content.json} (canonical JSON). */
    public byte[] gameContentBytes() throws IOException { return read(manifest.gameContent, MAX_GAME_CONTENT); }

    // ------------------------------------------------------------------ step 1

    private static Map<String, ZipEntry> members(ZipFile zip) throws Failure {
        Map<String, ZipEntry> members = new HashMap<>();
        Enumeration<? extends ZipEntry> all = zip.entries();
        long total = 0;
        int count = 0;
        while (all.hasMoreElements()) {
            ZipEntry e = all.nextElement();
            String name = e.getName();
            if (++count > MAX_MEMBERS) throw new Failure("game.invalidPack", "too many members");
            if (e.isDirectory() || (e.getMethod() != ZipEntry.STORED && e.getMethod() != ZipEntry.DEFLATED)) throw new Failure("game.invalidPack", "bad member " + name);
            if (!(MANIFEST.equals(name) || SIGNATURE.equals(name) || validSource(name))) throw new Failure("game.invalidPack", "unexpected member " + name);
            if (members.put(name, e) != null) throw new Failure("game.invalidPack", "duplicate member " + name);
            long size = e.getSize(), csize = e.getCompressedSize();
            if (size < 0 || csize < 0 || size > MAX_ZIP32 || csize > MAX_ZIP32 || (total += size) > MAX_TOTAL) throw new Failure("game.invalidPack", "member size " + name);
        }
        if (!members.containsKey(MANIFEST) || !members.containsKey(SIGNATURE)) throw new Failure("game.invalidPack", "manifest or signature missing");
        return members;
    }

    private static byte[] readMember(ZipFile zip, ZipEntry entry, int max) throws Failure {
        if (entry.getSize() > max) throw new Failure("game.invalidPack", "too large " + entry.getName());
        try (InputStream in = zip.getInputStream(entry)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) { if (out.size() + n > max) throw new Failure("game.invalidPack", "too large " + entry.getName()); out.write(buffer, 0, n); }
            if (out.size() != entry.getSize()) throw new Failure("game.invalidPack", "size mismatch " + entry.getName());
            return out.toByteArray();
        } catch (Failure f) {
            throw f;
        } catch (IOException error) {
            throw new Failure("game.invalidPack", "read " + entry.getName() + ": " + error.getMessage());
        }
    }

    // ------------------------------------------------------------------ step 2

    /** Locates the keyId value before parsing; the parsed keyId must equal it afterwards. */
    static String scanKeyId(byte[] raw) {
        String text = new String(raw, StandardCharsets.ISO_8859_1);
        String marker = "\"keyId\":\"";
        int at = text.indexOf(marker);
        if (at < 0) return null;
        int start = at + marker.length(), end = text.indexOf('"', start);
        if (end < 0) return null;
        String id = text.substring(start, end);
        return KEY_ID.matcher(id).matches() ? id : null;
    }

    public static boolean verifySignature(PublicKey key, byte[] data, byte[] signature) {
        try {
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(key);
            verifier.update(data);
            return verifier.verify(signature);
        } catch (GeneralSecurityException error) {
            return false;
        }
    }

    // ------------------------------------------------------------------ steps 3 + 4 (no file access)

    /**
     * Canonical parse plus strict field validation of section 2.2. {@code signed=false} validates a kit recipe
     * manifest (no {@code keyId}/{@code sequence}). A pack whose {@code minHubVersionCode} exceeds
     * {@code hubVersionCode} fails with {@code game.hubTooOld} before the remaining field checks, so a newer
     * schema is reported as "update the Hub" rather than as an invalid pack.
     */
    public static Manifest validate(byte[] raw, boolean signed, long hubVersionCode) throws Failure {
        Map<String, Object> json;
        try {
            json = Json.asObject(Json.parseCanonical(raw));
        } catch (Json.JsonException error) {
            throw new Failure("game.invalidPack", "manifest: " + error.getMessage());
        }
        Object minHub = json.get("minHubVersionCode");
        if (minHub instanceof Long && (Long) minHub > hubVersionCode) throw new Failure("game.hubTooOld", "needs Hub " + minHub);
        try {
            return fields(raw, json, signed);
        } catch (Json.JsonException error) {
            throw new Failure("game.invalidPack", "manifest: " + error.getMessage());
        }
    }

    private static Manifest fields(byte[] raw, Map<String, Object> json, boolean signed) throws Json.JsonException, Failure {
        List<String> required = new ArrayList<>(TOP_REQUIRED);
        if (signed) required.addAll(SIGNED_FIELDS);
        Json.requireKeys(json, required, null);
        Manifest m = new Manifest();
        m.raw = raw.clone();
        m.json = json;
        if (Json.integer(json, "schemaVersion") != 2) bad("schemaVersion");
        if (!KIND.equals(Json.string(json, "kind"))) bad("kind");
        if (!MOD_ID.equals(Json.string(json, "modId"))) bad("modId");
        if (signed) {
            m.keyId = Json.string(json, "keyId");
            if (!KEY_ID.matcher(m.keyId).matches()) bad("keyId");
            m.sequence = Json.integer(json, "sequence");
            if (m.sequence < 1) bad("sequence");
        }
        m.version = Json.string(json, "version");
        if (!VERSION.matcher(m.version).matches()) bad("version");
        m.buildId = hex(json, "buildId");
        m.minHubVersionCode = Json.integer(json, "minHubVersionCode");
        if (m.minHubVersionCode < 1) bad("minHubVersionCode");
        m.packageName = Json.string(json, "packageName");
        if (!PACKAGE.equals(m.packageName)) bad("packageName");
        m.baseVersionCode = Json.integer(json, "baseVersionCode");
        if (m.baseVersionCode < 1) bad("baseVersionCode");
        m.abi = Json.string(json, "abi");
        if (!ABI.equals(m.abi)) bad("abi");
        m.engineVariant = Json.string(json, "engineVariant");
        if (!VARIANT.matcher(m.engineVariant).matches()) bad("engineVariant");

        Map<String, Object> engine = Json.object(json, "engine");
        Json.requireKeys(engine, Arrays.asList("path", "sha256", "size"), null);
        m.enginePath = Json.string(engine, "path");
        if (!safePath(m.enginePath)) bad("engine.path");
        m.engineSha256 = hex(engine, "sha256");
        m.engineSize = Json.integer(engine, "size");
        if (m.engineSize < 1 || m.engineSize > MAX_ZIP32) bad("engine.size");

        List<Object> signers = Json.array(json, "stockSignerSha256");
        if (signers.isEmpty() || signers.size() > 4) bad("stockSignerSha256");
        Set<String> signerSet = new LinkedHashSet<>();
        for (Object s : signers) { String v = Json.asString(s); if (!HEX64.matcher(v).matches() || !signerSet.add(v)) bad("stockSignerSha256"); }
        m.stockSignerSha256 = Collections.unmodifiableList(new ArrayList<>(signerSet));

        List<Object> splitList = Json.array(json, "splits");
        if (splitList.size() > 15) bad("splits");
        List<String> splits = new ArrayList<>();
        for (Object s : splitList) {
            String v = Json.asString(s);
            if (!SPLIT.matcher(v).matches() || "base".equals(v) || (!splits.isEmpty() && splits.get(splits.size() - 1).compareTo(v) >= 0)) bad("splits");
            splits.add(v);
        }
        m.splits = Collections.unmodifiableList(splits);

        m.gameContent = fileRef(Json.object(json, "gameContent"), "gameContent", MAX_GAME_CONTENT);

        Map<String, Object> man = Json.object(json, "manifest");
        Json.requireKeys(man, Arrays.asList("acceptInstalled", "deltas", "sha256", "size"), null);
        m.manifestSha256 = hex(man, "sha256");
        m.manifestSize = Json.integer(man, "size");
        if (m.manifestSize < 1 || m.manifestSize > MAX_ANDROID_MANIFEST) bad("manifest.size");
        List<Object> accept = Json.array(man, "acceptInstalled");
        if (accept.size() > 16) bad("manifest.acceptInstalled");
        List<String> acceptList = new ArrayList<>();
        for (Object a : accept) {
            String v = Json.asString(a);
            if (!HEX64.matcher(v).matches() || (!acceptList.isEmpty() && acceptList.get(acceptList.size() - 1).compareTo(v) >= 0)) bad("manifest.acceptInstalled");
            acceptList.add(v);
        }
        m.acceptInstalled = Collections.unmodifiableList(acceptList);
        List<Object> deltaList = Json.array(man, "deltas");
        if (deltaList.size() > 16) bad("manifest.deltas");
        List<Delta> deltas = new ArrayList<>();
        for (Object d : deltaList) {
            Map<String, Object> row = Json.asObject(d);
            Json.requireKeys(row, Arrays.asList("fromSha256", "sha256", "size", "source"), null);
            String from = hex(row, "fromSha256");
            if (!deltas.isEmpty() && deltas.get(deltas.size() - 1).fromSha256.compareTo(from) >= 0) bad("manifest.deltas order");
            Map<String, Object> refOnly = Json.map("sha256", row.get("sha256"), "size", row.get("size"), "source", row.get("source"));
            deltas.add(new Delta(from, fileRef(refOnly, "delta", MAX_DELTA)));
        }
        m.deltas = Collections.unmodifiableList(deltas);

        List<Object> entryList = Json.array(json, "entries");
        if (entryList.isEmpty() || entryList.size() > 64) bad("entries");
        List<Entry> entries = new ArrayList<>();
        Set<String> paths = new HashSet<>();
        for (Object item : entryList) {
            Map<String, Object> row = Json.asObject(item);
            boolean filled = row.containsKey("fill") || row.containsKey("sourceSha256");
            Json.requireKeys(row, filled ? Arrays.asList("fill", "method", "path", "sha256", "size", "source", "sourceSha256")
                    : Arrays.asList("method", "path", "sha256", "size", "source"), null);
            String path = Json.string(row, "path");
            if (!ownedPath(path) || hubReserved(path) || !paths.add(path)) bad("entry path " + path);
            String sha = hex(row, "sha256");
            long size = Json.integer(row, "size");
            if (size < 1 || size > MAX_ENTRY) bad("entry size " + path);
            String method = Json.string(row, "method");
            if (!method.equals(path.endsWith(".so") ? "stored" : "deflated")) bad("entry method " + path);
            String source = Json.string(row, "source");
            if (!validSource(source)) bad("entry source " + path);
            FileRef src = new FileRef(source, filled ? hex(row, "sourceSha256") : sha, size);
            FileRef fill = filled ? fileRef(Json.object(row, "fill"), "fill", MAX_FILL) : null;
            entries.add(new Entry(path, sha, size, method, src, fill));
        }
        m.entries = Collections.unmodifiableList(entries);
        if (m.entry(BUILD_JSON) == null) bad("entries: " + BUILD_JSON + " missing");
        return m;
    }

    private static FileRef fileRef(Map<String, Object> row, String what, long max) throws Json.JsonException, Failure {
        Json.requireKeys(row, Arrays.asList("sha256", "size", "source"), null);
        String source = Json.string(row, "source");
        if (!validSource(source)) bad(what + ".source");
        long size = Json.integer(row, "size");
        if (size < 1 || size > max) bad(what + ".size");
        return new FileRef(source, hex(row, "sha256"), size);
    }

    private static String hex(Map<String, Object> row, String key) throws Json.JsonException, Failure {
        String v = Json.string(row, key);
        if (!HEX64.matcher(v).matches()) bad(key);
        return v;
    }

    private static void bad(String what) throws Failure { throw new Failure("game.invalidPack", "field " + what); }

    private static List<FileRef> refs(Manifest m) {
        List<FileRef> refs = new ArrayList<>();
        refs.add(m.gameContent);
        for (Delta d : m.deltas) refs.add(d.file);
        for (Entry e : m.entries) { refs.add(e.source); if (e.fill != null) refs.add(e.fill); }
        return refs;
    }

    // ------------------------------------------------------------------ step 4: build.json + game-content

    private void checkBuildJson() throws IOException {
        Entry entry = manifest.entry(BUILD_JSON);
        if (entry.fill != null || entry.size > 65536) throw new Failure("game.invalidPack", "build.json shape");
        Map<String, Object> info;
        try { info = Json.asObject(Json.parse(read(entry.source, 65536))); }
        catch (Json.JsonException error) { throw new Failure("game.invalidPack", "build.json: " + error.getMessage()); }
        Object versionCode = info.get("versionCode");
        String engineSha = info.get("engineSha256") instanceof String ? ((String) info.get("engineSha256")).toLowerCase(java.util.Locale.ROOT) : "";
        if (!manifest.packageName.equals(info.get("package")) || versionCode == null || !String.valueOf(manifest.baseVersionCode).equals(String.valueOf(versionCode))
                || !manifest.version.equals(info.get("modVersion")) || !manifest.buildId.equals(info.get("buildId")) || !manifest.engineSha256.equals(engineSha))
            throw new Failure("game.invalidPack", "build.json disagrees with the manifest");
        manifest.features = features(info.get("features"));
        manifest.saveImport = manifest.features.contains(FEATURE_APK_SAVE_IMPORT);
    }

    /** build.json {@code features}: absent, or an array of at most 16 distinct {@code [a-z0-9-]{1,40}} strings. */
    static List<String> features(Object value) throws Failure {
        if (value == null) return Collections.emptyList();
        if (!(value instanceof List)) throw new Failure("game.invalidPack", "build.json features");
        List<?> list = (List<?>) value;
        if (list.size() > 16) throw new Failure("game.invalidPack", "build.json features");
        List<String> out = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof String) || !FEATURE.matcher((String) o).matches() || out.contains(o)) throw new Failure("game.invalidPack", "build.json features");
            out.add((String) o);
        }
        return Collections.unmodifiableList(out);
    }

    /** Light section-3 checks: structure, split set, engine cross-check, payload paths never listed. */
    private void checkGameContent() throws IOException {
        Map<String, Object> gc;
        try { gc = Json.asObject(Json.parseCanonical(gameContentBytes())); }
        catch (Json.JsonException error) { throw new Failure("game.invalidPack", "game-content: " + error.getMessage()); }
        try {
            checkGameContent(gc, manifest);
        } catch (Json.JsonException error) {
            throw new Failure("game.invalidPack", "game-content: " + error.getMessage());
        }
    }

    /** Validates a parsed game-content.json against a manifest (also usable by the PC tooling). */
    public static void checkGameContent(Map<String, Object> gc, Manifest m) throws Json.JsonException, Failure {
        Json.requireKeys(gc, Arrays.asList("apks", "baseVersionCode", "formatVersion", "packageName"), null);
        if (Json.integer(gc, "formatVersion") != 1 || !m.packageName.equals(Json.string(gc, "packageName")) || Json.integer(gc, "baseVersionCode") != m.baseVersionCode)
            throw new Failure("game.invalidPack", "game-content identity");
        List<Object> apks = Json.array(gc, "apks");
        if (apks.isEmpty() || apks.size() > 16) throw new Failure("game.invalidPack", "game-content apks count");
        Set<String> listed = new HashSet<>();
        List<String> splits = new ArrayList<>();
        long total = 0;
        boolean engineOk = false;
        for (int i = 0; i < apks.size(); i++) {
            Map<String, Object> apk = Json.asObject(apks.get(i));
            Json.requireKeys(apk, Arrays.asList("drop", "entries", "split"), null);
            String split = Json.string(apk, "split");
            if (i == 0 ? !"base".equals(split) : (!SPLIT.matcher(split).matches() || "base".equals(split) || (!splits.isEmpty() && splits.get(splits.size() - 1).compareTo(split) >= 0)))
                throw new Failure("game.invalidPack", "game-content split order");
            if (i > 0) splits.add(split);
            boolean base = i == 0;
            Set<String> names = new HashSet<>();
            for (Object d : Json.array(apk, "drop")) {
                String name = Json.asString(d);
                if (!safePath(name) || !names.add(name) || !(SIGNATURE_FILE.matcher(name).matches() || "stamp-cert-sha256".equals(name))) throw new Failure("game.invalidPack", "game-content drop " + name);
                if (base) listed.add(name);
            }
            List<Object> entries = Json.array(apk, "entries");
            if (entries.size() > 50000 || (total += entries.size()) > 100000) throw new Failure("game.invalidPack", "game-content too many entries");
            for (Object item : entries) {
                Map<String, Object> e = Json.asObject(item);
                Json.requireKeys(e, Arrays.asList("crc32", "csize", "method", "name", "rawSha256", "size"), null);
                String name = Json.string(e, "name");
                long method = Json.integer(e, "method"), csize = Json.integer(e, "csize"), size = Json.integer(e, "size");
                String raw = Json.string(e, "rawSha256");
                if (!safePath(name) || !names.add(name) || (method != 0 && method != 8) || !CRC32.matcher(Json.string(e, "crc32")).matches()
                        || !HEX64.matcher(raw).matches() || csize > MAX_ZIP32 || size > MAX_ZIP32 || (method == 0 && csize != size))
                    throw new Failure("game.invalidPack", "game-content entry " + name);
                if (base && "AndroidManifest.xml".equals(name)) throw new Failure("game.invalidPack", "game-content lists the base manifest");
                if (base && (ownedPath(name) || REVISION_JSON.equals(name))) throw new Failure("game.invalidPack", "game-content keeps a payload path " + name);
                if (base && name.equals(m.enginePath)) engineOk = method == 0 && size == m.engineSize && raw.equals(m.engineSha256);
                if (base) listed.add(name);
            }
        }
        if (!splits.equals(m.splits)) throw new Failure("game.invalidPack", "game-content split set differs from manifest splits");
        if (!engineOk) throw new Failure("game.invalidPack", "game-content engine cross-check");
        for (Entry e : m.entries) if (listed.contains(e.path)) throw new Failure("game.invalidPack", "payload path listed in game-content " + e.path);
    }

    // ------------------------------------------------------------------ step 5

    public static void checkIdentity(Manifest m, Expect e) throws Failure {
        if (m.minHubVersionCode > e.hubVersionCode) throw new Failure("game.hubTooOld", "needs Hub " + m.minHubVersionCode);
        if (!m.packageName.equals(e.packageName) || m.baseVersionCode != e.baseVersionCode || !m.engineVariant.equals(e.engineVariant)
                || !m.enginePath.equals(e.enginePath) || !m.engineSha256.equals(e.engineSha256) || m.engineSize != e.engineSize)
            throw new Failure("game.invalidPack", "pack target differs from the catalog target");
        if (e.splits != null && !new ArrayList<>(new java.util.TreeSet<>(e.splits)).equals(m.splits))
            throw new Failure("game.invalidPack", "pack split set differs from the catalog target");
        if (e.assetVersion != null && !e.assetVersion.isEmpty() && !e.assetVersion.equals(m.version))
            throw new Failure("game.invalidPack", "asset name version differs from the manifest version");
        if (e.installedSequence > 0) {
            if (m.sequence == e.installedSequence && m.buildId.equals(e.installedBuildId)) throw new Failure("game.alreadyInstalled", "same sequence and build");
            if (m.sequence <= e.installedSequence) throw new Failure("game.rollback", "sequence " + m.sequence + " <= installed " + e.installedSequence);
        }
    }

    // ------------------------------------------------------------------ shared rules

    /** Schema-1 safePath: relative, '/'-separated, no '.'/'..' segment, no '\', ':' or control characters. */
    public static boolean safePath(String name) {
        if (name == null || name.isEmpty() || name.length() > 511 || name.startsWith("/") || name.contains("\\") || name.contains(":")) return false;
        for (int i = 0; i < name.length(); i++) if (name.charAt(i) < 0x20 || name.charAt(i) == 0x7f) return false;
        for (String part : name.split("/", -1)) if (part.isEmpty() || part.equals(".") || part.equals("..")) return false;
        return true;
    }

    /** A pack member name {@code files/<name>}. */
    public static boolean validSource(String name) {
        if (name == null || !name.startsWith("files/")) return false;
        String rest = name.substring(6);
        return FILE_NAME.matcher(rest).matches() && !rest.equals(".") && !rest.equals("..");
    }

    /** True for the rdr1 payload paths a schema-2 entry may add (section 2.2 entry rules). */
    public static boolean ownedPath(String path) {
        if (!safePath(path)) return false;
        if (OWNED_FIXED.contains(path)) return true;
        if (path.startsWith("assets/rdrvr/") && path.length() > "assets/rdrvr/".length()) return true;
        return LICENSE.matcher(path).matches();
    }

    /** True for {@link #HUB_RESERVED} paths: the Hub adds them (saves for flow c1), a payload entry may never use them. */
    public static boolean hubReserved(String path) { return path != null && path.startsWith(HUB_RESERVED); }

    /** {@code VRMods-rdr1-<version>-<packageName>-<engineVariant>.vrmod} (section 6). */
    public static String assetName(String version, String packageName, String engineVariant) {
        return "VRMods-" + MOD_ID + "-" + version + "-" + packageName + "-" + engineVariant + ".vrmod";
    }

    /** The version encoded in an RDR asset name for this package and variant, or null when the name does not match. */
    public static String assetVersion(String name, String packageName, String engineVariant) {
        String prefix = "VRMods-" + MOD_ID + "-", suffix = "-" + packageName + "-" + engineVariant + ".vrmod";
        if (name == null || packageName == null || engineVariant == null || packageName.isEmpty() || engineVariant.isEmpty()) return null;
        if (!name.startsWith(prefix) || !name.endsWith(suffix) || name.length() <= prefix.length() + suffix.length()) return null;
        String version = name.substring(prefix.length(), name.length() - suffix.length());
        return VERSION.matcher(version).matches() ? version : null;
    }

    public static String sha256Hex(byte[] bytes) {
        try { return toHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (GeneralSecurityException error) { throw new IllegalStateException(error); }
    }

    public static String toHex(byte[] bytes) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) { out[i * 2] = digits[(bytes[i] >> 4) & 15]; out[i * 2 + 1] = digits[bytes[i] & 15]; }
        return new String(out);
    }

    // ------------------------------------------------------------------ step 6 stream

    private static final class VerifyingStream extends FilterInputStream {
        private final FileRef ref;
        private final MessageDigest sha;
        private long count;
        private boolean checked;
        VerifyingStream(InputStream in, FileRef ref) throws IOException {
            super(in);
            this.ref = ref;
            try { sha = MessageDigest.getInstance("SHA-256"); } catch (GeneralSecurityException error) { throw new IOException(error); }
        }
        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 255;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            int n;
            try { n = in.read(b, off, len); }
            catch (Failure failure) { throw failure; }
            catch (IOException | RuntimeException error) { throw new Failure("game.invalidPack", "read " + ref.source + ": " + error.getMessage()); }
            if (n < 0) { finish(); return -1; }
            count += n;
            if (count > ref.size) throw new Failure("game.invalidPack", "member longer than declared " + ref.source);
            sha.update(b, off, n);
            return n;
        }
        @Override public long skip(long n) throws IOException { throw new IOException("skip not supported"); }
        @Override public boolean markSupported() { return false; }
        private void finish() throws Failure {
            if (checked) return;
            checked = true;
            if (count != ref.size || !toHex(sha.digest()).equals(ref.sha256)) throw new Failure("game.invalidPack", "hash or size mismatch " + ref.source);
        }
    }
}
