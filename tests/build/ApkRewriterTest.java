import java.io.*;
import java.nio.file.Files;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.vrmods.hub.build.*;

/** Raw-copy rewrite, member classification and game-content validation (section 3). */
public final class ApkRewriterTest {
    public static void main(String[] args) throws Exception {
        File work = BuildTestSupport.fresh(new File(args.length > 0 ? args[0] : "work"), "build-tests-rewriter");
        RebuildFixture fx = new RebuildFixture(new File(work, "fx"));
        byte[] gcBytes = Files.readAllBytes(new File(fx.recipeDir, "files/game-content.json").toPath());
        GameContent gc = GameContent.parse(gcBytes);
        BuildTestSupport.eq(gc.splits(), Arrays.asList("data0", "game0"), "splits");
        BuildTestSupport.eq(gc.base().drop, new LinkedHashSet<>(Arrays.asList("META-INF/CERT.RSA", "META-INF/CERT.SF", "META-INF/MANIFEST.MF")), "base drop list");
        BuildTestSupport.check(gc.base().entry("AndroidManifest.xml") == null, "base never lists AndroidManifest.xml");
        BuildTestSupport.check(gc.apk("data0").entry("AndroidManifest.xml") != null, "a split lists its manifest as a kept entry");
        gc.checkAgainst(fx.signedManifest()); BuildTestSupport.passed++;

        // ---- base rewrite: manifest first, kept entries in order, then added ----
        File out = new File(work, "base.unsigned.apk");
        byte[] extra = "payload".getBytes();
        List<String> names = ApkRewriter.rewrite(new File(fx.stockDir, "base.apk"), gc.base(), fx.moddedManifest,
                Arrays.asList(ApkRewriter.bytes("lib/arm64-v8a/libopenxr_loader.so", 0, fx.openxr), ApkRewriter.bytes("assets/rdrvr/build.json", 8, extra)), out, ApkRewriter.Progress.NONE);
        BuildTestSupport.eq(names, Arrays.asList("AndroidManifest.xml", "classes.dex", RebuildFixture.ENGINE, "res/a.png", "assets/b.txt",
                "lib/arm64-v8a/libopenxr_loader.so", "assets/rdrvr/build.json"), "output order");
        try (ZipFile z = new ZipFile(out)) {   // the JDK reader agrees with our writer
            BuildTestSupport.check(Arrays.equals(read(z, "AndroidManifest.xml"), fx.moddedManifest), "manifest bytes");
            BuildTestSupport.check(Arrays.equals(read(z, RebuildFixture.ENGINE), fx.engine), "engine copied raw");
            BuildTestSupport.check(Arrays.equals(read(z, "assets/b.txt"), "hello world ".repeat(100).getBytes()), "deflated entry copied raw (data-descriptor input)");
            BuildTestSupport.check(Arrays.equals(read(z, "assets/rdrvr/build.json"), extra), "added deflated entry");
            BuildTestSupport.eq(z.getEntry(RebuildFixture.ENGINE).getMethod(), ZipEntry.STORED, "engine stays STORED");
        }
        try (ApkRewriter.Zip a = ApkRewriter.Zip.open(new File(fx.stockDir, "base.apk")); ApkRewriter.Zip b = ApkRewriter.Zip.open(out)) {
            for (String n : new String[]{"classes.dex", "assets/b.txt", RebuildFixture.ENGINE}) {
                String ra, rb;
                try (InputStream in = a.rawStream(a.entry(n))) { ra = GameContent.sha256(in, Long.MAX_VALUE); }
                try (InputStream in = b.rawStream(b.entry(n))) { rb = GameContent.sha256(in, Long.MAX_VALUE); }
                BuildTestSupport.eq(rb, ra, "raw bytes identical: " + n);
                BuildTestSupport.eq(b.entry(n).crc32, a.entry(n).crc32, "CRC kept: " + n);
            }
        }

        // ---- classification ----
        // class 4: an installed modded base (owned paths, revision.json) is accepted
        File installed = BuildTestSupport.zip(new File(work, "installed.apk"), withExtra(fx, Arrays.asList(
                BuildTestSupport.stored("lib/arm64-v8a/librdrvr.so", fx.rdrvrReal), BuildTestSupport.deflated("classes4.dex", fx.dex),
                BuildTestSupport.deflated("assets/rdrvr/build.json", fx.buildJson), BuildTestSupport.deflated("assets/rdrvr/hands/a.bin", fx.dex),
                BuildTestSupport.deflated("assets/licenses/Other.txt", fx.license), BuildTestSupport.deflated("assets/vrmods-hub/revision.json", "{}".getBytes()))));
        try (ApkRewriter.Zip z = ApkRewriter.Zip.open(installed)) { ApkRewriter.classify(z, gc.base()); BuildTestSupport.passed++; }
        // class 4 also skips the saves an earlier Hub build packed (section 14): the next rewrite carries none of them
        File packed = BuildTestSupport.zip(new File(work, "packed.apk"), withExtra(fx, Arrays.asList(
                BuildTestSupport.deflated("assets/rdrvr/build.json", fx.buildJson),
                BuildTestSupport.deflated("assets/rdrvr/save-import/import.txt", "# rdrvr apk save import v1\n".getBytes()),
                BuildTestSupport.deflated("assets/rdrvr/save-import/files__RDR2SAVE0.SAV", fx.dex))));
        try (ApkRewriter.Zip z = ApkRewriter.Zip.open(packed)) { ApkRewriter.classify(z, gc.base()); BuildTestSupport.passed++; }
        List<String> repacked = ApkRewriter.rewrite(packed, gc.base(), fx.moddedManifest, Collections.singletonList(ApkRewriter.bytes("assets/rdrvr/build.json", 8, fx.buildJson)),
                new File(work, "repacked.apk"), ApkRewriter.Progress.NONE);
        BuildTestSupport.check(repacked.stream().noneMatch(n -> n.startsWith("assets/rdrvr/save-import/")), "saves packed by an earlier build are dropped: " + repacked);
        // class 5: anything else
        for (String stray : new String[]{"lib/arm64-v8a/libother.so", "classes5.dex", "assets/other.txt", "META-INF/foo/CERT.SF", "lib/arm64-v8a/"}) {
            File f = BuildTestSupport.zip(new File(work, "stray.apk"), withExtra(fx, Collections.singletonList(BuildTestSupport.deflated(stray, fx.dex))));
            try (ApkRewriter.Zip z = ApkRewriter.Zip.open(f)) { BuildTestSupport.fails("game.unsupportedInstall", () -> ApkRewriter.classify(z, gc.base()), "unexpected member " + stray); }
        }
        // class 3/4 are base-only: an owned path in a split is unsupported
        File split = BuildTestSupport.zip(new File(work, "split.apk"), Arrays.asList(
                BuildTestSupport.deflated("AndroidManifest.xml", BuildTestSupport.random("data0".hashCode(), 600)),
                BuildTestSupport.stored("assets/data/data0.rpf", BuildTestSupport.random("data0".hashCode() + 1, 9000)),
                BuildTestSupport.deflated("assets/data/data0.txt", "split data0 ".repeat(50).getBytes()),
                BuildTestSupport.deflated("classes4.dex", fx.dex)));
        try (ApkRewriter.Zip z = ApkRewriter.Zip.open(split)) { BuildTestSupport.fails("game.unsupportedInstall", () -> ApkRewriter.classify(z, gc.apk("data0")), "owned path in a split"); }
        // a kept entry missing → contentMismatch
        List<BuildTestSupport.Member> missing = new ArrayList<>();
        missing.add(BuildTestSupport.deflated("AndroidManifest.xml", fx.stockManifest));
        missing.add(BuildTestSupport.stored(RebuildFixture.ENGINE, fx.engine));
        File m = BuildTestSupport.zip(new File(work, "missing.apk"), missing);
        try (ApkRewriter.Zip z = ApkRewriter.Zip.open(m)) { BuildTestSupport.fails("game.contentMismatch", () -> ApkRewriter.classify(z, gc.base()), "missing kept entry"); }
        // changed bytes of a kept entry → contentMismatch while streaming
        List<BuildTestSupport.Member> changed = withExtra(fx, Collections.emptyList());
        byte[] png = BuildTestSupport.random(23, 700); png[10] ^= 1;
        changed.set(6, BuildTestSupport.stored("res/a.png", png));
        File c = BuildTestSupport.zip(new File(work, "changed.apk"), changed);
        BuildTestSupport.fails("game.contentMismatch", () -> ApkRewriter.rewrite(c, gc.base(), fx.moddedManifest, Collections.emptyList(), new File(work, "x.apk"), ApkRewriter.Progress.NONE), "changed kept entry");
        // duplicate member names → unsupportedInstall (a same-length rename to an existing name)
        File dup = new File(work, "dup.apk");
        BuildTestSupport.zip(dup, withExtra(fx, Collections.singletonList(BuildTestSupport.deflated("assets/c.txt", fx.dex))));
        byte[] raw = Files.readAllBytes(dup.toPath());
        String latin = new String(raw, "ISO-8859-1").replace("assets/c.txt", "assets/b.txt");
        Files.write(dup.toPath(), latin.getBytes("ISO-8859-1"));
        try (ApkRewriter.Zip z = ApkRewriter.Zip.open(dup)) {
            BuildTestSupport.check(z.hasDuplicates(), "duplicate detected");
            BuildTestSupport.fails("game.unsupportedInstall", () -> ApkRewriter.classify(z, gc.base()), "duplicate member names");
        }
        try (ApkRewriter.Writer w = new ApkRewriter.Writer(new File(work, "w.apk"), ApkRewriter.Progress.NONE)) {
            w.add("a.txt", 8, "1".getBytes());
            BuildTestSupport.fails("game.unsupportedInstall", () -> w.add("a.txt", 8, "2".getBytes()), "writer refuses duplicate names");
        }
        // cancellation
        ApkRewriter.Progress cancel = new ApkRewriter.Progress() { public void bytes(long d) { } public boolean canceled() { return true; } };
        BuildTestSupport.fails("game.cancelled", () -> ApkRewriter.rewrite(new File(fx.stockDir, "base.apk"), gc.base(), fx.moddedManifest, Collections.emptyList(), new File(work, "y.apk"), cancel), "cancel");

        // ---- game-content validation → invalidPack ----
        BuildTestSupport.fails("game.invalidPack", () -> GameContent.parse(mutate(gcBytes, r -> r.put("formatVersion", 2L))), "formatVersion");
        BuildTestSupport.fails("game.invalidPack", () -> GameContent.parse(mutate(gcBytes, r -> apk(r, 0).put("extra", 1L))), "unknown field");
        BuildTestSupport.fails("game.invalidPack", () -> GameContent.parse(mutate(gcBytes, r -> entry(r, 0, 0).put("method", 12L))), "method");
        BuildTestSupport.fails("game.invalidPack", () -> GameContent.parse(mutate(gcBytes, r -> entry(r, 0, 0).put("name", "../x"))), "unsafe name");
        BuildTestSupport.fails("game.invalidPack", () -> GameContent.parse(mutate(gcBytes, r -> entry(r, 0, 0).put("name", "AndroidManifest.xml"))), "base lists the manifest");
        BuildTestSupport.fails("game.invalidPack", () -> GameContent.parse(mutate(gcBytes, r -> entry(r, 0, 0).put("crc32", "XYZ"))), "crc32 format");
        BuildTestSupport.fails("game.invalidPack", () -> GameContent.parse(mutate(gcBytes, r -> Collections.reverse(apks(r)))), "apks sorted by split");
        BuildTestSupport.fails("game.invalidPack", () -> GameContent.parse(gcBytes.length > 2 ? Arrays.copyOf(gcBytes, gcBytes.length - 1) : gcBytes), "not canonical (no trailing newline)");
        Map<String, Object> wrongSplits = fx.signedManifest(); wrongSplits.put("splits", Collections.singletonList("data0"));
        BuildTestSupport.fails("game.invalidPack", () -> gc.checkAgainst(wrongSplits), "manifest splits must equal game-content splits");
        Map<String, Object> wrongEngine = fx.signedManifest(); wrongEngine.put("engine", RebuildFixture.ref3("path", RebuildFixture.ENGINE, "sha256", BuildTestSupport.sha(fx.dex), "size", (long) fx.engine.length));
        BuildTestSupport.fails("game.invalidPack", () -> gc.checkAgainst(wrongEngine), "engine cross-check");

        // ---- ownership profile ----
        for (String p : new String[]{"lib/arm64-v8a/librdrvr.so", "lib/arm64-v8a/libVkLayer_RDR2_raw_worker28.so", "lib/arm64-v8a/libopenxr_loader.so", "classes4.dex", "assets/rdrvr/build.json", "assets/rdrvr/a/b.bin", "assets/licenses/NVIDIA-FXAA-3.11.txt"})
            BuildTestSupport.check(GameContent.ownedPath(p), "owned " + p);
        for (String p : new String[]{"lib/arm64-v8a/librdr.so", "classes.dex", "classes5.dex", "assets/rdrvr/", "assets/rdrvr/../x", "assets/licenses/a/b.txt", "AndroidManifest.xml", "assets/vrmods-hub/revision.json"})
            BuildTestSupport.check(!GameContent.ownedPath(p), "not owned " + p);
        System.out.println("ApkRewriterTest OK (" + BuildTestSupport.passed + " checks)");
    }

