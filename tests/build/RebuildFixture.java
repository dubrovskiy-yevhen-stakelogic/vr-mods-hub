import java.io.*;
import java.nio.file.Files;
import java.util.*;
import org.vrmods.hub.build.*;

/**
 * A small synthetic RDR-like world for the rebuild tests: a stock set (base + 2 splits, v1-signed names, a STORED ELF engine),
 * a kit-like unsigned recipe (game-content.json, a manifest delta, two gamecode fills) and the expected "kit build" reference set.
 */
final class RebuildFixture {
    static final String PKG = "com.rockstargames.rdr";
    static final long CODE = 63226194L;
    static final String ENGINE = "lib/arm64-v8a/librdr.so";

    final File root, stockDir, recipeDir, referenceDir;
    final byte[] engine, stockManifest, moddedManifest, rdrvrReal, rdrvrHoled, layerReal, layerHoled, openxr, dex, buildJson, license;
    final Map<String, Object> manifest;

    /** Ranges: {vaddr, length}. R2 lies in two PT_LOADs; the first one wins. */
    static final long[][] RANGES = {{0x10010, 16}, {0x20810, 32}, {0x11ff0, 16}};
    static final int[][] RDRVR_DST = {{100, 5000}, {2000}, {7000}};
    static final int[][] LAYER_DST = {{300}, {}, {}};

    RebuildFixture(File root) throws IOException { this(root, null); }

