import java.io.*;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.zip.ZipFile;
import org.vrmods.hub.build.*;

/**
 * Desktop JVM harness: runs the SAME org.vrmods.hub.build code the Hub runs on the headset, on PC files.
 *
 * <pre>
 * build        --input SETDIR (--recipe RECIPEDIR | --pack FILE.vrmod) --keystore P12 [--alias A] (--storepass-env VAR | --storepass-file F)
 *              --out OUTDIR [--reference REFDIR] [--compare quick|full] [--deep] [--base-only] [--sequence N] [--key-id ID]
 * compare      --out OUTDIR --reference REFDIR [--compare quick|full]
 * verify-pack  --pack FILE.vrmod --authorities assets/mod-authorities.json --catalog assets/catalog.json [--hub-version-code N]
 *              (the Hub's own RecipePack.open: signature against the pinned authorities, strict fields, references,
 *              build.json, game-content and the catalog target identity; prints the manifest summary)
 * game-content --input SETDIR --splits data0,data1,... [--package P --version-code N]   (prints canonical game-content.json)
 * engine-ranges --input SETDIR --ranges KIT/native/gamecode/ranges.json   (reads every range from base.apk's engine, checks its sha256)
 * recipe-from-build --stock SETDIR --built KITOUTDIR --out RECIPEDIR   (TEST ONLY: a fill-less recipe from a full kit build, for the
 *              stock to kit-build equivalence run before a kit payload exists; its payload keeps the real .so, so it never ships)
 * </pre>
 * SETDIR holds base.apk and split_&lt;name&gt;.apk (a stock set, or one pulled from an installed game).
 * RECIPEDIR is the kit's unsigned recipe ({@code manifest.json} + {@code files/*}); keyId/sequence are added when absent.
 * The comparison ignores {@code assets/vrmods-hub/revision.json} (Hub only) and v1 signature/stamp files, and compares
 * names, sizes and CRCs (quick) or also the SHA-256 of every uncompressed entry (full). Exit code 0 = equal / success.
 * Passwords are read from an environment variable or a file and are never printed.
 */
public final class BuildHarness {
    public static void main(String[] argv) throws Exception {
        if (argv.length == 0) { usage(); System.exit(2); }
        Map<String, String> a = args(argv);
        String cmd = argv[0];
        int rc;
        try {
            switch (cmd) {
                case "build": rc = build(a); break;
                case "verify-pack": rc = verifyPack(a); break;
                case "compare": rc = compare(new File(req(a, "out")), new File(req(a, "reference")), "full".equals(a.getOrDefault("compare", "quick"))) ? 0 : 1; break;
                case "game-content": System.out.write(gameContent(new File(req(a, "input")), splits(req(a, "splits")), a.getOrDefault("package", "com.rockstargames.rdr"),
                        Long.parseLong(a.getOrDefault("version-code", "63226194")))); System.out.flush(); rc = 0; break;
                case "engine-ranges": rc = engineRanges(new File(req(a, "input")), new File(req(a, "ranges"))); break;
                case "recipe-from-build": recipeFromBuild(new File(req(a, "stock")), new File(req(a, "built")), new File(req(a, "out"))); rc = 0; break;
                default: usage(); rc = 2;
            }
        } catch (IOException e) {
            System.err.println("FAILED: " + GameContent.describe(e));
            rc = 1;
        }
        System.exit(rc);
    }

    static int build(Map<String, String> a) throws Exception {
        File input = new File(req(a, "input")), out = new File(req(a, "out"));
        if (out.exists() && Objects.requireNonNull(out.list()).length > 0 && !a.containsKey("resume")) throw new IOException("output dir is not empty (pass --resume to reuse valid APKs): " + out);
        char[] pass = password(a);
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = new FileInputStream(req(a, "keystore"))) { ks.load(in, pass); }
        String alias = a.containsKey("alias") ? a.get("alias") : ks.aliases().nextElement();
        PrivateKey key = (PrivateKey) ks.getKey(alias, pass);
        Arrays.fill(pass, '\0');
        List<X509Certificate> chain = new ArrayList<>();
        for (Certificate c : ks.getCertificateChain(alias)) chain.add((X509Certificate) c);