    /** The stock base members plus extra ones (index 6 = res/a.png). */
    static List<BuildTestSupport.Member> withExtra(RebuildFixture fx, List<BuildTestSupport.Member> extra) {
        List<BuildTestSupport.Member> l = new ArrayList<>(Arrays.asList(
                BuildTestSupport.deflated("AndroidManifest.xml", fx.stockManifest),
                BuildTestSupport.deflated("META-INF/CERT.RSA", BuildTestSupport.random(20, 900)),
                BuildTestSupport.deflated("META-INF/CERT.SF", BuildTestSupport.random(21, 500)),
                BuildTestSupport.deflated("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n".getBytes()),
                BuildTestSupport.deflated("classes.dex", BuildTestSupport.random(22, 5000)),
                BuildTestSupport.stored(RebuildFixture.ENGINE, fx.engine),
                BuildTestSupport.stored("res/a.png", BuildTestSupport.random(23, 700)),
                BuildTestSupport.deflated("assets/b.txt", "hello world ".repeat(100).getBytes())));
        l.addAll(extra);
        return l;
    }
    static byte[] read(ZipFile z, String n) throws IOException { try (InputStream in = z.getInputStream(z.getEntry(n))) { return in.readAllBytes(); } }
    interface Mutation { void apply(Map<String, Object> root); }
    static byte[] mutate(byte[] gc, Mutation m) throws IOException {
        @SuppressWarnings("unchecked") Map<String, Object> root = (Map<String, Object>) Json.parse(gc);
        m.apply(root);
        return Json.canonical(root);
    }
    @SuppressWarnings("unchecked") static List<Object> apks(Map<String, Object> r) { return (List<Object>) r.get("apks"); }
    @SuppressWarnings("unchecked") static Map<String, Object> apk(Map<String, Object> r, int i) { return (Map<String, Object>) apks(r).get(i); }
    @SuppressWarnings("unchecked") static Map<String, Object> entry(Map<String, Object> r, int a, int e) { return (Map<String, Object>) ((List<Object>) apk(r, a).get("entries")).get(e); }
}