    /** {@code features}: build.json {@code features} of the payload and the kit reference (null = an older kit without). */
    RebuildFixture(File root, List<String> features) throws IOException {
        this.root = root;
        stockDir = new File(root, "stock"); recipeDir = new File(root, "recipe"); referenceDir = new File(root, "reference");
        engine = BuildTestSupport.elf(1, 0x5000);
        stockManifest = BuildTestSupport.random(10, 3000);
        moddedManifest = BuildTestSupport.concat(Arrays.copyOf(stockManifest, 1200), "<mod attributes and strings>".getBytes(), Arrays.copyOfRange(stockManifest, 1200, 3000));
        rdrvrReal = BuildTestSupport.random(2, 8192); layerReal = BuildTestSupport.random(3, 4096);
        for (int r = 0; r < RANGES.length; r++) {
            byte[] bytes = rangeBytes(r);
            for (int d : RDRVR_DST[r]) System.arraycopy(bytes, 0, rdrvrReal, d, bytes.length);
            for (int d : LAYER_DST[r]) System.arraycopy(bytes, 0, layerReal, d, bytes.length);
        }
        rdrvrHoled = rdrvrReal.clone(); layerHoled = layerReal.clone();
        for (int r = 0; r < RANGES.length; r++) {
            for (int d : RDRVR_DST[r]) Arrays.fill(rdrvrHoled, d, d + (int) RANGES[r][1], (byte) 0x5a);
            for (int d : LAYER_DST[r]) Arrays.fill(layerHoled, d, d + (int) RANGES[r][1], (byte) 0x5a);
        }
        openxr = BuildTestSupport.random(4, 3000);
        dex = BuildTestSupport.random(5, 2000);
        license = "Permission is hereby granted ... (test licence text)\n".repeat(20).getBytes();
        String buildId = BuildTestSupport.sha("build".getBytes());
        Map<String, Object> bj = new TreeMap<>();
        bj.put("package", PKG); bj.put("versionCode", CODE); bj.put("modVersion", "0.3.0"); bj.put("buildId", buildId); bj.put("engineSha256", BuildTestSupport.sha(engine));
        if (features != null) bj.put("features", new ArrayList<Object>(features));
        buildJson = Json.canonical(bj);

        // stock set
        BuildTestSupport.zip(new File(stockDir, "base.apk"), Arrays.asList(
                BuildTestSupport.deflated("AndroidManifest.xml", stockManifest),
                BuildTestSupport.deflated("META-INF/CERT.RSA", BuildTestSupport.random(20, 900)),
                BuildTestSupport.deflated("META-INF/CERT.SF", BuildTestSupport.random(21, 500)),
                BuildTestSupport.deflated("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n".getBytes()),
                BuildTestSupport.deflated("classes.dex", BuildTestSupport.random(22, 5000)),
                BuildTestSupport.stored(ENGINE, engine),
                BuildTestSupport.stored("res/a.png", BuildTestSupport.random(23, 700)),
                BuildTestSupport.deflated("assets/b.txt", "hello world ".repeat(100).getBytes())));
        for (String s : new String[]{"data0", "game0"})
            BuildTestSupport.zip(new File(stockDir, "split_" + s + ".apk"), Arrays.asList(
                    BuildTestSupport.deflated("AndroidManifest.xml", BuildTestSupport.random(s.hashCode(), 600)),
                    BuildTestSupport.deflated("META-INF/CERT.RSA", BuildTestSupport.random(30, 900)),
                    BuildTestSupport.deflated("META-INF/CERT.SF", BuildTestSupport.random(31, 500)),
                    BuildTestSupport.deflated("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n".getBytes()),
                    BuildTestSupport.stored("assets/data/" + s + ".rpf", BuildTestSupport.random(s.hashCode() + 1, 9000)),
                    BuildTestSupport.deflated("assets/data/" + s + ".txt", ("split " + s + " ").repeat(50).getBytes()),
                    BuildTestSupport.deflated("stamp-cert-sha256", BuildTestSupport.random(32, 32))));

        // recipe
        File files = new File(recipeDir, "files"); files.mkdirs();
        byte[] gc = BuildHarness.gameContent(stockDir, Arrays.asList("data0", "game0"), PKG, CODE);
        write(files, "game-content.json", gc);
        byte[] delta = BuildTestSupport.delta(stockManifest, moddedManifest);
        String deltaName = "manifest-" + BuildTestSupport.sha(stockManifest).substring(0, 8) + ".delta";
        write(files, deltaName, delta);
        List<Object> entries = new ArrayList<>();
        entries.add(entry("lib/arm64-v8a/librdrvr.so", "files/0000.bin", rdrvrHoled, rdrvrReal, "stored", fill(files, "0000.fill.json", "lib/arm64-v8a/librdrvr.so", rdrvrHoled, rdrvrReal, RDRVR_DST)));
        entries.add(entry("lib/arm64-v8a/libVkLayer_RDR2_raw_worker28.so", "files/0001.bin", layerHoled, layerReal, "stored", fill(files, "0001.fill.json", "lib/arm64-v8a/libVkLayer_RDR2_raw_worker28.so", layerHoled, layerReal, LAYER_DST)));
        entries.add(entry("lib/arm64-v8a/libopenxr_loader.so", "files/0002.bin", openxr, openxr, "stored", null));
        entries.add(entry("classes4.dex", "files/0003.bin", dex, dex, "deflated", null));
        entries.add(entry("assets/rdrvr/build.json", "files/0004.bin", buildJson, buildJson, "deflated", null));
        entries.add(entry("assets/licenses/OpenXR-LICENSE.txt", "files/0005.bin", license, license, "deflated", null));
        String[] sources = {"0000.bin", "0001.bin", "0002.bin", "0003.bin", "0004.bin", "0005.bin"};
        byte[][] data = {rdrvrHoled, layerHoled, openxr, dex, buildJson, license};
        for (int i = 0; i < sources.length; i++) write(files, sources[i], data[i]);

        Map<String, Object> m = new TreeMap<>();
        m.put("schemaVersion", 2L); m.put("kind", "game-build"); m.put("modId", "rdr1"); m.put("version", "0.3.0"); m.put("buildId", buildId);
        m.put("minHubVersionCode", 300L); m.put("packageName", PKG); m.put("baseVersionCode", CODE); m.put("abi", "arm64-v8a"); m.put("engineVariant", "variant-1");
        m.put("engine", ref3("path", ENGINE, "sha256", BuildTestSupport.sha(engine), "size", (long) engine.length));
        m.put("stockSignerSha256", Collections.singletonList(BuildTestSupport.sha("stock".getBytes())));
        m.put("splits", Arrays.asList("data0", "game0"));
        m.put("gameContent", ref3("source", "files/game-content.json", "sha256", BuildTestSupport.sha(gc), "size", (long) gc.length));
        Map<String, Object> d = new TreeMap<>();
        d.put("fromSha256", BuildTestSupport.sha(stockManifest)); d.put("source", "files/" + deltaName); d.put("sha256", BuildTestSupport.sha(delta)); d.put("size", (long) delta.length);
        Map<String, Object> man = new TreeMap<>();
        man.put("sha256", BuildTestSupport.sha(moddedManifest)); man.put("size", (long) moddedManifest.length);
        man.put("acceptInstalled", new ArrayList<>()); man.put("deltas", Collections.singletonList(d));
        m.put("manifest", man);
        m.put("entries", entries);
        write(recipeDir, "manifest.json", Json.canonical(m));
        manifest = m;

        // the "kit build" reference: other order, kit metadata only, no v1 signature files
        List<BuildTestSupport.Member> ref = new ArrayList<>();
        ref.add(BuildTestSupport.stored("lib/arm64-v8a/librdrvr.so", rdrvrReal));
        ref.add(BuildTestSupport.deflated("classes.dex", BuildTestSupport.random(22, 5000)));
        ref.add(BuildTestSupport.stored(ENGINE, engine));
        ref.add(BuildTestSupport.stored("res/a.png", BuildTestSupport.random(23, 700)));
        ref.add(BuildTestSupport.deflated("assets/b.txt", "hello world ".repeat(100).getBytes()));
        ref.add(BuildTestSupport.deflated("AndroidManifest.xml", moddedManifest));
        ref.add(BuildTestSupport.stored("lib/arm64-v8a/libVkLayer_RDR2_raw_worker28.so", layerReal));
        ref.add(BuildTestSupport.stored("lib/arm64-v8a/libopenxr_loader.so", openxr));
        ref.add(BuildTestSupport.deflated("classes4.dex", dex));
        ref.add(BuildTestSupport.deflated("assets/rdrvr/build.json", buildJson));
        ref.add(BuildTestSupport.deflated("assets/licenses/OpenXR-LICENSE.txt", license));
        BuildTestSupport.zip(new File(referenceDir, "base.apk"), ref);
        for (String s : new String[]{"data0", "game0"})
            BuildTestSupport.zip(new File(referenceDir, "split_" + s + ".apk"), Arrays.asList(
                    BuildTestSupport.deflated("AndroidManifest.xml", BuildTestSupport.random(s.hashCode(), 600)),
                    BuildTestSupport.stored("assets/data/" + s + ".rpf", BuildTestSupport.random(s.hashCode() + 1, 9000)),
                    BuildTestSupport.deflated("assets/data/" + s + ".txt", ("split " + s + " ").repeat(50).getBytes())));
    }

