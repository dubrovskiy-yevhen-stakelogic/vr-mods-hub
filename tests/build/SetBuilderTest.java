import java.io.*;
import java.nio.file.Files;
import java.util.*;
import org.vrmods.hub.build.*;

/** End-to-end set rebuild on synthetic fixtures: stock → set (flow a), installed → base (flow b), resume, failures, the harness CLI. */
public final class SetBuilderTest {
    public static void main(String[] args) throws Exception {
        File work = BuildTestSupport.fresh(new File(args.length > 0 ? args[0] : "work"), "build-tests-set");
        File keys = new File(args.length > 0 ? args[0] : "work");
        RebuildFixture fx = new RebuildFixture(new File(work, "fx"));
        BuildTestSupport.TestKey key = BuildTestSupport.testKey(keys, "hubkey");
        BuildTestSupport.TestKey other = BuildTestSupport.testKey(keys, "otherkey");
        SetBuilder.PackFiles files = SetBuilder.PackFiles.directory(fx.recipeDir);
        List<String> splits = Arrays.asList("data0", "game0");

        // ---- flow a: the stock set → a full signed set equal to the kit reference ----
        File out = new File(work, "set");
        SetBuilder.Options opt = new SetBuilder.Options(); opt.deepVerify = true;
        List<String> phases = new ArrayList<>();
        opt.listener = listener(phases, false);
        SetBuilder b = new SetBuilder(fx.signedManifest(), files, SetBuilder.inputSet(fx.stockDir, splits), out, key.key, key.chain, opt);
        List<SetBuilder.ApkResult> set = b.buildAll();
        BuildTestSupport.eq(set.size(), 3, "base + 2 splits");
        for (SetBuilder.ApkResult r : set) {
            BuildTestSupport.check(!r.reused, "fresh build " + r.split);
            BuildTestSupport.eq(ApkSigning.verify(r.file), key.sha, "signer is the job key " + r.split);
            BuildTestSupport.check(SetBuilder.isValid(r.file), ".sha256 written " + r.split);
            BuildTestSupport.eq(r.sha256, BuildTestSupport.sha(Files.readAllBytes(r.file.toPath())), "result hash " + r.split);
        }
        BuildTestSupport.check(BuildHarness.compare(out, fx.referenceDir, true), "output equals the kit reference (full compare)");
        BuildTestSupport.check(phases.contains("base:fill lib/arm64-v8a/librdrvr.so") && phases.contains("base:fill lib/arm64-v8a/libVkLayer_RDR2_raw_worker28.so"), "both fills ran");
        File[] tmp = new File(out, "tmp").listFiles();
        BuildTestSupport.check(tmp == null || tmp.length == 0, "temporary files removed");
        try (ApkRewriter.Zip z = ApkRewriter.Zip.open(new File(out, "base.apk"))) {
            List<String> names = new ArrayList<>(); for (ApkRewriter.Zip.Entry e : z.entries) names.add(e.name);
            BuildTestSupport.eq(names.get(0), "AndroidManifest.xml", "manifest first");
            BuildTestSupport.eq(names.get(names.size() - 1), "assets/vrmods-hub/revision.json", "revision.json last");
            BuildTestSupport.eq(names.subList(names.size() - 7, names.size() - 1), Arrays.asList("lib/arm64-v8a/librdrvr.so", "lib/arm64-v8a/libVkLayer_RDR2_raw_worker28.so",
                    "lib/arm64-v8a/libopenxr_loader.so", "classes4.dex", "assets/rdrvr/build.json", "assets/licenses/OpenXR-LICENSE.txt"), "payload in manifest order");
            BuildTestSupport.check(!names.contains("META-INF/CERT.SF"), "v1 files dropped");
            for (String so : new String[]{"lib/arm64-v8a/librdrvr.so", "lib/arm64-v8a/libopenxr_loader.so", RebuildFixture.ENGINE})
                BuildTestSupport.eq(z.dataStart(z.entry(so)) % 16384, 0L, "16 KiB aligned " + so);
            @SuppressWarnings("unchecked") Map<String, Object> rev = (Map<String, Object>) Json.parseCanonical(z.readSmall(z.entry("assets/vrmods-hub/revision.json"), 65536));
            BuildTestSupport.eq(rev.get("sequence"), 5L, "revision sequence");
            BuildTestSupport.eq(rev.get("authority"), "test-authority", "revision authority");
            BuildTestSupport.eq(rev.get("modVersion"), "0.3.0", "revision modVersion");
            BuildTestSupport.eq(rev.get("engineSha256"), BuildTestSupport.sha(fx.engine), "revision engine");
            BuildTestSupport.eq(rev.get("schemaVersion"), 1L, "revision schema");
        }

        // ---- resume: valid APKs are reused; a broken .sha256 or APK is rebuilt ----
        phases.clear();
        List<SetBuilder.ApkResult> again = new SetBuilder(fx.signedManifest(), files, SetBuilder.inputSet(fx.stockDir, splits), out, key.key, key.chain, opt).buildAll();
        for (SetBuilder.ApkResult r : again) BuildTestSupport.check(r.reused, "reused " + r.split);
        Files.write(new File(out, "split_game0.apk.sha256").toPath(), "0000\n".getBytes());
        try (RandomAccessFile f = new RandomAccessFile(new File(out, "split_data0.apk"), "rw")) { f.seek(100); f.write(f.read() ^ 1); }
        again = new SetBuilder(fx.signedManifest(), files, SetBuilder.inputSet(fx.stockDir, splits), out, key.key, key.chain, opt).buildAll();
        BuildTestSupport.check(again.get(0).reused && !again.get(1).reused && !again.get(2).reused, "only the broken splits are rebuilt");
        // a set signed with another key is not reused
        List<SetBuilder.ApkResult> otherKey = new SetBuilder(fx.signedManifest(), files, SetBuilder.inputSet(fx.stockDir, splits), out, other.key, other.chain, opt).buildAll();
        for (SetBuilder.ApkResult r : otherKey) { BuildTestSupport.check(!r.reused, "other key rebuilds " + r.split); BuildTestSupport.eq(ApkSigning.verify(r.file), other.sha, "other signer " + r.split); }

        // ---- flow b: rebuild the base from the INSTALLED (Hub-signed, aligned) base with a newer sequence ----
        File installed = new File(work, "installed"); installed.mkdirs();
        for (SetBuilder.ApkResult r : set) Files.copy(new File(out, r.fileName()).toPath(), new File(installed, r.fileName()).toPath());
        Map<String, Object> next = fx.signedManifest(); next.put("sequence", 6L);
        File outB = new File(work, "set-b");
        SetBuilder.ApkResult base = new SetBuilder(next, files, SetBuilder.inputSet(installed, splits), outB, other.key, other.chain, opt).buildBase();
        BuildTestSupport.eq(ApkSigning.verify(base.file), other.sha, "flow b base signed");
        Files.copy(new File(out, "split_data0.apk").toPath(), new File(outB, "split_data0.apk").toPath());
        Files.copy(new File(out, "split_game0.apk").toPath(), new File(outB, "split_game0.apk").toPath());
        BuildTestSupport.check(BuildHarness.compare(outB, fx.referenceDir, true), "flow b output equals the reference (engine read through aligned local headers)");

        // ---- failures ----
        // unknown installed manifest
        File oddSet = copySet(fx.stockDir, new File(work, "odd"), splits);
        replaceBaseEntry(fx, new File(oddSet, "base.apk"), "AndroidManifest.xml", BuildTestSupport.random(99, 3000));
        BuildTestSupport.fails("game.unsupportedInstall", () -> new SetBuilder(fx.signedManifest(), files, SetBuilder.inputSet(oddSet, splits), new File(work, "o1"), key.key, key.chain, opt).buildBase(), "unknown manifest");
        // an engine with other range bytes
        File patched = copySet(fx.stockDir, new File(work, "patched"), splits);
        byte[] engine = fx.engine.clone(); engine[0x3810] ^= 1;
        replaceBaseEntry(fx, new File(patched, "base.apk"), RebuildFixture.ENGINE, engine);
        BuildTestSupport.fails("game.engineMismatch", () -> new SetBuilder(fx.signedManifest(), files, SetBuilder.inputSet(patched, splits), new File(work, "o2"), key.key, key.chain, opt).buildBase(), "engine range differs");
        // the engine is also proved by the stream check: a byte outside every range → contentMismatch
        File patched2 = copySet(fx.stockDir, new File(work, "patched2"), splits);
        byte[] engine2 = fx.engine.clone(); engine2[0x4ff0] ^= 1;
        replaceBaseEntry(fx, new File(patched2, "base.apk"), RebuildFixture.ENGINE, engine2);
        BuildTestSupport.fails("game.contentMismatch", () -> new SetBuilder(fx.signedManifest(), files, SetBuilder.inputSet(patched2, splits), new File(work, "o3"), key.key, key.chain, opt).buildBase(), "engine stream check");
        // a corrupted pack file → invalidPack
        File badRecipe = new File(work, "bad-recipe"); copyTree(fx.recipeDir, badRecipe);
        byte[] dex = Files.readAllBytes(new File(badRecipe, "files/0003.bin").toPath()); dex[0] ^= 1; Files.write(new File(badRecipe, "files/0003.bin").toPath(), dex);
        BuildTestSupport.fails("game.invalidPack", () -> new SetBuilder(fx.signedManifest(), SetBuilder.PackFiles.directory(badRecipe), SetBuilder.inputSet(fx.stockDir, splits), new File(work, "o4"), key.key, key.chain, opt).buildBase(), "payload hash");
        // a missing split in the input set
        File noSplit = copySet(fx.stockDir, new File(work, "nosplit"), splits); Files.delete(new File(noSplit, "split_game0.apk").toPath());
        BuildTestSupport.fails("game.unsupportedInstall", () -> new SetBuilder(fx.signedManifest(), files, SetBuilder.inputSet(noSplit, splits), new File(work, "o5"), key.key, key.chain, opt), "missing split file");
        // a payload entry outside the ownership profile
        Map<String, Object> bad = fx.signedManifest();
        @SuppressWarnings("unchecked") List<Object> entries = new ArrayList<>((List<Object>) bad.get("entries"));
        @SuppressWarnings("unchecked") Map<String, Object> e0 = new TreeMap<>((Map<String, Object>) entries.get(3)); e0.put("path", "classes.dex"); entries.set(3, e0); bad.put("entries", entries);
        BuildTestSupport.fails("game.invalidPack", () -> new SetBuilder(bad, files, SetBuilder.inputSet(fx.stockDir, splits), new File(work, "o6"), key.key, key.chain, opt), "payload path outside the profile");
        // cancellation
        SetBuilder.Options cancel = new SetBuilder.Options(); cancel.listener = listener(new ArrayList<>(), true);
        BuildTestSupport.fails("game.cancelled", () -> new SetBuilder(fx.signedManifest(), files, SetBuilder.inputSet(fx.stockDir, splits), new File(work, "o7"), key.key, key.chain, cancel).buildAll(), "cancel");

        // ---- section 14: the Hub's save imports in the base (flow c1) ----
        byte[] s0 = BuildTestSupport.random(80, 4000), s1 = BuildTestSupport.random(81, 2000);
        String runId = "20261118-120000-0a1b2c3d";
        List<SaveBridge.FileInfo> saves = Arrays.asList(new SaveBridge.FileInfo("save-export/files__RDR2SAVE1.SAV", s1.length, 0, BuildTestSupport.sha(s1)),
                new SaveBridge.FileInfo("save-export/files__RDR2SAVE0.SAV", s0.length, 0, BuildTestSupport.sha(s0)));
        byte[] index = PickedSaves.importTxt(runId, saves);
        String save0 = RecipePack.HUB_RESERVED + "files__RDR2SAVE0.SAV", save1 = RecipePack.HUB_RESERVED + "files__RDR2SAVE1.SAV";
        // given unsorted on purpose: the builder sorts a copy
        List<ApkRewriter.Added> imports = Arrays.asList(ApkRewriter.bytes(save1, 8, s1), ApkRewriter.bytes(PickedSaves.IMPORT_TXT, 8, index), ApkRewriter.bytes(save0, 8, s0));
        SetBuilder.Options so = new SetBuilder.Options(); so.saveImports = imports;
        File outS = new File(work, "set-saves"), outS2 = new File(work, "set-saves-2");
        SetBuilder.ApkResult packed = new SetBuilder(fx.signedManifest(), files, SetBuilder.inputSet(fx.stockDir, splits), outS, key.key, key.chain, so).buildBase();
        try (ApkRewriter.Zip z = ApkRewriter.Zip.open(packed.file)) {
            List<String> names = new ArrayList<>(); for (ApkRewriter.Zip.Entry e : z.entries) names.add(e.name);
            BuildTestSupport.eq(names.subList(names.size() - 5, names.size()), Arrays.asList("assets/licenses/OpenXR-LICENSE.txt", save0, save1, PickedSaves.IMPORT_TXT,
                    "assets/vrmods-hub/revision.json"), "order: payload, then the save imports by name, then revision.json");
            for (String n : new String[]{save0, save1, PickedSaves.IMPORT_TXT}) BuildTestSupport.eq(z.entry(n).method, 8, "save import deflated " + n);
            BuildTestSupport.check(Arrays.equals(z.readSmall(z.entry(save0), 1 << 20), s0) && Arrays.equals(z.readSmall(z.entry(PickedSaves.IMPORT_TXT), 1 << 20), index), "save import bytes");
        }
        BuildTestSupport.check(new String(index, "US-ASCII").startsWith("# rdrvr apk save import v1\nid\t" + runId + "\nsave\tfiles__RDR2SAVE0.SAV\t4000\t"), "import.txt canonical, sorted by name");
        SetBuilder.ApkResult packed2 = new SetBuilder(fx.signedManifest(), files, SetBuilder.inputSet(fx.stockDir, splits), outS2, key.key, key.chain, so).buildBase();
        BuildTestSupport.check(Arrays.equals(Files.readAllBytes(packed.file.toPath()), Files.readAllBytes(packed2.file.toPath())), "two builds with the same saves are byte-identical");
        BuildTestSupport.check(new SetBuilder(fx.signedManifest(), files, SetBuilder.inputSet(fx.stockDir, splits), outS, key.key, key.chain, so).buildBase().reused, "same save imports: base reused");
        byte[] s0b = BuildTestSupport.random(82, 4000);
        SetBuilder.Options other0 = new SetBuilder.Options();
        List<SaveBridge.FileInfo> saves2 = Arrays.asList(saves.get(0), new SaveBridge.FileInfo("save-export/files__RDR2SAVE0.SAV", s0b.length, 0, BuildTestSupport.sha(s0b)));
        other0.saveImports = Arrays.asList(ApkRewriter.bytes(PickedSaves.IMPORT_TXT, 8, PickedSaves.importTxt(runId, saves2)), ApkRewriter.bytes(save0, 8, s0b), ApkRewriter.bytes(save1, 8, s1));
        SetBuilder.ApkResult repacked = new SetBuilder(fx.signedManifest(), files, SetBuilder.inputSet(fx.stockDir, splits), outS, key.key, key.chain, other0).buildBase();
        BuildTestSupport.check(!repacked.reused, "other save imports: the base is rebuilt");
        try (ApkRewriter.Zip z = ApkRewriter.Zip.open(repacked.file)) { BuildTestSupport.check(Arrays.equals(z.readSmall(z.entry(save0), 1 << 20), s0b), "rebuilt with the newer save"); }
        SetBuilder.ApkResult plain = new SetBuilder(fx.signedManifest(), files, SetBuilder.inputSet(fx.stockDir, splits), outS, key.key, key.chain, new SetBuilder.Options()).buildBase();
        BuildTestSupport.check(!plain.reused, "no save imports: a packed base is not reused");
        try (ApkRewriter.Zip z = ApkRewriter.Zip.open(plain.file)) { for (ApkRewriter.Zip.Entry e : z.entries) BuildTestSupport.check(!RecipePack.hubReserved(e.name), "plain base has no save import " + e.name); }
        BuildTestSupport.check(new SetBuilder(fx.signedManifest(), files, SetBuilder.inputSet(fx.stockDir, splits), outS, key.key, key.chain, new SetBuilder.Options()).buildBase().reused, "plain base reused without save imports");
        // refusals
        Object[][] badImports = {
                {"bad name", Arrays.asList(ApkRewriter.bytes(PickedSaves.IMPORT_TXT, 8, index), ApkRewriter.bytes(RecipePack.HUB_RESERVED + "evil.txt", 8, s0))},
                {"two __", Arrays.asList(ApkRewriter.bytes(PickedSaves.IMPORT_TXT, 8, index), ApkRewriter.bytes(RecipePack.HUB_RESERVED + "a__b__RDR2SAVE0.SAV", 8, s0))},
                {"clash with a payload path", Arrays.asList(ApkRewriter.bytes(PickedSaves.IMPORT_TXT, 8, index), ApkRewriter.bytes("assets/rdrvr/build.json", 8, s0))},
                {"stored", Arrays.asList(ApkRewriter.bytes(PickedSaves.IMPORT_TXT, 8, index), ApkRewriter.bytes(save0, 0, s0))},
                {"duplicate", Arrays.asList(ApkRewriter.bytes(PickedSaves.IMPORT_TXT, 8, index), ApkRewriter.bytes(save0, 8, s0), ApkRewriter.bytes(save0, 8, s0))},
                {"no import.txt", Arrays.asList(ApkRewriter.bytes(save0, 8, s0))}};
        for (Object[] badCase : badImports) {
            SetBuilder.Options o = new SetBuilder.Options();
            @SuppressWarnings("unchecked") List<ApkRewriter.Added> l = (List<ApkRewriter.Added>) badCase[1];
            o.saveImports = l;
            BuildTestSupport.fails("game.invalidPack", () -> new SetBuilder(fx.signedManifest(), files, SetBuilder.inputSet(fx.stockDir, splits), new File(work, "o8"), key.key, key.chain, o), "save imports: " + badCase[0]);
        }
        Map<String, Object> reserved = fx.signedManifest();
        @SuppressWarnings("unchecked") List<Object> rEntries = new ArrayList<>((List<Object>) reserved.get("entries"));
        @SuppressWarnings("unchecked") Map<String, Object> r3 = new TreeMap<>((Map<String, Object>) rEntries.get(3)); r3.put("path", save0); rEntries.set(3, r3); reserved.put("entries", rEntries);
        BuildTestSupport.fails("game.invalidPack", () -> new SetBuilder(reserved, files, SetBuilder.inputSet(fx.stockDir, splits), new File(work, "o9"), key.key, key.chain, opt), "payload entry under the Hub-reserved prefix");

        // ---- the harness CLI path (recipe without keyId/sequence, password from a file) ----
        File pass = new File(keys, "build-test-hubkey.password");
        Files.write(pass.toPath(), "test-only-hubkey".getBytes());
        Map<String, String> a = new HashMap<>();
        a.put("input", fx.stockDir.getPath()); a.put("recipe", fx.recipeDir.getPath()); a.put("keystore", new File(keys, "build-test-hubkey.p12").getPath());
        a.put("storepass-file", pass.getPath()); a.put("out", new File(work, "harness-out").getPath()); a.put("reference", fx.referenceDir.getPath()); a.put("compare", "full"); a.put("deep", "true");
        BuildTestSupport.eq(BuildHarness.build(a), 0, "harness build + compare");
        BuildTestSupport.check(Arrays.equals(BuildHarness.gameContent(fx.stockDir, splits, RebuildFixture.PKG, RebuildFixture.CODE),
                Files.readAllBytes(new File(fx.recipeDir, "files/game-content.json").toPath())), "harness game-content is deterministic");
        System.out.println("SetBuilderTest OK (" + BuildTestSupport.passed + " checks)");
    }

