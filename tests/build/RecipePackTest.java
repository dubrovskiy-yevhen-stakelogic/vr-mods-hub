import org.vrmods.hub.build.Json;
import org.vrmods.hub.build.RecipePack;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Host tests for org.vrmods.hub.build.RecipePack (docs/GAME-BUILD-PACK.md sections 1, 2, 3, 6).
 * <pre>
 *   java RecipePackTest [WORKDIR]                                   self-contained fixture tests
 *   java RecipePackTest verify PACK TRUST.json ASSET_NAME HUB_CODE    verifies a pack written by tools/create-mod-pack.mjs --recipe
 * </pre>
 */
public final class RecipePackTest {
    private static int checks;
    private static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); checks++; }
    private static final String ENGINE_PATH = "lib/arm64-v8a/librdr.so";

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("verify")) { verify(args); return; }
        if (args.length > 0 && args[0].equals("authority")) { authority(args); return; }
        File work = new File(args.length > 0 ? args[0] : "work", "recipe-pack-test");
        work.mkdirs();
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(3072);
        KeyPair authority = generator.generateKeyPair(), stranger = generator.generateKeyPair();
        RecipePack.Trust trust = id -> "fixture-authority".equals(id) ? authority.getPublic() : null;

        // ---- valid pack
        Fixture f = new Fixture();
        File valid = f.write(new File(work, "valid.vrmod"), authority.getPrivate());
        try (RecipePack pack = RecipePack.open(valid, trust, f.expect())) {
            RecipePack.Manifest m = pack.manifest();
            check(m.keyId.equals("fixture-authority") && m.sequence == 1000 && m.version.equals("0.3.0"), "identity fields");
            check(m.entries.size() == 3 && m.entries.get(0).path.equals("lib/arm64-v8a/librdrvr.so") && m.entries.get(0).stored(), "entries in order");
            check(m.entries.get(0).fill != null && m.entries.get(0).source.sha256.equals(sha(f.holed)), "fill entry source is the holed bytes");
            check(m.entries.get(1).fill == null && m.entries.get(1).source.sha256.equals(m.entries.get(1).sha256), "plain entry source is final");
            check(m.deltas.size() == 1 && m.delta(sha(f.oldManifest)) != null, "delta lookup");
            check(m.sources().size() == 6, "six referenced files");
            check(Arrays.equals(pack.read(m.entries.get(0).fill, 1 << 20), f.fillJson), "fill read verified");
            try (InputStream in = pack.open(m.entries.get(0).source)) { check(Arrays.equals(in.readAllBytes(), f.holed), "stream read verified"); }
            check(Arrays.equals(pack.rawManifest(), Json.canonical(f.signedManifest())), "raw manifest is canonical bytes");
        }
        // PC mode: no device identity
        try (RecipePack pack = RecipePack.open(valid, trust, null)) { check(pack.manifest().entries.size() == 3, "open without expect"); }

        // ---- step 1: members
        File garbage = new File(work, "garbage.vrmod");
        Files.write(garbage.toPath(), Arrays.copyOf(Files.readAllBytes(valid.toPath()), 200));
        expectOpen("game.invalidPack", garbage, trust, f.expect(), "truncated ZIP");
        expect("game.invalidPack", f.with(x -> x.extraMembers.put("evil.txt", new byte[] {1})), authority, trust, work, "unexpected member");
        expect("game.invalidPack", f.with(x -> x.extraMembers.put("files/unused.bin", new byte[] {1})), authority, trust, work, "unreferenced files member");
        expect("game.invalidPack", f.with(x -> x.dropMember = "files/0001.bin"), authority, trust, work, "missing referenced member");
        expect("game.invalidPack", f.with(x -> x.extraMembers.put("files/../x", new byte[] {1})), authority, trust, work, "dot-dot member");
        // ---- step 2: signature
        expect("game.untrustedPack", f.with(x -> x.corruptSignature = true), authority, trust, work, "bad signature");
        Fixture strangerSigned = new Fixture();
        expect("game.untrustedPack", strangerSigned, stranger, trust, work, "signed by an unpinned key");
        expect("game.untrustedPack", f.with(x -> x.top.put("keyId", "someone-else")), authority, trust, work, "unknown keyId");
        // ---- step 3: canonical
        expect("game.invalidPack", f.with(x -> x.rawOverride = Json.canonicalString(x.signedManifest()).replace(",", ", ").getBytes(StandardCharsets.US_ASCII)), authority, trust, work, "non-canonical whitespace");
        expect("game.invalidPack", f.with(x -> x.rawOverride = Json.canonicalString(x.signedManifest()).replace("{\"abi\":", "{\"abi\":\"arm64-v8a\",\"abi\":").getBytes(StandardCharsets.US_ASCII)), authority, trust, work, "duplicate key");
        expect("game.hubTooOld", f.with(x -> { x.top.put("minHubVersionCode", 999L); x.top.put("futureField", true); }), authority, trust, work, "hub too old wins over unknown fields");
        // ---- step 4: fields
        expect("game.invalidPack", f.with(x -> x.top.put("unknown", 1L)), authority, trust, work, "unknown top-level field");
        expect("game.invalidPack", f.with(x -> x.top.put("version", "0.3.0+local")), authority, trust, work, "plus in version");
        expect("game.invalidPack", f.with(x -> x.top.put("packageName", "com.netflix.NGP.Kamo")), authority, trust, work, "netflix package");
        expect("game.invalidPack", f.with(x -> x.top.put("schemaVersion", 1L)), authority, trust, work, "schema 1");
        expect("game.invalidPack", f.with(x -> x.top.put("splits", Arrays.asList("data1", "data0"))), authority, trust, work, "unsorted splits");
        expect("game.invalidPack", f.with(x -> x.entryRow(1).put("method", "stored")), authority, trust, work, "dex stored");
        expect("game.invalidPack", f.with(x -> x.entryRow(0).put("method", "deflated")), authority, trust, work, ".so deflated");
        expect("game.invalidPack", f.with(x -> x.entryRow(1).put("path", "AndroidManifest.xml")), authority, trust, work, "manifest path");
        expect("game.invalidPack", f.with(x -> x.entryRow(1).put("path", "classes.dex")), authority, trust, work, "stock dex path");
        expect("game.invalidPack", f.with(x -> x.entryRow(1).put("path", "assets/vrmods-hub/revision.json")), authority, trust, work, "revision path");
        expect("game.invalidPack", f.with(x -> x.entryRow(0).remove("sourceSha256")), authority, trust, work, "fill without sourceSha256");
        expect("game.invalidPack", f.with(x -> x.entryRow(1).put("source", "files/0000.bin")), authority, trust, work, "source referenced twice");
        expect("game.invalidPack", f.with(x -> x.buildJson = ("{\"modVersion\":\"0.2.9\",\"buildId\":\"" + x.buildId + "\",\"package\":\"com.rockstargames.rdr\",\"versionCode\":\"63226194\",\"engineSha256\":\"" + sha(x.engine) + "\"}").getBytes(StandardCharsets.US_ASCII)), authority, trust, work, "build.json version mismatch");
        expect("game.invalidPack", f.with(x -> x.gameContentExtraBase = "classes4.dex"), authority, trust, work, "payload path listed in game-content");
        expect("game.invalidPack", f.with(x -> x.engineRawShaInContent = sha(new byte[] {9})), authority, trust, work, "game-content engine cross-check");
        expect("game.invalidPack", f.with(x -> x.top.put("splits", Arrays.asList("data0", "data1"))), authority, trust, work, "split set differs from game-content");
        // ---- step 5: identity
        Fixture plain = new Fixture();
        File plainPack = plain.write(new File(work, "identity.vrmod"), authority.getPrivate());
        RecipePack.Expect e = plain.expect(); e.engineVariant = "variant-2";
        expectOpen("game.invalidPack", plainPack, trust, e, "variant mismatch");
        e = plain.expect(); e.engineSha256 = sha(new byte[] {1});
        expectOpen("game.invalidPack", plainPack, trust, e, "engine mismatch");
        e = plain.expect(); e.splits = Arrays.asList("data0", "data1");
        expectOpen("game.invalidPack", plainPack, trust, e, "catalog split mismatch");
        e = plain.expect(); e.hubVersionCode = 299;
        expectOpen("game.hubTooOld", plainPack, trust, e, "hub too old");
        e = plain.expect(); e.assetVersion = "0.3.1";
        expectOpen("game.invalidPack", plainPack, trust, e, "asset name version mismatch");
        e = plain.expect(); e.installedSequence = 1000; e.installedBuildId = plain.buildId;
        expectOpen("game.alreadyInstalled", plainPack, trust, e, "same sequence and build");
        e = plain.expect(); e.installedSequence = 1000; e.installedBuildId = sha(new byte[] {2});
        expectOpen("game.rollback", plainPack, trust, e, "same sequence, other build");
        e = plain.expect(); e.installedSequence = 1001;
        expectOpen("game.rollback", plainPack, trust, e, "older sequence");
        e = plain.expect(); e.installedSequence = 999; e.assetVersion = "0.3.0";
        try (RecipePack ok = RecipePack.open(plainPack, trust, e)) { check(ok.manifest().sequence == 1000, "newer sequence accepted"); }
        // ---- step 6: content verified while reading
        Fixture swapped = f.with(x -> x.corruptPayload = true);
        File swappedPack = swapped.write(new File(work, "swapped.vrmod"), authority.getPrivate());
        try (RecipePack pack = RecipePack.open(swappedPack, trust, swapped.expect())) {
            try (InputStream in = pack.open(pack.manifest().entries.get(1).source)) { in.readAllBytes(); throw new AssertionError("corrupt payload read"); }
            catch (RecipePack.Failure failure) { check(failure.key.equals("game.invalidPack"), "corrupt payload key"); }
        }

        // ---- section 14: assets/rdrvr/save-import/ is reserved for the Hub; build.json features
        expect("game.invalidPack", f.with(x -> x.entryRow(1).put("path", "assets/rdrvr/save-import/files__RDR2SAVE0.SAV")), authority, trust, work, "payload entry under the Hub-reserved save-import prefix");
        expect("game.invalidPack", f.with(x -> x.entryRow(1).put("path", "assets/rdrvr/save-import/import.txt")), authority, trust, work, "payload import.txt");
        check(RecipePack.hubReserved("assets/rdrvr/save-import/x.SAV") && !RecipePack.hubReserved("assets/rdrvr/build.json") && !RecipePack.hubReserved("assets/rdrvr/save-importx"), "hubReserved prefix");
        check(RecipePack.ownedPath("assets/rdrvr/save-import/x.SAV"), "the reserved prefix stays inside the ownership profile (class 4 skip of an input base)");
        String withFeatures = "{\"modVersion\":\"0.3.0\",\"buildId\":\"%s\",\"package\":\"com.rockstargames.rdr\",\"versionCode\":\"63226194\",\"engineSha256\":\"%s\",\"features\":%s}";
        Fixture featured = f.with(x -> x.buildJson = String.format(withFeatures, x.buildId, sha(x.engine), "[\"apk-save-import-1\",\"documents-saves-1\"]").getBytes(StandardCharsets.US_ASCII));
        try (RecipePack pack = RecipePack.open(featured.write(new File(work, "featured.vrmod"), authority.getPrivate()), trust, featured.expect())) {
            check(pack.manifest().saveImport && pack.manifest().features.equals(Arrays.asList("apk-save-import-1", "documents-saves-1")), "features parsed, saveImport true");
        }
        Fixture docsOnly = f.with(x -> x.buildJson = String.format(withFeatures, x.buildId, sha(x.engine), "[\"documents-saves-1\"]").getBytes(StandardCharsets.US_ASCII));
        try (RecipePack pack = RecipePack.open(docsOnly.write(new File(work, "docs-only.vrmod"), authority.getPrivate()), trust, docsOnly.expect())) {
            check(!pack.manifest().saveImport && pack.manifest().features.size() == 1, "without apk-save-import-1 saveImport is false");
        }
        try (RecipePack pack = RecipePack.open(valid, trust, f.expect())) { check(!pack.manifest().saveImport && pack.manifest().features.isEmpty(), "no features: an older kit"); }
        StringBuilder many = new StringBuilder("[");
        for (int i = 0; i < 17; i++) many.append(i == 0 ? "" : ",").append("\"f").append(i).append('"');
        String tooMany = many.append(']').toString();
        for (String bad : new String[]{"\"apk-save-import-1\"", "[\"Apk Save\"]", "[1]", "[\"a\",\"a\"]", "{}", tooMany})
            expect("game.invalidPack", f.with(x -> x.buildJson = String.format(withFeatures, x.buildId, sha(x.engine), bad).getBytes(StandardCharsets.US_ASCII)), authority, trust, work, "bad features " + bad);

        // ---- helpers
        check(RecipePack.assetName("0.3.0", "com.rockstargames.rdr", "variant-1").equals("VRMods-rdr1-0.3.0-com.rockstargames.rdr-variant-1.vrmod"), "asset name");
        check("0.3.0".equals(RecipePack.assetVersion("VRMods-rdr1-0.3.0-com.rockstargames.rdr-variant-1.vrmod", "com.rockstargames.rdr", "variant-1")), "asset version");
        check("0.3.0-rc1".equals(RecipePack.assetVersion("VRMods-rdr1-0.3.0-rc1-com.rockstargames.rdr-variant-1.vrmod", "com.rockstargames.rdr", "variant-1")), "dash version");
        check(RecipePack.assetVersion("VRMods-rdr1-0.3.0-com.rockstargames.rdr-variant-2.vrmod", "com.rockstargames.rdr", "variant-1") == null, "other variant");
        check(RecipePack.assetVersion("VRMods-rdr1-0.3.0-com.netflix.NGP.Kamo-variant-1.vrmod", "com.rockstargames.rdr", "variant-1") == null, "other package");
        check(RecipePack.assetVersion("VRMods-rdr1-0.3+x-com.rockstargames.rdr-variant-1.vrmod", "com.rockstargames.rdr", "variant-1") == null, "plus rejected");
        check(RecipePack.assetVersion("VRMods-rdr1--com.rockstargames.rdr-variant-1.vrmod", "com.rockstargames.rdr", "variant-1") == null, "empty version");
        check(RecipePack.assetVersion("VRMods-rdr1-0.3.0.vrmod", "com.rockstargames.rdr", "variant-1") == null, "schema-1 name");
        check(RecipePack.ownedPath("assets/rdrvr/build.json") && RecipePack.ownedPath("assets/licenses/OpenXR-LICENSE.txt") && RecipePack.ownedPath("classes4.dex"), "owned paths");
        check(!RecipePack.ownedPath("assets/rdrvr/../x") && !RecipePack.ownedPath("assets/licenses/a/b.txt") && !RecipePack.ownedPath("lib/arm64-v8a/librdr.so"), "not owned paths");
        System.out.println("PASS " + checks + " RecipePack checks");
    }

    private static void expect(String key, Fixture f, KeyPair signer, RecipePack.Trust trust, File work, String what) throws Exception {
        File out = new File(work, "case-" + checks + ".vrmod");
        f.write(out, signer.getPrivate());
        expectOpen(key, out, trust, f.expect(), what);
    }

    private static void expectOpen(String key, File pack, RecipePack.Trust trust, RecipePack.Expect expect, String what) throws Exception {
        try (RecipePack opened = RecipePack.open(pack, trust, expect)) {
            throw new AssertionError("accepted: " + what);
        } catch (RecipePack.Failure failure) {
            if (!failure.key.equals(key)) throw new AssertionError(what + ": expected " + key + " got " + failure);
            if (Boolean.getBoolean("verbose")) System.out.println("  ok " + what + " -> " + failure);
            checks++;
        }
    }

    /** Verifies a Node-signed pack: trust file parsed here (no ModAuthority, which lives outside build/). */
    private static void verify(String[] args) throws Exception {
        File pack = new File(args[1]);
        Map<String, Object> trustJson = Json.asObject(Json.parse(Files.readAllBytes(new File(args[2]).toPath())));
        Map<String, PublicKey> keys = new HashMap<>();
        for (Object row : Json.array(trustJson, "keys")) {
            Map<String, Object> key = Json.asObject(row);
            keys.put(Json.string(key, "id"), KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(Json.string(key, "publicKey")))));
        }
        String assetName = args[3];
        long hub = Long.parseLong(args[4]);
        RecipePack.Manifest m;
        try (RecipePack opened = RecipePack.open(pack, keys::get, null)) { m = opened.manifest(); }
        RecipePack.Expect e = new RecipePack.Expect();
        e.hubVersionCode = hub; e.packageName = m.packageName; e.baseVersionCode = m.baseVersionCode; e.engineVariant = m.engineVariant;
        e.enginePath = m.enginePath; e.engineSha256 = m.engineSha256; e.engineSize = m.engineSize; e.splits = m.splits;
        e.assetVersion = RecipePack.assetVersion(assetName, m.packageName, m.engineVariant);
        if (e.assetVersion == null) throw new AssertionError("asset name does not match package/variant: " + assetName);
        try (RecipePack opened = RecipePack.open(pack, keys::get, e)) {
            for (String source : opened.manifest().sources()) checks++;
            for (RecipePack.Entry entry : opened.manifest().entries) {
                try (InputStream in = opened.open(entry.source)) { in.readAllBytes(); }
                if (entry.fill != null) opened.read(entry.fill, RecipePack.MAX_FILL);
                checks++;
            }
            opened.gameContentBytes();
            for (RecipePack.Delta d : opened.manifest().deltas) opened.read(d.file, RecipePack.MAX_DELTA);
        }
        System.out.println("VERIFIED " + assetName + " keyId=" + m.keyId + " sequence=" + m.sequence + " (" + checks + " checks)");
    }

    /**
     * {@code authority PACK FIXTURE_TRUST.json HUB_TRUST.json}: checks personal/ModAuthority (loaded by reflection so this
     * file still compiles with build/*.java alone) on the bundled Hub trust file and on a Node-signed pack.
     */
    private static void authority(String[] args) throws Exception {
        Class<?> type = Class.forName("org.vrmods.hub.personal.ModAuthority");
        java.lang.reflect.Method parse = type.getMethod("parse", byte[].class), verify = type.getMethod("verify", String.class, byte[].class, byte[].class);
        java.lang.reflect.Method has = type.getMethod("has", String.class);
        Object hub = parse.invoke(null, (Object) Files.readAllBytes(new File(args[3]).toPath()));
        for (Object row : Json.array(Json.asObject(Json.parse(Files.readAllBytes(new File(args[3]).toPath()))), "keys"))
            check((Boolean) has.invoke(hub, Json.string(Json.asObject(row), "id")), "bundled authority key loads");
        Object fixture = parse.invoke(null, (Object) Files.readAllBytes(new File(args[2]).toPath()));
        RecipePack.Manifest m;
        byte[] raw, sig;
        try (RecipePack pack = RecipePack.open(new File(args[1]), (RecipePack.Trust) fixture, null)) { m = pack.manifest(); raw = pack.rawManifest(); sig = pack.signature(); }
        check((Boolean) verify.invoke(fixture, m.keyId, raw, sig), "ModAuthority verifies the pack signature");
        byte[] tampered = raw.clone(); tampered[5] ^= 1;
        check(!(Boolean) verify.invoke(fixture, m.keyId, tampered, sig), "ModAuthority rejects a tampered manifest");
        check(!(Boolean) verify.invoke(fixture, "unknown-id", raw, sig), "ModAuthority rejects an unknown key id");
        try { parse.invoke(null, (Object) "{\"keys\":[{\"id\":\"a\",\"publicKey\":\"AAAA\"}]}".getBytes(StandardCharsets.US_ASCII)); throw new AssertionError("bad key accepted"); }
        catch (java.lang.reflect.InvocationTargetException expected) { check(expected.getCause() instanceof java.io.IOException, "bad authority key rejected"); }
        System.out.println("AUTHORITY OK (" + checks + " checks)");
    }

    // ------------------------------------------------------------------ fixture

    static String sha(byte[] bytes) throws Exception { return RecipePack.toHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }

    /** A minimal but complete schema-2 pack; mutate a copy through {@link #with}. */
    static final class Fixture implements Cloneable {
        byte[] engine = "stock engine bytes".getBytes(StandardCharsets.US_ASCII);
        byte[] holed = "rdrvr holed XXXX tail".getBytes(StandardCharsets.US_ASCII);
        byte[] filled = "rdrvr holed CODE tail".getBytes(StandardCharsets.US_ASCII);
        byte[] dex = "classes4 dex bytes".getBytes(StandardCharsets.US_ASCII);
        byte[] oldManifest = "old manifest".getBytes(StandardCharsets.US_ASCII);
        byte[] newManifest = "new manifest!".getBytes(StandardCharsets.US_ASCII);
        byte[] delta = "VRMD delta bytes".getBytes(StandardCharsets.US_ASCII);
        byte[] fillJson, buildJson;
        String buildId;
        Map<String, Object> top;
        Map<String, byte[]> extraMembers = new LinkedHashMap<>();
        String dropMember, gameContentExtraBase, engineRawShaInContent;
        byte[] rawOverride;
        boolean corruptSignature, corruptPayload;

        Fixture() throws Exception {
            buildId = sha("build".getBytes(StandardCharsets.US_ASCII));
            fillJson = Json.canonical(Json.map("formatVersion", 1L, "ranges", List.of(Json.map("dst", List.of(12L), "id", "R1", "length", 4L, "sha256", sha("CODE".getBytes(StandardCharsets.US_ASCII)), "vaddr", 4096L))));
            buildJson = ("{\"modVersion\":\"0.3.0\",\"buildId\":\"" + buildId + "\",\"package\":\"com.rockstargames.rdr\",\"versionCode\":\"63226194\",\"engineSha256\":\"" + sha(engine) + "\"}").getBytes(StandardCharsets.US_ASCII);
            top = new LinkedHashMap<>();
            top.put("schemaVersion", 2L); top.put("kind", "game-build"); top.put("keyId", "fixture-authority"); top.put("sequence", 1000L);
            top.put("modId", "rdr1"); top.put("version", "0.3.0"); top.put("buildId", buildId); top.put("minHubVersionCode", 300L);
            top.put("packageName", "com.rockstargames.rdr"); top.put("baseVersionCode", 63226194L); top.put("abi", "arm64-v8a"); top.put("engineVariant", "variant-1");
            top.put("engine", Json.map("path", ENGINE_PATH, "sha256", sha(engine), "size", (long) engine.length));
            top.put("stockSignerSha256", List.of(sha("stock cert".getBytes(StandardCharsets.US_ASCII))));
            top.put("splits", new ArrayList<>(List.of("data0")));
            top.put("manifest", Json.map("sha256", sha(newManifest), "size", (long) newManifest.length, "acceptInstalled", List.of(),
                    "deltas", List.of(Json.map("fromSha256", sha(oldManifest), "source", "files/manifest-old.delta", "sha256", sha(delta), "size", (long) delta.length))));
        }

        interface Change { void apply(Fixture f) throws Exception; }
        Fixture with(Change change) {
            try {
                Fixture copy = new Fixture();
                copy.top = deepCopy(top);
                copy.extraMembers = new LinkedHashMap<>(extraMembers);
                change.apply(copy);
                return copy;
            } catch (Exception error) { throw new RuntimeException(error); }
        }

        @SuppressWarnings("unchecked")
        static Map<String, Object> deepCopy(Map<String, Object> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : map.entrySet()) {
                Object v = e.getValue();
                if (v instanceof Map) v = deepCopy((Map<String, Object>) v);
                else if (v instanceof List) { List<Object> l = new ArrayList<>(); for (Object item : (List<Object>) v) l.add(item instanceof Map ? deepCopy((Map<String, Object>) item) : item); v = l; }
                out.put(e.getKey(), v);
            }
            return out;
        }

        List<Map<String, Object>> entries;
        Map<String, Object> entryRow(int i) { ensureEntries(); return entries.get(i); }
        void ensureEntries() {
            if (entries != null) return;
            try {
                entries = new ArrayList<>();
                Map<String, Object> so = Json.map("path", "lib/arm64-v8a/librdrvr.so", "source", "files/0000.bin", "sha256", sha(filled), "size", (long) filled.length,
                        "method", "stored", "sourceSha256", sha(holed), "fill", Json.map("source", "files/0000.fill.json", "sha256", sha(fillJson), "size", (long) fillJson.length));
                Map<String, Object> dexRow = Json.map("path", "classes4.dex", "source", "files/0001.bin", "sha256", sha(dex), "size", (long) dex.length, "method", "deflated");
                Map<String, Object> build = Json.map("path", "assets/rdrvr/build.json", "source", "files/0002.bin", "sha256", sha(buildJson), "size", (long) buildJson.length, "method", "deflated");
                entries.add(so); entries.add(dexRow); entries.add(build);
            } catch (Exception error) { throw new RuntimeException(error); }
        }

        byte[] gameContent() throws Exception {
            List<Object> baseEntries = new ArrayList<>();
            baseEntries.add(Json.map("crc32", "806ae375", "csize", (long) engine.length, "method", 0L, "name", ENGINE_PATH,
                    "rawSha256", engineRawShaInContent != null ? engineRawShaInContent : sha(engine), "size", (long) engine.length));
            baseEntries.add(Json.map("crc32", "00000001", "csize", 5L, "method", 8L, "name", "classes.dex", "rawSha256", sha(new byte[] {1}), "size", 9L));
            if (gameContentExtraBase != null) baseEntries.add(Json.map("crc32", "00000002", "csize", 5L, "method", 8L, "name", gameContentExtraBase, "rawSha256", sha(new byte[] {2}), "size", 9L));
            Map<String, Object> base = Json.map("split", "base", "drop", List.of("META-INF/CERT.RSA", "META-INF/CERT.SF", "META-INF/MANIFEST.MF"), "entries", baseEntries);
            Map<String, Object> data0 = Json.map("split", "data0", "drop", List.of("stamp-cert-sha256"), "entries",
                    List.of(Json.map("crc32", "00000003", "csize", 7L, "method", 8L, "name", "AndroidManifest.xml", "rawSha256", sha(new byte[] {3}), "size", 20L)));
            return Json.canonical(Json.map("formatVersion", 1L, "packageName", "com.rockstargames.rdr", "baseVersionCode", 63226194L, "apks", List.of(base, data0)));
        }

        Map<String, Object> signedManifest() throws Exception {
            ensureEntries();
            Map<String, Object> m = deepCopy(top);
            byte[] gc = gameContent();
            m.put("gameContent", Json.map("source", "files/game-content.json", "sha256", sha(gc), "size", (long) gc.length));
            m.put("entries", new ArrayList<Object>(entries));
            return m;
        }

        RecipePack.Expect expect() throws Exception {
            RecipePack.Expect e = RecipePack.Expect.fromTarget(Json.map("packageName", "com.rockstargames.rdr", "engineVariant", "variant-1", "baseVersionCode", 63226194L,
                    "enginePath", ENGINE_PATH, "engineSize", (long) engine.length, "engineCrc32", "806ae375", "engineSha256", sha(engine),
                    "stockSignerSha256", List.of(), "splits", List.of("data0")), 300);
            return e;
        }

        File write(File out, PrivateKey key) throws Exception {
            byte[] raw = rawOverride != null ? rawOverride : Json.canonical(signedManifest());
            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(key);
            signer.update(raw);
            byte[] sig = signer.sign();
            if (corruptSignature) sig[10] ^= 1;
            Map<String, byte[]> members = new LinkedHashMap<>();
            members.put("manifest.json", raw);
            members.put("manifest.sig", sig);
            members.put("files/game-content.json", gameContent());
            members.put("files/manifest-old.delta", delta);
            members.put("files/0000.bin", holed);
            members.put("files/0000.fill.json", fillJson);
            byte[] dexBytes = dex.clone();
            if (corruptPayload) dexBytes[0] ^= 1;
            members.put("files/0001.bin", dexBytes);
            members.put("files/0002.bin", buildJson);
            members.putAll(extraMembers);
            if (dropMember != null) members.remove(dropMember);
            out.delete();
            try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(out))) {
                for (Map.Entry<String, byte[]> e : members.entrySet()) {
                    zip.putNextEntry(new ZipEntry(e.getKey()));
                    zip.write(e.getValue());
                    zip.closeEntry();
                }
            }
            return out;
        }
    }

    static byte[] readAll(InputStream in) throws Exception { ByteArrayOutputStream out = new ByteArrayOutputStream(); in.transferTo(out); return out.toByteArray(); }
}