    byte[] rangeBytes(int r) {
        int off = BuildTestSupport.elfOffset(RANGES[r][0]);
        return Arrays.copyOfRange(engine, off, off + (int) RANGES[r][1]);
    }
    static Map<String, Object> ref3(String k1, Object v1, String k2, Object v2, String k3, Object v3) {
        Map<String, Object> m = new TreeMap<>(); m.put(k1, v1); m.put(k2, v2); m.put(k3, v3); return m;
    }
    static void write(File dir, String name, byte[] data) throws IOException { dir.mkdirs(); Files.write(new File(dir, name).toPath(), data); }

    private Map<String, Object> fill(File files, String name, String path, byte[] holed, byte[] real, int[][] dst) throws IOException {
        Map<String, Object> f = fillMap(path, holed, real, dst);
        byte[] bytes = Json.canonical(f);
        write(files, name, bytes);
        return ref3("source", "files/" + name, "sha256", BuildTestSupport.sha(bytes), "size", (long) bytes.length);
    }
    Map<String, Object> fillMap(String path, byte[] holed, byte[] real, int[][] dst) {
        List<Object> ranges = new ArrayList<>();
        List<Integer> order = new ArrayList<>();
        for (int r = 0; r < RANGES.length; r++) if (dst[r].length > 0) order.add(r);
        order.sort(Comparator.comparingInt(r -> dst[r][0]));
        for (int r : order) {
            Map<String, Object> x = new TreeMap<>();
            List<Object> d = new ArrayList<>(); for (int v : dst[r]) d.add((long) v);
            x.put("dst", d); x.put("id", "Range_" + r); x.put("length", RANGES[r][1]); x.put("sha256", BuildTestSupport.sha(rangeBytes(r))); x.put("vaddr", RANGES[r][0]);
            ranges.add(x);
        }
        Map<String, Object> f = new TreeMap<>();
        f.put("engine", ref3("path", ENGINE, "sha256", BuildTestSupport.sha(engine), "size", (long) engine.length));
        f.put("formatVersion", 1L);
        f.put("ranges", ranges);
        Map<String, Object> t = new TreeMap<>();
        t.put("holedSha256", BuildTestSupport.sha(holed)); t.put("path", path); t.put("sha256", BuildTestSupport.sha(real)); t.put("size", (long) real.length);
        f.put("target", t);
        return f;
    }
    private static Map<String, Object> entry(String path, String source, byte[] src, byte[] fin, String method, Map<String, Object> fill) {
        Map<String, Object> e = new TreeMap<>();
        e.put("path", path); e.put("source", source); e.put("sha256", BuildTestSupport.sha(fin)); e.put("size", (long) fin.length); e.put("method", method);
        if (fill != null) { e.put("sourceSha256", BuildTestSupport.sha(src)); e.put("fill", fill); }
        return e;
    }
    /** The manifest with the signer's fields, as the Hub sees it after RecipePack. */
    Map<String, Object> signedManifest() {
        Map<String, Object> m = new TreeMap<>(manifest); m.put("keyId", "test-authority"); m.put("sequence", 5L); return m;
    }
}