    static SetBuilder.Listener listener(List<String> phases, boolean cancel) {
        return new SetBuilder.Listener() {
            public void phase(String split, String phase) { phases.add(split + ":" + phase); }
            public void bytes(long delta) { }
            public boolean canceled() { return cancel; }
        };
    }
    static File copySet(File from, File to, List<String> splits) throws IOException {
        to.mkdirs();
        Files.copy(new File(from, "base.apk").toPath(), new File(to, "base.apk").toPath());
        for (String s : splits) Files.copy(new File(from, "split_" + s + ".apk").toPath(), new File(to, "split_" + s + ".apk").toPath());
        return to;
    }
    static void copyTree(File from, File to) throws IOException {
        if (from.isDirectory()) { to.mkdirs(); for (File c : Objects.requireNonNull(from.listFiles())) copyTree(c, new File(to, c.getName())); }
        else Files.copy(from.toPath(), to.toPath());
    }
    /** Rewrites a stock-like base with one member replaced (same order, same methods). */
    static void replaceBaseEntry(RebuildFixture fx, File apk, String name, byte[] data) throws IOException {
        List<BuildTestSupport.Member> members = ApkRewriterTest.withExtra(fx, Collections.emptyList());
        for (int i = 0; i < members.size(); i++) if (members.get(i).name.equals(name))
            members.set(i, members.get(i).stored ? BuildTestSupport.stored(name, data) : BuildTestSupport.deflated(name, data));
        BuildTestSupport.zip(apk, members);
    }
}