        ZipFile pack = null; SetBuilder.PackFiles files; byte[] manifestBytes;
        if (a.containsKey("pack")) {
            pack = new ZipFile(a.get("pack")); files = SetBuilder.PackFiles.zip(pack);
            java.util.zip.ZipEntry m = pack.getEntry("manifest.json");
            if (m == null) throw new IOException("pack has no manifest.json");
            try (InputStream in = pack.getInputStream(m)) { manifestBytes = in.readAllBytes(); }
        } else {
            File recipe = new File(req(a, "recipe")); files = SetBuilder.PackFiles.directory(recipe);
            manifestBytes = Files.readAllBytes(new File(recipe, "manifest.json").toPath());
        }
        Map<String, Object> manifest = new TreeMap<>(Json.asObject(Json.parseCanonical(manifestBytes)));
        manifest.putIfAbsent("keyId", a.getOrDefault("key-id", "harness"));
        manifest.putIfAbsent("sequence", Long.parseLong(a.getOrDefault("sequence", "1")));
        try {
            SetBuilder.Options options = new SetBuilder.Options();
            options.deepVerify = a.containsKey("deep");
            final long[] last = {System.nanoTime()}; final long[] bytes = {0};
            options.listener = new SetBuilder.Listener() {
                public void phase(String split, String phase) { System.out.printf("[%tT] %s: %s%n", new Date(), split, phase); }
                public void bytes(long delta) { bytes[0] += delta; if (System.nanoTime() - last[0] > 10_000_000_000L) { last[0] = System.nanoTime(); System.out.printf(Locale.ROOT, "  %,d MiB%n", bytes[0] >> 20); } }
                public boolean canceled() { return false; }
            };
            List<String> splits = new ArrayList<>();
            for (Object s : Json.asArray(manifest.get("splits"))) splits.add((String) s);
            long t0 = System.currentTimeMillis();
            SetBuilder builder = new SetBuilder(manifest, files, SetBuilder.inputSet(input, splits), out, key, chain, options);
            List<SetBuilder.ApkResult> results = a.containsKey("base-only") ? Collections.singletonList(builder.buildBase()) : builder.buildAll();
            System.out.println("signer " + builder.keySha256());
            for (SetBuilder.ApkResult r : results) System.out.printf(Locale.ROOT, "%-20s %,15d %s%s%n", r.fileName(), r.size, r.sha256, r.reused ? " (reused)" : "");
            System.out.printf(Locale.ROOT, "built in %.1f s%n", (System.currentTimeMillis() - t0) / 1000.0);
        } finally { if (pack != null) pack.close(); }
        if (a.containsKey("reference")) return compare(out, new File(a.get("reference")), "full".equals(a.getOrDefault("compare", "quick"))) ? 0 : 1;
        return 0;
    }

    /** RecipePack.open exactly as GameJob calls it, with the trust file and catalog target the Hub ships. */
    static int verifyPack(Map<String, String> a) throws Exception {
        Map<String, Object> authorities = Json.asObject(Json.parse(Files.readAllBytes(new File(req(a, "authorities")).toPath())));
        Map<String, java.security.PublicKey> keys = new TreeMap<>();
        java.security.KeyFactory rsa = java.security.KeyFactory.getInstance("RSA");
        for (Object o : Json.asArray(authorities.get("keys"))) {
            Map<String, Object> k = Json.asObject(o);
            keys.put((String) k.get("id"), rsa.generatePublic(new java.security.spec.X509EncodedKeySpec(Base64.getDecoder().decode((String) k.get("publicKey")))));
        }
        Map<String, Object> catalog = Json.asObject(Json.parse(Files.readAllBytes(new File(req(a, "catalog")).toPath())));
        Map<String, Object> target = null;
        for (Object o : Json.asArray(catalog.get("mods"))) {
            Map<String, Object> mod = Json.asObject(o);
            if ("rdr1".equals(mod.get("id"))) target = Json.asObject(Json.asArray(Json.asObject(mod.get("gameBuild")).get("targets")).get(0));
        }
        if (target == null) throw new IOException("catalog has no rdr1 gameBuild target");
        RecipePack.Expect expect = RecipePack.Expect.fromTarget(target, Long.parseLong(a.getOrDefault("hub-version-code", "300")));
        try (RecipePack pack = RecipePack.open(new File(req(a, "pack")), keys::get, expect)) {
            RecipePack.Manifest m = pack.manifest();
            System.out.println("PACK OK " + new File(a.get("pack")).getName() + ": keyId " + m.keyId + ", version " + m.version + ", sequence " + m.sequence
                    + ", buildId " + m.buildId + ", minHubVersionCode " + m.minHubVersionCode + ", manifest " + m.manifestSha256);
            return 0;
        }
    }

    /** Compares every APK of the reference set with the same file in {@code out}. */
    static boolean compare(File out, File reference, boolean full) throws IOException {
        File[] refs = reference.listFiles((d, n) -> n.equals("base.apk") || (n.startsWith("split_") && n.endsWith(".apk")));
        if (refs == null || refs.length == 0) throw new IOException("no APKs in " + reference);
        Arrays.sort(refs);
        boolean ok = true;
        for (File ref : refs) {
            File mine = new File(out, ref.getName());
            if (!mine.isFile()) { System.out.println("MISSING " + ref.getName()); ok = false; continue; }
            ok &= compareApk(mine, ref, full);
        }
        File[] extra = out.listFiles((d, n) -> n.endsWith(".apk") && !new File(reference, n).isFile());
        if (extra != null) for (File e : extra) { System.out.println("EXTRA " + e.getName()); ok = false; }
        System.out.println(ok ? "COMPARE OK (" + (full ? "full" : "quick") + ")" : "COMPARE DIFFERS");
        return ok;
    }
    static boolean ignored(String name) { return GameContent.signatureFile(name) || GameContent.REVISION_PATH.equals(name); }
    static boolean compareApk(File mine, File ref, boolean full) throws IOException {
        int differences = 0, compared = 0; boolean sameOrder;
        try (ApkRewriter.Zip a = ApkRewriter.Zip.open(mine, 60000); ApkRewriter.Zip b = ApkRewriter.Zip.open(ref, 60000)) {
            List<String> na = new ArrayList<>(), nb = new ArrayList<>();
            for (ApkRewriter.Zip.Entry e : a.entries) if (!ignored(e.name)) na.add(e.name);
            for (ApkRewriter.Zip.Entry e : b.entries) if (!ignored(e.name)) nb.add(e.name);
            sameOrder = na.equals(nb);
            Set<String> all = new TreeSet<>(na); all.addAll(nb);
            for (String n : all) {
                ApkRewriter.Zip.Entry x = a.entry(n), y = b.entry(n);
                if (x == null || y == null) { System.out.println("  " + mine.getName() + ": only in " + (x == null ? "reference" : "output") + ": " + n); differences++; continue; }
                compared++;
                if (x.size != y.size || x.crc32 != y.crc32) { System.out.printf("  %s: %s size/crc %d/%08x != %d/%08x%n", mine.getName(), n, x.size, x.crc32, y.size, y.crc32); differences++; continue; }
                if (full) {
                    String hx, hy;
                    try (InputStream i = a.open(x)) { hx = GameContent.sha256(i, Long.MAX_VALUE); }
                    try (InputStream i = b.open(y)) { hy = GameContent.sha256(i, Long.MAX_VALUE); }
                    if (!hx.equals(hy)) { System.out.println("  " + mine.getName() + ": " + n + " sha256 differs"); differences++; }
                }
            }
        }
        System.out.printf("%-20s %s entries compared, %d differences%s%n", mine.getName(), compared, differences, sameOrder ? "" : " (entry order differs; informational)");
        return differences == 0;
    }

    /** The section 3 game-content.json of a stock set, canonical (to cross-check the kit's file). */
    static byte[] gameContent(File setDir, List<String> splits, String pkg, long versionCode) throws IOException {
        List<Object> apks = new ArrayList<>();
        List<String> names = new ArrayList<>(splits); names.add("base"); Collections.sort(names);
        for (String split : names) {
            File f = new File(setDir, SetBuilder.fileName(split));
            List<Object> entries = new ArrayList<>(); List<Object> drop = new ArrayList<>();
            try (ApkRewriter.Zip z = ApkRewriter.Zip.open(f)) {
                for (ApkRewriter.Zip.Entry e : z.entries) {
                    if (GameContent.signatureFile(e.name)) { drop.add(e.name); continue; }
                    if (split.equals("base") && e.name.equals(GameContent.MANIFEST_PATH)) continue;
                    String raw; try (InputStream in = z.rawStream(e)) { raw = GameContent.sha256(in, Long.MAX_VALUE); }
                    Map<String, Object> m = new TreeMap<>();
                    m.put("name", e.name); m.put("method", (long) e.method); m.put("crc32", String.format("%08x", e.crc32));
                    m.put("csize", e.csize); m.put("size", e.size); m.put("rawSha256", raw);
                    entries.add(m);
                }
            }
            Map<String, Object> apk = new TreeMap<>();
            apk.put("split", split); apk.put("entries", entries); apk.put("drop", drop);
            apks.add(apk);
        }
        Map<String, Object> root = new TreeMap<>();
        root.put("apks", apks); root.put("baseVersionCode", versionCode); root.put("formatVersion", 1L); root.put("packageName", pkg);
        return Json.canonical(root);
    }

    /** Reads every ranges.json range from the STORED engine in SETDIR/base.apk through ElfSegments and checks its hash. */
    static int engineRanges(File setDir, File rangesJson) throws IOException {
        Map<String, Object> root = Json.asObject(Json.parse(Files.readAllBytes(rangesJson.toPath())));
        Map<String, Object> engine = Json.object(root, "engine");
        int ok = 0, bad = 0;
        try (ApkRewriter.Zip z = ApkRewriter.Zip.open(new File(setDir, "base.apk"))) {
            ElfSegments elf = GamecodeFill.openEngine(z, "lib/arm64-v8a/librdr.so", Json.integer(engine, "size"));
            System.out.println("PT_LOAD segments: " + elf.segments.size());
            for (Object o : Json.array(root, "ranges")) {
                Map<String, Object> r = Json.asObject(o);
                long vaddr = Long.parseLong(Json.string(r, "vaddr").replaceFirst("^0x", ""), 16);
                int length = (int) Json.integer(r, "length");
                String sha;
                try { sha = GameContent.sha256(elf.readRange(vaddr, length)); } catch (IOException e) { sha = GameContent.describe(e); }
                if (sha.equals(Json.string(r, "sha256"))) ok++; else { bad++; System.out.println("  MISMATCH " + Json.string(r, "id") + ": " + sha); }
            }
        }
        System.out.println("ranges OK " + ok + ", mismatched " + bad);
        return bad == 0 && ok > 0 ? 0 : 1;
    }

    /**
     * TEST ONLY. Writes an unsigned schema-2 recipe that turns STOCK into BUILT (a full kit build): game-content from stock,
     * a manifest delta, and every mod-owned base entry of BUILT as a plain (fill-less) payload entry. Stops on any other difference.
     */
    static void recipeFromBuild(File stock, File built, File outDir) throws IOException {
        if (outDir.exists() && Objects.requireNonNull(outDir.list()).length > 0) throw new IOException("output dir is not empty: " + outDir);
        File files = new File(outDir, "files"); files.mkdirs();
        List<String> splits = new ArrayList<>();
        for (String n : Objects.requireNonNull(stock.list())) if (n.startsWith("split_") && n.endsWith(".apk")) splits.add(n.substring(6, n.length() - 4));
        Collections.sort(splits);
        String engineSha; long engineSize; byte[] stockManifest, builtManifest, buildJson = null;
        List<Object> entries = new ArrayList<>();
        try (ApkRewriter.Zip s = ApkRewriter.Zip.open(new File(stock, "base.apk")); ApkRewriter.Zip b = ApkRewriter.Zip.open(new File(built, "base.apk"))) {
            ApkRewriter.Zip.Entry eng = s.entry("lib/arm64-v8a/librdr.so");
            try (InputStream in = s.rawStream(eng)) { engineSha = GameContent.sha256(in, Long.MAX_VALUE); }
            engineSize = eng.size;
            stockManifest = s.readSmall(s.entry(GameContent.MANIFEST_PATH), 4 << 20);
            builtManifest = b.readSmall(b.entry(GameContent.MANIFEST_PATH), 4 << 20);
            int index = 0;
            for (ApkRewriter.Zip.Entry e : b.entries) {
                if (e.name.equals(GameContent.MANIFEST_PATH) || GameContent.signatureFile(e.name)) continue;
                if (!GameContent.ownedPath(e.name)) {
                    ApkRewriter.Zip.Entry o = s.entry(e.name);
                    if (o == null || o.crc32 != e.crc32 || o.size != e.size) throw new IOException("built base changes a non-mod entry: " + e.name);
                    continue;
                }
                String source = String.format(Locale.ROOT, "files/%04d.bin", index++);
                HashingFileOut out = new HashingFileOut(new File(outDir, source));
                try (InputStream in = b.open(e); OutputStream o = out) { in.transferTo(o); }
                if (e.name.equals(InstalledSet.BUILD_JSON)) buildJson = Files.readAllBytes(new File(outDir, source).toPath());
                Map<String, Object> m = new TreeMap<>();
                m.put("path", e.name); m.put("source", source); m.put("sha256", out.hex()); m.put("size", out.count());
                m.put("method", e.name.endsWith(".so") ? "stored" : "deflated");
                entries.add(m);
            }
        }
        for (String split : splits)
            try (ApkRewriter.Zip s = ApkRewriter.Zip.open(new File(stock, SetBuilder.fileName(split))); ApkRewriter.Zip b = ApkRewriter.Zip.open(new File(built, SetBuilder.fileName(split)))) {
                for (ApkRewriter.Zip.Entry e : b.entries) { ApkRewriter.Zip.Entry o = s.entry(e.name); if (o == null || o.crc32 != e.crc32 || o.size != e.size) throw new IOException("built split changes " + e.name); }
            }
        if (buildJson == null) throw new IOException("built base has no assets/rdrvr/build.json");
        Map<String, Object> info = Json.asObject(Json.parse(buildJson));
        byte[] gc = gameContent(stock, splits, String.valueOf(info.get("package")), Long.parseLong(String.valueOf(info.get("versionCode"))));
        Files.write(new File(files, "game-content.json").toPath(), gc);
        Map<String, Object> man = new TreeMap<>();
        man.put("sha256", GameContent.sha256(builtManifest)); man.put("size", (long) builtManifest.length);
        man.put("acceptInstalled", new ArrayList<>());
        List<Object> deltas = new ArrayList<>();
        if (!Arrays.equals(stockManifest, builtManifest)) {
            byte[] delta = BuildTestSupport.delta(stockManifest, builtManifest);
            String name = "files/manifest-" + GameContent.sha256(stockManifest).substring(0, 8) + ".delta";
            Files.write(new File(outDir, name).toPath(), delta);
            Map<String, Object> d = new TreeMap<>();
            d.put("fromSha256", GameContent.sha256(stockManifest)); d.put("source", name); d.put("sha256", GameContent.sha256(delta)); d.put("size", (long) delta.length);
            deltas.add(d);
        }
        man.put("deltas", deltas);
        Map<String, Object> m = new TreeMap<>();
        String buildId = String.valueOf(info.get("buildId")).toLowerCase(Locale.ROOT);
        if (!buildId.matches("[0-9a-f]{64}")) buildId = GameContent.sha256(buildJson);
        m.put("schemaVersion", 2L); m.put("kind", "game-build"); m.put("modId", "rdr1"); m.put("version", String.valueOf(info.get("modVersion")));
        m.put("buildId", buildId); m.put("minHubVersionCode", 300L); m.put("packageName", String.valueOf(info.get("package")));
        m.put("baseVersionCode", Long.parseLong(String.valueOf(info.get("versionCode")))); m.put("abi", "arm64-v8a"); m.put("engineVariant", "variant-1");
        Map<String, Object> engine = new TreeMap<>(); engine.put("path", "lib/arm64-v8a/librdr.so"); engine.put("sha256", engineSha); engine.put("size", engineSize);
        m.put("engine", engine);
        m.put("stockSignerSha256", Collections.singletonList("a54b28d5675941c1d39d6937b4f8e4c69966dede417aca2785bd8dc840c8d1d8"));
        m.put("splits", new ArrayList<Object>(splits));
        Map<String, Object> g = new TreeMap<>(); g.put("source", "files/game-content.json"); g.put("sha256", GameContent.sha256(gc)); g.put("size", (long) gc.length);
        m.put("gameContent", g); m.put("manifest", man); m.put("entries", entries);
        Files.write(new File(outDir, "manifest.json").toPath(), Json.canonical(m));
        System.out.println("recipe written: " + entries.size() + " entries, " + deltas.size() + " delta(s), splits " + splits);
    }
    /** A file output stream that counts and hashes. */
    static final class HashingFileOut extends FilterOutputStream {
        private final java.security.MessageDigest md = GameContent.sha256(); private long n;
        HashingFileOut(File f) throws IOException { super(new BufferedOutputStream(new FileOutputStream(f), 1 << 16)); }
        @Override public void write(int b) throws IOException { out.write(b); md.update((byte) b); n++; }
        @Override public void write(byte[] b, int off, int len) throws IOException { out.write(b, off, len); md.update(b, off, len); n += len; }
        String hex() { return GameContent.hex(md.digest()); }
        long count() { return n; }
    }

    // ---- args ----
    static Map<String, String> args(String[] argv) {
        Map<String, String> m = new HashMap<>();
        for (int i = 1; i < argv.length; i++) {
            String k = argv[i];
            if (!k.startsWith("--")) throw new IllegalArgumentException("unexpected " + k);
            k = k.substring(2);
            if (k.equals("deep") || k.equals("base-only") || k.equals("resume")) { m.put(k, "true"); continue; }
            if (i + 1 >= argv.length) throw new IllegalArgumentException("missing value for --" + k);
            m.put(k, argv[++i]);
        }
        return m;
    }
    static String req(Map<String, String> a, String k) { String v = a.get(k); if (v == null) throw new IllegalArgumentException("missing --" + k); return v; }
    static List<String> splits(String s) { List<String> l = new ArrayList<>(); for (String p : s.split(",")) if (!p.isBlank()) l.add(p.trim()); return l; }
    static char[] password(Map<String, String> a) throws IOException {
        if (a.containsKey("storepass-env")) { String v = System.getenv(a.get("storepass-env")); if (v == null) throw new IOException("environment variable not set: " + a.get("storepass-env")); return v.toCharArray(); }
        if (a.containsKey("storepass-file")) return new String(Files.readAllBytes(new File(a.get("storepass-file")).toPath()), "UTF-8").trim().toCharArray();
        throw new IllegalArgumentException("pass --storepass-env VAR or --storepass-file FILE");
    }
    static void usage() {
        System.err.println("usage: BuildHarness build --input SETDIR (--recipe DIR | --pack FILE.vrmod) --keystore P12 [--alias A] (--storepass-env VAR | --storepass-file F) --out DIR [--reference REFDIR] [--compare quick|full] [--deep] [--base-only] [--resume] [--sequence N] [--key-id ID]");
        System.err.println("       BuildHarness compare --out DIR --reference REFDIR [--compare quick|full]");
        System.err.println("       BuildHarness verify-pack --pack FILE.vrmod --authorities mod-authorities.json --catalog catalog.json [--hub-version-code N]");
        System.err.println("       BuildHarness game-content --input SETDIR --splits data0,data1,... [--package P] [--version-code N]");
        System.err.println("       BuildHarness engine-ranges --input SETDIR --ranges ranges.json");
        System.err.println("       BuildHarness recipe-from-build --stock SETDIR --built KITOUTDIR --out RECIPEDIR   (test only)");
    }
}
