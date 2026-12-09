import java.io.*;
import java.nio.file.Files;
import java.util.*;
import org.vrmods.hub.build.*;

/** ShellQuote and SaveBridge against the shell emulator: allowed commands only, hostile names, backup/restore/import. */
public final class SaveBridgeTest {
    public static void main(String[] args) throws Exception {
        File work = BuildTestSupport.fresh(new File(args.length > 0 ? args[0] : "work"), "build-tests-savebridge");

        // ---- ShellQuote ----
        BuildTestSupport.check(ShellQuote.safeName("files__RDR2SAVE0.SAV") && ShellQuote.safeName("vr.cfg"), "safe names");
        for (String bad : new String[]{"", ".", "..", "a b", "a'b", "$(id)", "a;b", "a/b", "`x`", "a\nb", "x".repeat(129)})
            BuildTestSupport.check(!ShellQuote.safeName(bad), "unsafe name rejected: " + bad.replace("\n", "\\n"));
        BuildTestSupport.eq(ShellQuote.quote(ShellQuote.join(ShellQuote.RDR_DATA, "save-export/files__A.SAV")), "'" + ShellQuote.RDR_DATA + "/save-export/files__A.SAV'", "quoted join");
        for (String bad : new String[]{"/sdcard/Android/data/com.other/files", ShellQuote.RDR_DATA + "/../x", ShellQuote.RDR_DATA + "/a'b", ShellQuote.RDR_DATA + "x", "/data/data"})
            BuildTestSupport.check(!ShellQuote.allowed(bad), "path rejected: " + bad);
        try { ShellQuote.join(ShellQuote.HUB_SAVES, "../../x"); throw new AssertionError(); } catch (IllegalArgumentException e) { BuildTestSupport.check(true, "join rejects .."); }
        try { ShellQuote.join("/sdcard", "x"); throw new AssertionError(); } catch (IllegalArgumentException e) { BuildTestSupport.check(true, "join rejects other roots"); }
        // the game's files/ folder is not a root: only the read-only owner check may name it (and rdrvr), nothing below
        BuildTestSupport.eq(ShellQuote.GAME_FILES + "/rdrvr", ShellQuote.RDR_DATA, "files/ is the parent of rdrvr");
        BuildTestSupport.check(!ShellQuote.allowed(ShellQuote.GAME_FILES), "files/ is not an allowed root for other commands");
        BuildTestSupport.eq(ShellQuote.quoteOwnerCheck(ShellQuote.GAME_FILES) + ShellQuote.quoteOwnerCheck(ShellQuote.RDR_DATA), "'" + ShellQuote.GAME_FILES + "''" + ShellQuote.RDR_DATA + "'", "owner check quoting");
        for (String bad : new String[]{ShellQuote.RDR_DATA + "/save-import", ShellQuote.GAME_FILES + "/x", "/sdcard/Android/data/com.rockstargames.rdr", ShellQuote.HUB_SAVES, ShellQuote.RDR_DATA + "/", "/sdcard"})
            try { ShellQuote.quoteOwnerCheck(bad); throw new AssertionError("owner check accepted " + bad); } catch (IllegalArgumentException e) { BuildTestSupport.check(true, "owner check refuses " + bad); }

        // ---- ShellBackend.parse ----
        ShellBackend.Result parsed = ShellBackend.parse("line1\nline2\n__VRMODS_RC=3\n");
        BuildTestSupport.eq(parsed.exitCode + "|" + parsed.output, "3|line1\nline2\n", "parse exit marker");
        BuildTestSupport.eq(ShellBackend.wrap("ls -la 'x'"), "(ls -la 'x') 2>&1; echo __VRMODS_RC=$?", "wrap");
        try { ShellBackend.parse("cut off"); throw new AssertionError(); } catch (IOException e) { BuildTestSupport.check(true, "missing marker is an IOException"); }

        // ---- importable / freshExport ----
        BuildTestSupport.check(SaveBridge.importable("files__RDR2SAVE0.SAV") && SaveBridge.importable("files__a.sav"), "importable");
        for (String bad : new String[]{"RDR2SAVE0.SAV", "a__b__c.SAV", "files___X.SAV", "files__x.txt", "__x.SAV", "files__.SAV"})
            BuildTestSupport.check(!SaveBridge.importable(bad), "not importable: " + bad);

        // ---- emulated device folders ----
        Map<String, File> roots = new LinkedHashMap<>();
        File gameFiles = new File(work, "game-files"), rdr = new File(gameFiles, "rdrvr"), hub = new File(work, "hub"), docs = new File(work, "docs");
        roots.put(ShellQuote.RDR_DATA, rdr); roots.put(ShellQuote.HUB_SAVES, hub); roots.put(ShellQuote.DOCS_SAVES, docs);
        GameFakes.Shell shell = new GameFakes.Shell(roots, null);
        SaveBridge bridge = new SaveBridge(shell);
        BuildTestSupport.eq(bridge.sourceFiles().size(), 0, "no rdrvr folder → no files");
        byte[] s0 = BuildTestSupport.random(1, 2000), s1 = BuildTestSupport.random(2, 1000);
        write(new File(rdr, "save-export/files__RDR2SAVE0.SAV"), s0, 5_000_000L);
        write(new File(rdr, "save-export/files__RDR2SAVE1.SAV"), s1, 5_000_000L);
        write(new File(rdr, "save-export/evil name.SAV"), s1, 5_000_000L);   // never used: a name with a space
        write(new File(rdr, "save-export/x'y.SAV"), s1, 5_000_000L);         // never used: a quote
        write(new File(rdr, "vr.cfg"), "a=1\n".getBytes(), 5_000_000L);
        write(new File(rdr, "profiles/p.json"), "{}".getBytes(), 5_000_000L);
        new File(rdr, "profiles/sub").mkdirs();
        List<SaveBridge.FileInfo> files = bridge.sourceFiles();
        List<String> rels = new ArrayList<>(); for (SaveBridge.FileInfo f : files) rels.add(f.rel);
        BuildTestSupport.eq(rels, Arrays.asList("save-export/files__RDR2SAVE0.SAV", "save-export/files__RDR2SAVE1.SAV", "vr.cfg", "profiles/p.json"), "listing skips unsafe names, dirs and absent configs");
        BuildTestSupport.eq(files.get(0).sha256, BuildTestSupport.sha(s0), "hash");
        BuildTestSupport.eq(files.get(0).size + "|" + files.get(0).mtimeSec, "2000|5000", "size and mtime");
        BuildTestSupport.check(SaveBridge.freshExport(files, 4_999_000L) && !SaveBridge.freshExport(files, 5_000_000L), "freshness by mtime");
        BuildTestSupport.check(!SaveBridge.freshExport(Collections.emptyList(), 0), "an empty export is never fresh");

        String runId = "20261117-012236-0a1b2c3d";
        bridge.backup(runId, "20261117-012300", files);
        BuildTestSupport.check(Arrays.equals(Files.readAllBytes(new File(hub, runId + "/save-export/files__RDR2SAVE0.SAV").toPath()), s0), "Hub backup copy");
        BuildTestSupport.check(new File(docs, "20261117-012300/profiles/p.json").isFile(), "Documents copy");
        // a copy that differs from the recorded hash is refused
        List<SaveBridge.FileInfo> wrong = new ArrayList<>(files);
        wrong.set(1, new SaveBridge.FileInfo(files.get(1).rel, 1, 0, BuildTestSupport.sha("other".getBytes())));
        BuildTestSupport.fails("game.savesChanged", () -> bridge.backup(runId, "20261117-012301", wrong), "backup proves hashes");

        // ---- owner check (Quest 3S 2026-11-17: shell-made files/ or rdrvr stay uid 2000 and the game gets EACCES) ----
        final int uid = 10167; // the fake shell's default owner = the game
        BuildTestSupport.eq(bridge.gameFolder(uid), SaveBridge.GameFolder.GAME, "owner check: both folders the game's");
        try { bridge.gameFolder(2000); throw new AssertionError(); } catch (IllegalArgumentException e) { BuildTestSupport.check(true, "owner check needs an app uid"); }
        // uninstall wipes the game folder: restore does nothing and reports the missing folder (the game must start once)
        GameFakes.deleteTree(gameFiles); GameFakes.Shell.forget(shell.owners, gameFiles);
        BuildTestSupport.eq(bridge.gameFolder(uid), SaveBridge.GameFolder.MISSING, "owner check: files/ missing");
        int before = shell.commands.size();
        BuildTestSupport.check(!bridge.restore(runId, files, uid), "restore without files/: false");
        BuildTestSupport.check(!gameFiles.exists() && !rdr.exists(), "restore without files/: neither files/ nor rdrvr created");
        BuildTestSupport.eq(shell.commands.subList(before, shell.commands.size()), Collections.singletonList("stat -c '%n|%u' '" + ShellQuote.GAME_FILES + "' '" + ShellQuote.RDR_DATA + "'"), "restore without files/: only the owner check ran");
        GameFakes.Shell.mkdirsAs(shell.owners, gameFiles, uid); // the game made files/ but not rdrvr yet
        BuildTestSupport.eq(bridge.gameFolder(uid), SaveBridge.GameFolder.MISSING, "owner check: rdrvr missing");
        BuildTestSupport.check(!bridge.restore(runId, files, uid) && !rdr.exists(), "restore without rdrvr: false, rdrvr not created");
        // a shell-made rdrvr (uid 2000) in a game-owned files/, and a shell-made files/: foreign, nothing deleted or staged
        GameFakes.Shell.mkdirsAs(shell.owners, rdr, GameFakes.Shell.SHELL_UID);
        BuildTestSupport.eq(bridge.gameFolder(uid), SaveBridge.GameFolder.FOREIGN, "owner check: rdrvr of uid 2000");
        BuildTestSupport.fails("game.dataFolderNotGame", () -> bridge.restore(runId, files, uid), "restore into a foreign rdrvr refused");
        BuildTestSupport.check(rdr.isDirectory() && !new File(rdr, "save-import").exists(), "foreign rdrvr: kept, nothing staged");
        GameFakes.deleteTree(gameFiles); GameFakes.Shell.forget(shell.owners, gameFiles);
        GameFakes.Shell.mkdirsAs(shell.owners, rdr, GameFakes.Shell.SHELL_UID);
        BuildTestSupport.eq(bridge.gameFolder(uid), SaveBridge.GameFolder.FOREIGN, "owner check: files/ and rdrvr of uid 2000");
        BuildTestSupport.eq(bridge.gameFolder(uid + 1), SaveBridge.GameFolder.FOREIGN, "owner check: a new app uid after a reinstall");
        GameFakes.deleteTree(gameFiles); GameFakes.Shell.forget(shell.owners, gameFiles);
        GameFakes.Shell.mkdirsAs(shell.owners, gameFiles, uid);
        GameFakes.Shell.mkdirsAs(shell.owners, rdr, GameFakes.Shell.SHELL_UID);
        GameFakes.Shell.forget(shell.owners, rdr); shell.owners.put(gameFiles.getAbsolutePath(), GameFakes.Shell.SHELL_UID);
        BuildTestSupport.eq(bridge.gameFolder(uid), SaveBridge.GameFolder.FOREIGN, "owner check: files/ of uid 2000, rdrvr the game's");
        // an unexpected stat answer is a shell problem, never MISSING
        ShellBackend odd = new ShellBackend() {
            @Override public String name() { return "odd"; }
            @Override public boolean available() { return true; }
            @Override public void close() { }
            @Override public ShellBackend.Result run(String command) { return new ShellBackend.Result(1, "stat: Permission denied\n"); }
        };
        BuildTestSupport.fails("game.shellUnavailable", () -> new SaveBridge(odd).gameFolder(uid), "owner check: an unknown error is shellUnavailable");
        // a secondary Android user's uid is refused (the shell's /sdcard is user 0's storage)
        try { bridge.gameFolder(1010167); throw new AssertionError(); } catch (IllegalArgumentException e) { BuildTestSupport.check(true, "owner check refuses another Android user's uid"); }
        // files/ vanishes between the owner check and the mkdir (cleared during a Retry): mkdir without -p fails, nothing
        // above rdrvr is recreated by the shell, and restore reports the missing folder again
        GameFakes.deleteTree(gameFiles); GameFakes.Shell.forget(shell.owners, gameFiles);
        GameFakes.Shell.mkdirsAs(shell.owners, rdr, uid);
        shell.beforeCommand = c -> { if (c.startsWith("mkdir '")) { GameFakes.deleteTree(gameFiles); GameFakes.Shell.forget(shell.owners, gameFiles); } };
        BuildTestSupport.check(!bridge.restore(runId, files, uid), "restore when files/ vanished before the mkdir: false");
        shell.beforeCommand = null;
        BuildTestSupport.check(!gameFiles.exists() && !rdr.exists(), "vanished files/: neither files/ nor rdrvr recreated by the shell");
        // an unexpected mkdir answer is a shell problem
        ShellBackend oddMkdir = new ShellBackend() {
            @Override public String name() { return "odd-mkdir"; }
            @Override public boolean available() { return true; }
            @Override public void close() { }
            @Override public ShellBackend.Result run(String command) throws IOException {
                return command.startsWith("mkdir '") ? new ShellBackend.Result(1, "mkdir: Permission denied\n") : shell.run(command);
            }
        };
        GameFakes.Shell.mkdirsAs(shell.owners, rdr, uid);
        BuildTestSupport.fails("game.shellUnavailable", () -> new SaveBridge(oddMkdir).restore(runId, files, uid), "restore: an unknown mkdir error is shellUnavailable");
        // the game started once: both folders are its own; restore stages imports and configs, mkdir only below rdrvr
        GameFakes.deleteTree(gameFiles); GameFakes.Shell.forget(shell.owners, gameFiles);
        GameFakes.Shell.mkdirsAs(shell.owners, rdr, uid);
        before = shell.commands.size();
        BuildTestSupport.check(bridge.restore(runId, files, uid), "restore into the game's rdrvr: true");
        for (String c : shell.commands.subList(before, shell.commands.size())) if (c.startsWith("mkdir"))
            for (String path : GameFakes.Shell.args(c.substring(c.indexOf('\''))))
                BuildTestSupport.check(path.startsWith(ShellQuote.RDR_DATA + "/") && !path.equals(ShellQuote.RDR_DATA), "restore: mkdir only below rdrvr: " + path);
        BuildTestSupport.eq(shell.owners.get(new File(rdr, "save-import").getAbsolutePath()), GameFakes.Shell.SHELL_UID, "restore: save-import made inside the game's rdrvr");
        BuildTestSupport.eq(shell.owners.get(rdr.getAbsolutePath()), uid, "restore: rdrvr still the game's");
        BuildTestSupport.check(Arrays.equals(Files.readAllBytes(new File(rdr, "save-import/files__RDR2SAVE1.SAV").toPath()), s1), "import staged");
        BuildTestSupport.check(new File(rdr, "vr.cfg").isFile() && new File(rdr, "profiles/p.json").isFile(), "configs restored");
        SaveBridge.ImportStatus pending = bridge.importStatus(files);
        BuildTestSupport.eq(pending.pending.size() + "|" + pending.complete(), "2|false", "before the game start: pending");
        new File(rdr, "save-import/files__RDR2SAVE0.SAV").renameTo(new File(rdr, "save-import/files__RDR2SAVE0.SAV.done"));
        new File(rdr, "save-import/files__RDR2SAVE1.SAV").renameTo(new File(rdr, "save-import/files__RDR2SAVE1.SAV.done"));
        BuildTestSupport.check(bridge.importStatus(files).complete(), "imports confirmed by .done");
        write(new File(rdr, "save-export/files__RDR2SAVE0.SAV"), s1, 6_000_000L);
        BuildTestSupport.eq(bridge.importStatus(files).exportDiffers, Collections.singletonList("files__RDR2SAVE0.SAV"), "a later export difference is reported");
        BuildTestSupport.check(bridge.importStatus(files).complete(), "a later export (more play) does not undo a confirmed import");
        // a resumed restore after the game already imported: nothing is staged again, configs stay
        Files.write(new File(rdr, "vr.cfg").toPath(), "a=2\n".getBytes());
        BuildTestSupport.check(bridge.restore(runId, files, uid), "resumed restore: true");
        BuildTestSupport.check(!new File(rdr, "save-import/files__RDR2SAVE0.SAV").exists(), "an applied import is not staged again");
        BuildTestSupport.eq(new String(Files.readAllBytes(new File(rdr, "vr.cfg").toPath())), "a=2\n", "configs are not put back after the game started");
        // both copies proved again before an uninstall
        bridge.verifyBackup(runId, "20261117-012300", files);
        new File(docs, "20261117-012300/vr.cfg").delete();
        BuildTestSupport.fails("game.savesChanged", () -> bridge.verifyBackup(runId, "20261117-012300", files), "a missing Documents copy is refused");
        bridge.cleanup(runId);
        BuildTestSupport.check(!new File(hub, runId).exists() && new File(docs, "20261117-012300").isDirectory(), "cleanup removes only the Hub backup");

        // ---- section 14: the first start imported the packed saves from the base APK (its export equals the backup) ----
        String run2 = "20261118-012236-0a1b2c3d";
        write(new File(hub, run2 + "/save-export/files__RDR2SAVE0.SAV"), s0, 5_000_000L);
        write(new File(hub, run2 + "/save-export/files__RDR2SAVE1.SAV"), s1, 5_000_000L);
        write(new File(hub, run2 + "/vr.cfg"), "a=1\n".getBytes(), 5_000_000L);
        write(new File(hub, run2 + "/profiles/p.json"), "{}".getBytes(), 5_000_000L);
        GameFakes.deleteTree(gameFiles); GameFakes.Shell.forget(shell.owners, gameFiles);
        GameFakes.Shell.mkdirsAs(shell.owners, rdr, uid);
        write(new File(rdr, "save-export/files__RDR2SAVE0.SAV"), s0, 7_000_000L);
        write(new File(rdr, "save-export/files__RDR2SAVE1.SAV"), s1, 7_000_000L);
        BuildTestSupport.check(bridge.restore(run2, files, uid), "packed: restore true");
        BuildTestSupport.check(!new File(rdr, "save-import/files__RDR2SAVE0.SAV").exists() && !new File(rdr, "save-import/files__RDR2SAVE1.SAV").exists(), "packed: saves already in the export are not staged");
        BuildTestSupport.check(Arrays.equals(Files.readAllBytes(new File(rdr, "vr.cfg").toPath()), "a=1\n".getBytes()) && new File(rdr, "profiles/p.json").isFile(), "packed: configs still restored");
        SaveBridge.ImportStatus fromApk = bridge.importStatus(files);
        BuildTestSupport.eq(fromApk.done.size() + "|" + fromApk.pending.size() + "|" + fromApk.complete(), "2|0|true", "packed: export equal to the backup counts as done");
        // one save's APK import did not happen (its export differs): only that one is staged, the configs still go back
        GameFakes.deleteTree(gameFiles); GameFakes.Shell.forget(shell.owners, gameFiles);
        GameFakes.Shell.mkdirsAs(shell.owners, rdr, uid);
        write(new File(rdr, "save-export/files__RDR2SAVE0.SAV"), s0, 7_000_000L);
        write(new File(rdr, "save-export/files__RDR2SAVE1.SAV"), s0, 7_000_000L);
        BuildTestSupport.check(bridge.restore(run2, files, uid), "partly packed: restore true");
        BuildTestSupport.check(!new File(rdr, "save-import/files__RDR2SAVE0.SAV").exists() && Arrays.equals(Files.readAllBytes(new File(rdr, "save-import/files__RDR2SAVE1.SAV").toPath()), s1), "partly packed: only the differing save is staged");
        BuildTestSupport.check(new File(rdr, "vr.cfg").isFile(), "partly packed: configs restored");
        SaveBridge.ImportStatus partly = bridge.importStatus(files);
        BuildTestSupport.eq(partly.done + "|" + partly.pending + "|" + partly.complete(), "[files__RDR2SAVE0.SAV]|[files__RDR2SAVE1.SAV]|false", "partly packed: one done by export, one pending");
        bridge.cleanup(run2);

        // save-files.txt (kit format) through cat of that one file
        write(new File(rdr, "save-files.txt"), "# save list 5000 root /data/user/0/x dirs 3 files 2\nfiles/RDR2SAVE0.SAV\t2000\t4999\nfiles/RDR2SAVE1.SAV\t1000\t4999\n".getBytes(), 5_000_000L);
        Map<String, Long> listed = SaveBridge.listedSaves(bridge.readSaveList());
        BuildTestSupport.eq(String.valueOf(listed), "{files__RDR2SAVE0.SAV=2000, files__RDR2SAVE1.SAV=1000}", "save-files.txt parsed");
        BuildTestSupport.check(SaveBridge.listedSaves("files/x.SAV\tbad\t1\n") == null && SaveBridge.listedSaves("# only\n").isEmpty(), "malformed and empty lists");
        for (String c : shell.commands) BuildTestSupport.check(c.matches("(ls -la|stat -c '%n\\|%s\\|%Y'|stat -c '%n\\|%u'|sha256sum|cat|mkdir -p|mkdir|cp -p|rm -rf) '[^']+'( '[^']+')*"), "allowed command form: " + c);
        for (String c : shell.commands) if (c.startsWith("mkdir -p ")) BuildTestSupport.check(!c.contains(ShellQuote.GAME_FILES), "mkdir -p never in the game's folder: " + c);
        for (String c : shell.commands) if (c.startsWith("mkdir '"))
            BuildTestSupport.check(c.matches("mkdir '" + java.util.regex.Pattern.quote(ShellQuote.RDR_DATA) + "/(save-import|profiles)'"), "plain mkdir only of save-import/profiles in rdrvr: " + c);
        BuildTestSupport.check(shell.commands.stream().noneMatch(c -> c.contains("evil") || c.contains("x'y")), "unsafe names never reach a command");

        // a missing backend
        BuildTestSupport.fails("game.shellUnavailable", () -> new SaveBridge(null).sourceFiles(), "no shell");
        shell.available = false;
        BuildTestSupport.fails("game.shellUnavailable", () -> bridge.exportFiles(), "a broken shell is shellUnavailable");
        System.out.println("PASS " + BuildTestSupport.passed + " SaveBridge checks");
    }

    static void write(File f, byte[] data, long mtime) throws IOException { f.getParentFile().mkdirs(); Files.write(f.toPath(), data); f.setLastModified(mtime); }
}
