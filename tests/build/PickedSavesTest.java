import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import org.vrmods.hub.build.*;

/** The Documents save list and the APK import index (docs/GAME-BUILD-PACK.md section 14): parse, choose, validate, importTxt, confirm. */
public final class PickedSavesTest {
    static final byte[] S0 = BuildTestSupport.random(90, 3000), S1 = BuildTestSupport.random(91, 2500);
    static final String RUN = "20261118-120000-0a1b2c3d";

    public static void main(String[] args) throws Exception {
        File work = BuildTestSupport.fresh(new File(args.length > 0 ? args[0] : "work"), "build-tests-picked");

        // ---- parse
        PickedSaves.SaveList l = PickedSaves.parse(list(1800000100L, "-", "none", line("files/RDR2SAVE0.SAV", S0), line("files/RDR2SAVE1.SAV", S1)));
        BuildTestSupport.check(l != null, "a valid list parses");
        BuildTestSupport.eq(l.written, 1800000100L, "written");
        BuildTestSupport.eq(l.saves.size(), 2, "two saves");
        BuildTestSupport.eq(l.saves.get(0).flat, "files__RDR2SAVE0.SAV", "flat name");
        BuildTestSupport.eq(l.saves.get(1).sha256, BuildTestSupport.sha(S1), "sha");
        BuildTestSupport.eq(l.apkImportId + "/" + l.apkImportState, "-/none", "apkImport");
        BuildTestSupport.check(PickedSaves.parse(list(1, RUN, "imported", line("files/RDR2EXTRAS.SAV", S0)).replace("\n", "\r\n")) != null, "CRLF and RDR2EXTRAS accepted");
        BuildTestSupport.check(PickedSaves.parse(list(1, "-", "none", line("files/RDR2SAVE0.SAV", S0)).replace("end\t", "futureKey\tx\nend\t")) != null, "an unknown later key is ignored");
        String good = list(1, "-", "none", line("files/RDR2SAVE0.SAV", S0));
        Map<String, String> refused = new LinkedHashMap<>();
        refused.put("missing end", good.replace("end\t1\n", ""));
        refused.put("wrong count", good.replace("end\t1", "end\t2"));
        refused.put("bad sha", good.replace(BuildTestSupport.sha(S0), BuildTestSupport.sha(S0).substring(1) + "X"));
        refused.put("upper-case sha", good.replace(BuildTestSupport.sha(S0), BuildTestSupport.sha(S0).toUpperCase(Locale.ROOT)));
        refused.put("dot-dot", list(1, "-", "none", line("../RDR2SAVE0.SAV", S0)));
        refused.put("no folder (no __)", list(1, "-", "none", line("RDR2SAVE0.SAV", S0)));
        refused.put("two levels", list(1, "-", "none", line("files/x/RDR2SAVE0.SAV", S0)));
        refused.put("two __", list(1, "-", "none", line("a__b/RDR2SAVE0.SAV", S0)));
        refused.put("not an RDR save", list(1, "-", "none", line("files/OTHER.SAV", S0)));
        refused.put("not .SAV", list(1, "-", "none", line("files/RDR2SAVE0.BAK", S0)));
        refused.put("duplicate", list(1, "-", "none", line("files/RDR2SAVE0.SAV", S0), line("files/RDR2SAVE0.SAV", S0)));
        refused.put("duplicate other case", list(1, "-", "none", line("files/RDR2SAVE0.SAV", S0), line("files/rdr2save0.sav", S0)));
        refused.put("no header", good.replace(PickedSaves.LIST_HEADER + "\n", ""));
        refused.put("no saves", list(1, "-", "none"));
        refused.put("zero size", good.replace("\t3000\t", "\t0\t"));
        refused.put("too large", good.replace("\t3000\t", "\t" + (65L << 20) + "\t"));
        refused.put("bad apkImport id", list(1, "x", "imported", line("files/RDR2SAVE0.SAV", S0)));
        refused.put("bad apkImport state", list(1, RUN, "maybe", line("files/RDR2SAVE0.SAV", S0)));
        refused.put("line after end", good + "save\tfiles/RDR2SAVE1.SAV\t1\t1\t" + BuildTestSupport.sha(S1) + "\n");
        refused.put("written twice", good.replace("written\t1\n", "written\t1\nwritten\t2\n"));
        refused.put("upper-case key", good.replace("end\t", "Junk\tx\nend\t"));
        String[] many = new String[33];
        for (int i = 0; i < many.length; i++) many[i] = line("d" + i + "/RDR2SAVE0.SAV", S0);
        refused.put("more than 32 saves", list(1, "-", "none", many));
        String[] big = new String[5];
        for (int i = 0; i < big.length; i++) big[i] = "save\td" + i + "/RDR2SAVE0.SAV\t" + (60L << 20) + "\t1\t" + BuildTestSupport.sha(S0);
        refused.put("more than 256 MiB", list(1, "-", "none", big));
        for (Map.Entry<String, String> e : refused.entrySet()) BuildTestSupport.check(PickedSaves.parse(e.getValue()) == null, "refused: " + e.getKey());
        BuildTestSupport.check(PickedSaves.parse(null) == null, "null text");

        // ---- choose: newest written whose listed files are present with the listed sizes
        Map<String, Long> both = new HashMap<>(); both.put("files__RDR2SAVE0.SAV", (long) S0.length); both.put("files__RDR2SAVE1.SAV", (long) S1.length);
        String older = list(100, "-", "none", line("files/RDR2SAVE0.SAV", S0), line("files/RDR2SAVE1.SAV", S1));
        String newer = list(200, "-", "none", line("files/RDR2SAVE0.SAV", S0), line("files/RDR2SAVE1.SAV", S1));
        PickedSaves.Choice c = PickedSaves.choose(Arrays.asList(new PickedSaves.Candidate("", older, both), new PickedSaves.Candidate("set-2", newer, both)));
        BuildTestSupport.eq(c.set + "/" + c.list.written, "set-2/200", "the newest set wins");
        Map<String, Long> short1 = new HashMap<>(both); short1.put("files__RDR2SAVE1.SAV", 10L);
        c = PickedSaves.choose(Arrays.asList(new PickedSaves.Candidate("", older, both), new PickedSaves.Candidate("set-2", newer, short1)));
        BuildTestSupport.eq(c.set, "", "a newer set with a file of another size is skipped");
        Map<String, Long> missing1 = new HashMap<>(both); missing1.remove("files__RDR2SAVE1.SAV");
        c = PickedSaves.choose(Arrays.asList(new PickedSaves.Candidate("", older, missing1), new PickedSaves.Candidate("set-2", "garbage", both)));
        BuildTestSupport.check(c == null, "no usable set");
        c = PickedSaves.choose(Arrays.asList(new PickedSaves.Candidate("", newer, both), new PickedSaves.Candidate("set-2", newer, both)));
        BuildTestSupport.eq(c.set, "", "a tie keeps the earlier set");

        // ---- validate a copied set
        File dir = new File(work, "picked"); dir.mkdirs();
        Files.write(new File(dir, "files__RDR2SAVE0.SAV").toPath(), S0);
        Files.write(new File(dir, "files__RDR2SAVE1.SAV").toPath(), S1);
        Files.write(new File(dir, PickedSaves.LIST).toPath(), newer.getBytes(StandardCharsets.US_ASCII));
        List<SaveBridge.FileInfo> files = PickedSaves.validate(dir);
        BuildTestSupport.eq(files.size(), 2, "validate: two saves");
        BuildTestSupport.eq(files.get(0).rel + "|" + files.get(0).sha256, "save-export/files__RDR2SAVE0.SAV|" + BuildTestSupport.sha(S0), "validate: save-export rel and sha");
        BuildTestSupport.check(files.get(0).isSave(), "validate: entries are saves");
        byte[] changed = S1.clone(); changed[7] ^= 1;
        Files.write(new File(dir, "files__RDR2SAVE1.SAV").toPath(), changed);
        BuildTestSupport.fails("game.savesFolderInvalid", () -> PickedSaves.validate(dir), "validate: a changed byte");
        Files.write(new File(dir, "files__RDR2SAVE1.SAV").toPath(), Arrays.copyOf(S1, S1.length - 1));
        BuildTestSupport.fails("game.savesFolderInvalid", () -> PickedSaves.validate(dir), "validate: another size");
        new File(dir, "files__RDR2SAVE1.SAV").delete();
        BuildTestSupport.fails("game.savesFolderInvalid", () -> PickedSaves.validate(dir), "validate: a missing file");
        new File(dir, PickedSaves.LIST).delete();
        BuildTestSupport.fails("game.savesFolderInvalid", () -> PickedSaves.validate(dir), "validate: no list");

        // ---- importTxt: canonical bytes, sorted by name
        List<SaveBridge.FileInfo> backed = Arrays.asList(
                new SaveBridge.FileInfo("save-export/files__RDR2SAVE1.SAV", S1.length, 5, BuildTestSupport.sha(S1)),
                new SaveBridge.FileInfo("vr.cfg", 3, 5, BuildTestSupport.sha(new byte[]{1})),
                new SaveBridge.FileInfo("save-export/files__RDR2SAVE0.SAV", S0.length, 5, BuildTestSupport.sha(S0)));
        String txt = new String(PickedSaves.importTxt(RUN, backed), StandardCharsets.US_ASCII);
        BuildTestSupport.eq(txt, "# rdrvr apk save import v1\nid\t" + RUN + "\nsave\tfiles__RDR2SAVE0.SAV\t3000\t" + BuildTestSupport.sha(S0)
                + "\nsave\tfiles__RDR2SAVE1.SAV\t2500\t" + BuildTestSupport.sha(S1) + "\n", "import.txt canonical bytes (configs left out)");
        BuildTestSupport.check(Arrays.equals(PickedSaves.importTxt(RUN, backed), PickedSaves.importTxt(RUN, Arrays.asList(backed.get(2), backed.get(0)))), "import.txt independent of the input order");
        try { PickedSaves.importTxt("bad", backed); throw new AssertionError("bad runId accepted"); } catch (IllegalArgumentException expected) { BuildTestSupport.passed++; }
        try { PickedSaves.importTxt(RUN, Collections.singletonList(new SaveBridge.FileInfo("save-export/evil.SAV", 3, 0, BuildTestSupport.sha(S0)))); throw new AssertionError("bad name accepted"); }
        catch (IllegalArgumentException expected) { BuildTestSupport.passed++; }
        BuildTestSupport.check(PickedSaves.validName("files__RDR2SAVE12.SAV") && PickedSaves.validName("files__rdr2extras.sav"), "valid names");
        BuildTestSupport.check(!PickedSaves.validName("files__RDR2SAVE123.SAV") && !PickedSaves.validName("__RDR2SAVE0.SAV") && !PickedSaves.validName("a b__RDR2SAVE0.SAV"), "invalid names");

        // ---- confirm
        long installedAt = 1800000150_000L;
        List<SaveBridge.FileInfo> saves = Arrays.asList(backed.get(0), backed.get(2));
        BuildTestSupport.eq(PickedSaves.confirm(list(1800000200L, RUN, "imported", line("files/RDR2SAVE0.SAV", S1)), saves, RUN, installedAt), "done", "confirm: this run's APK import reported imported");
        BuildTestSupport.eq(PickedSaves.confirm(list(1800000200L, "-", "none", line("files/RDR2SAVE0.SAV", S0), line("files/RDR2SAVE1.SAV", S1)), saves, RUN, installedAt), "done", "confirm: every backed save listed with its hash");
        BuildTestSupport.eq(PickedSaves.confirm(list(1800000100L, RUN, "imported", line("files/RDR2SAVE0.SAV", S0)), saves, RUN, installedAt), "wait", "confirm: a list older than the install");
        BuildTestSupport.eq(PickedSaves.confirm("", saves, RUN, installedAt), "wait", "confirm: no list");
        BuildTestSupport.eq(PickedSaves.confirm(list(1800000200L, "-", "none", line("files/RDR2SAVE0.SAV", S0)), saves, RUN, installedAt), "wait", "confirm: a backed save not listed yet");
        BuildTestSupport.eq(PickedSaves.confirm(list(1800000200L, RUN, "skipped", line("files/RDR2SAVE0.SAV", S0), line("files/RDR2SAVE1.SAV", S1)), saves, RUN, installedAt), "mismatch", "confirm: skipped for this run");
        BuildTestSupport.eq(PickedSaves.confirm(list(1800000200L, RUN, "failed", line("files/RDR2SAVE0.SAV", S0)), saves, RUN, installedAt), "mismatch", "confirm: failed for this run");
        BuildTestSupport.eq(PickedSaves.confirm(list(1800000200L, "-", "none", line("files/RDR2SAVE0.SAV", S1), line("files/RDR2SAVE1.SAV", S1)), saves, RUN, installedAt), "mismatch", "confirm: a hash differs");
        BuildTestSupport.eq(PickedSaves.confirm(list(1800000200L, "20261118-120000-ffffffff", "imported", line("files/RDR2SAVE0.SAV", S0), line("files/RDR2SAVE1.SAV", S1)), saves, RUN, installedAt), "done", "confirm: another run's import, hashes equal");
        System.out.println("PASS " + BuildTestSupport.passed + " PickedSaves checks");
    }

    static String line(String rel, byte[] data) { return "save\t" + rel + "\t" + data.length + "\t1700000000\t" + BuildTestSupport.sha(data); }
    static String list(long written, String id, String state, String... saves) {
        StringBuilder b = new StringBuilder(PickedSaves.LIST_HEADER + "\nwritten\t" + written + "\nbuild\thost\napkImport\t" + id + "\t" + state + "\n");
        for (String s : saves) b.append(s).append('\n');
        return b.append("end\t").append(saves.length).append('\n').toString();
    }
}
