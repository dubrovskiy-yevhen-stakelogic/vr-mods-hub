import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.zip.*;
import org.vrmods.hub.build.*;

/**
 * Fakes for the GameJob / SaveBridge tests: a device with one game package and its private saves, a PackagePort that
 * installs into that device and writes package-op.json like InstallResultReceiver, a shell that emulates exactly the
 * allowed command set of GAME-BUILD-PACK.md section 10 on host folders (and fails the test on anything else), a game start
 * that runs the kit SaveTransfer rules, a signed schema-2 pack built from {@link RebuildFixture}, and a "kill" switch that
 * throws an {@link Error} (escaping GameJob's catch blocks) at the n-th fake call to simulate a crash or force-stop.
 * Folder owners are emulated as proven on the Quest 3S: a folder the shell creates is owned by uid 2000, one the game
 * creates by the game's app uid, and the game cannot start (EACCES in rdrvr) while files/ or files/rdrvr is foreign.
 */
final class GameFakes {
    static final String HUB = "org.vrmods.hub";
    static final String FOREIGN_SIGNER = BuildTestSupport.sha("foreign".getBytes());

    /** Thrown to simulate a process death at a fake call. */
    static final class Killed extends Error { Killed(String where) { super("killed at " + where); } }

    // ===================================================================================== device + game

    static final class Device {
        final File root;
        boolean installed;
        final Map<String, File> apks = new LinkedHashMap<>();
        final List<String> signers = new ArrayList<>();
        String installer = "com.android.vending";
        long versionCode = RebuildFixture.CODE;
        final File rdrData, privateDir;
        int installs, uninstalls, generation;
        /** Saves whose export copy fails at the next starts (kit: copyFile FAILED, the file is not in save-export). */
        final Set<String> failExport = new HashSet<>();
        /** The installed package's app uid (a new one at every fresh install) and the folder owners (absolute path to uid). */
        int gameUid = 10100;
        final Map<String, Integer> owners = new HashMap<>();
        /** Game starts that failed because files/ or files/rdrvr was not the game's (the kit preflight gets EACCES). */
        int startFailures;
        /** Documents/RDR1VR/saves written by the mod (kit with documents-saves-1); file → install generation that made it. */
        final File docsRoot;
        final Map<String, Integer> docsMadeBy = new HashMap<>();
        /** The last start's APK import result (kit B): {runId or "-", state}. */
        String apkImportId = "-", apkImportState = "none";

        Device(File root) { this.root = root; rdrData = new File(root, "sdcard-rdr/rdrvr"); privateDir = new File(root, "private"); docsRoot = new File(root, "sdcard-docs/RDR1VR/saves"); }

        void installFrom(File dir, List<String> splits, String signer, String installer) throws IOException {
            apks.clear();
            File target = new File(root, "app-" + (++generation)); target.mkdirs();
            Files.copy(new File(dir, "base.apk").toPath(), new File(target, "base.apk").toPath(), StandardCopyOption.REPLACE_EXISTING);
            apks.put("base", new File(target, "base.apk"));
            for (String s : splits) {
                File f = new File(target, "split_" + s + ".apk");
                Files.copy(new File(dir, "split_" + s + ".apk").toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING);
                apks.put(s, f);
            }
            installed = true; signers.clear(); signers.add(signer); this.installer = installer;
            gameUid = 10100 + generation;
        }
        List<String> splitNames() { List<String> s = new ArrayList<>(apks.keySet()); s.remove("base"); return s; }

        /** Android removes the package's data and its Android/data folder on uninstall. */
        void uninstall() { installed = false; apks.clear(); signers.clear(); deleteTree(privateDir); removeFilesFolder(); }
        /** The game's files/ folder (parent of rdrvr), as {@link ShellQuote#GAME_FILES} names it. */
        File filesDir() { return rdrData.getParentFile(); }
        /** Deletes files/ (uninstall, or the player with a file manager); its owners are forgotten. */
        void removeFilesFolder() { deleteTree(filesDir()); Shell.forget(owners, filesDir()); }
        int owner(File f) { return owners.getOrDefault(f.getAbsolutePath(), gameUid); }
        /** A folder created outside the game by uid 2000 (adb, or Hub 0.3.0's restore): files/rdrvr/<rel>. */
        void shellMade(String rel) { Shell.mkdirsAs(owners, new File(rdrData, rel), Shell.SHELL_UID); }

        void putPrivateSave(String rel, byte[] data) throws IOException { File f = new File(privateDir, rel); f.getParentFile().mkdirs(); Files.write(f.toPath(), data); }
        byte[] privateSave(String rel) throws IOException { File f = new File(privateDir, rel); return f.isFile() ? Files.readAllBytes(f.toPath()) : null; }
        void putRdrFile(String rel, byte[] data) throws IOException { File f = new File(rdrData, rel); f.getParentFile().mkdirs(); Files.write(f.toPath(), data); }

        /**
         * The kit SaveTransfer at JNI_OnLoad (native/src/diagnostics/SaveTransfer.h): export, then import. The kit installed
         * by the Hub (installer of record = Hub) also removes stale exports; older kits (the foreign install) do not.
         */
        void startGame(long nowMs) throws IOException {
            if (!installed) throw new IllegalStateException("game not installed");
            // the bootstrap preflight writes rdrvr/vulkan-trace.tmp first: EACCES in a folder of another uid
            if (filesDir().exists() && owner(filesDir()) != gameUid || rdrData.exists() && owner(rdrData) != gameUid) { startFailures++; return; }
            Shell.mkdirsAs(owners, rdrData, gameUid);
            apkImportId = "-"; apkImportState = "none";
            stageApkImport();   // kit B, Java loader before System.loadLibrary
            applyApkImport();   // kit B, native SaveTransfer before the walk
            File export = new File(rdrData, "save-export"); export.mkdirs();
            List<String> found = new ArrayList<>();
            walk(privateDir, "", found);
            Collections.sort(found);
            StringBuilder list = new StringBuilder("# save list " + nowMs / 1000 + " root /data/user/0/x dirs 3 files " + found.size() + "\n");
            Set<String> current = new HashSet<>();
            for (String rel : found) {
                File source = new File(privateDir, rel), out = new File(export, rel.replace("/", "__"));
                if (failExport.contains(rel)) { } // the copy failed at this start: an older export (if any) stays
                else { Files.copy(source.toPath(), out.toPath(), StandardCopyOption.REPLACE_EXISTING); out.setLastModified(nowMs); }
                current.add(out.getName());
                list.append(rel).append('\t').append(source.length()).append('\t').append(source.lastModified() / 1000).append('\n');
            }
            if (HUB.equals(installer)) {
                File[] old = export.listFiles();
                if (old != null) for (File f : old) if (f.getName().toUpperCase(Locale.ROOT).endsWith(".SAV") && !current.contains(f.getName())) f.delete();
            }
            Files.write(new File(rdrData, "save-files.txt").toPath(), list.toString().getBytes(StandardCharsets.US_ASCII));
            new File(rdrData, "save-files.txt").setLastModified(nowMs);
            if (feature(RecipePack.FEATURE_DOCUMENTS_SAVES) && !found.isEmpty()) exportDocuments(found, nowMs);
            File imp = new File(rdrData, "save-import");
            File[] names = imp.listFiles();
            if (names == null) return;
            Arrays.sort(names);
            for (File f : names) {
                String name = f.getName();
                if (!name.toUpperCase(Locale.ROOT).endsWith(".SAV")) continue;
                String target = null;
                for (String rel : found) if (rel.replace("/", "__").equals(name)) target = rel;
                if (target == null) {
                    if (!found.isEmpty()) target = name.replace("__", "/");
                    else if (SaveBridge.importable(name)) target = name.replaceFirst("__", "/");
                    else continue;
                }
                File dest = new File(privateDir, target); dest.getParentFile().mkdirs();
                Files.copy(f.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
                f.renameTo(new File(imp, name + ".done"));
            }
        }
        /** An asset of the installed base, or null. */
        byte[] asset(String name) throws IOException {
            File base = apks.get("base");
            if (base == null) return null;
            try (ApkRewriter.Zip z = ApkRewriter.Zip.open(base, 60000)) {
                ApkRewriter.Zip.Entry e = z.entry(name);
                return e == null ? null : z.readSmall(e, 64 << 20);
            }
        }
        /** True when the installed base's build.json lists the feature. */
        boolean feature(String name) throws IOException {
            byte[] bj = asset("assets/rdrvr/build.json");
            if (bj == null) return false;
            Object f = Json.asObject(Json.parse(bj)).get("features");
            return f instanceof List && ((List<?>) f).contains(name);
        }
        File apkImportDir() { return new File(rdrData, "apk-import"); }
        /** Kit B Java: stage assets/rdrvr/save-import/* into rdrvr/apk-import once per (id, sha); pending written last. */
        void stageApkImport() throws IOException {
            byte[] index = asset(PickedSaves.IMPORT_TXT);
            if (index == null) return;
            String text = new String(index, StandardCharsets.US_ASCII), id = null;
            List<String[]> saves = new ArrayList<>();
            for (String line : text.split("\n")) {
                String[] t = line.split("\t");
                if (t[0].equals("id")) id = t[1];
                if (t[0].equals("save")) saves.add(t);
            }
            if (id == null) return;
            String key = id + "\t" + BuildTestSupport.sha(index);
            File dir = apkImportDir();
            for (String marker : new String[]{"applied", "pending"}) {
                File m = new File(dir, marker);
                if (m.isFile() && new String(Files.readAllBytes(m.toPath()), StandardCharsets.US_ASCII).startsWith(key)) return;
            }
            dir.mkdirs();
            for (String[] t : saves) {
                byte[] data = asset(RecipePack.HUB_RESERVED + t[1]);
                if (data == null || data.length != Long.parseLong(t[2]) || !BuildTestSupport.sha(data).equals(t[3])) return;
                Files.write(new File(dir, t[1]).toPath(), data);
            }
            Files.write(new File(dir, "import.txt").toPath(), index);
            Files.write(new File(dir, "pending").toPath(), (key + "\n").getBytes(StandardCharsets.US_ASCII));
        }
        /** Kit B native: import the staged saves into an EMPTY private dir, write applied, remove pending and the staged saves. */
        void applyApkImport() throws IOException {
            File dir = apkImportDir(), pending = new File(dir, "pending");
            if (!pending.isFile()) return;
            String[] p = new String(Files.readAllBytes(pending.toPath()), StandardCharsets.US_ASCII).trim().split("\t");
            File index = new File(dir, "import.txt");
            String state;
            List<String> existing = new ArrayList<>();
            walk(privateDir, "", existing);
            if (!index.isFile() || !BuildTestSupport.sha(Files.readAllBytes(index.toPath())).equals(p[1])) state = "failed";
            else if (!existing.isEmpty()) state = "skipped";
            else {
                state = "imported";
                for (String line : new String(Files.readAllBytes(index.toPath()), StandardCharsets.US_ASCII).split("\n")) {
                    String[] t = line.split("\t");
                    if (!t[0].equals("save")) continue;
                    File staged = new File(dir, t[1]);
                    if (!staged.isFile() || !BuildTestSupport.sha(Files.readAllBytes(staged.toPath())).equals(t[3])) { state = "failed"; continue; }
                    File dest = new File(privateDir, t[1].replaceFirst("__", "/")); dest.getParentFile().mkdirs();
                    Files.copy(staged.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
            }
            Files.write(new File(dir, "applied").toPath(), (p[0] + "\t" + p[1] + "\t" + state + "\t0\n").getBytes(StandardCharsets.US_ASCII));
            pending.delete();
            File[] staged = dir.listFiles();
            if (staged != null) for (File f : staged) if (f.getName().toUpperCase(Locale.ROOT).endsWith(".SAV")) f.delete();
            apkImportId = p[0]; apkImportState = state;
        }
        /**
         * Kit A: copy the saves and save-list.txt to the first set folder this install may write. A file made by an earlier
         * install cannot be replaced (Android orphans shared files of an uninstalled app): that set fails, the next is tried.
         */
        void exportDocuments(List<String> found, long nowMs) throws IOException {
            for (String set : PickedSaves.SETS) {
                File dir = set.isEmpty() ? docsRoot : new File(docsRoot, set);
                List<File> targets = new ArrayList<>();
                for (String rel : found) targets.add(new File(dir, rel.replace("/", "__")));
                targets.add(new File(dir, PickedSaves.LIST));
                boolean blocked = false;
                for (File t : targets) { Integer by = docsMadeBy.get(t.getAbsolutePath()); if (t.exists() && by != null && by != generation) blocked = true; }
                if (blocked) continue;
                dir.mkdirs();
                StringBuilder list = new StringBuilder(PickedSaves.LIST_HEADER + "\nwritten\t" + nowMs / 1000 + "\nbuild\thost\napkImport\t" + apkImportId + "\t" + apkImportState + "\n");
                for (String rel : found) {
                    File src = new File(privateDir, rel), out = new File(dir, rel.replace("/", "__"));
                    byte[] data = Files.readAllBytes(src.toPath());
                    Files.write(out.toPath(), data);
                    docsMadeBy.put(out.getAbsolutePath(), generation);
                    list.append("save\t").append(rel).append('\t').append(data.length).append('\t').append(src.lastModified() / 1000).append('\t').append(BuildTestSupport.sha(data)).append('\n');
                }
                list.append("end\t").append(found.size()).append('\n');
                File lf = new File(dir, PickedSaves.LIST);
                Files.write(lf.toPath(), list.toString().getBytes(StandardCharsets.US_ASCII));
                docsMadeBy.put(lf.getAbsolutePath(), generation);
                return;
            }
        }

        private static void walk(File dir, String rel, List<String> out) {
            File[] files = dir.listFiles();
            if (files == null) return;
            for (File f : files) {
                String r = rel.isEmpty() ? f.getName() : rel + "/" + f.getName();
                if (f.isDirectory()) walk(f, r, out); else if (f.getName().toUpperCase(Locale.ROOT).endsWith(".SAV")) out.add(r);
            }
        }
    }

    // ===================================================================================== environment

    static final class Env implements GameJob.Env {
        final File root, jobs, ext, stock;
        final Device device;
        final Port port;
        final Shell shell;
        final RebuildFixture fx;
        final Map<String, GameJob.Key> vault = new LinkedHashMap<>();
        GameJob.Key hubKey;
        final GameJob.Key hubKeyMaterial;
        final PublicKey authority;
        File servedPack;
        long clock = 1_800_000_000_000L;
        long allocatable = 64L << 30;
        boolean selfUpdatePending, cancel, shellConfigured = true;
        /** The player chose Documents/RDR1VR/saves in the system picker (a persisted tree). */
        boolean folderChosen;
        int folderReleases;
        int calls, killAt = -1;
        final List<String> callLog = new ArrayList<>();
        final List<String> violations = new ArrayList<>();
        final List<Runnable> onSleep = new ArrayList<>();
        /** Runs whose PENDING_USER_ACTION intent HubEngine holds in memory (lost at a process restart). */
        final Set<String> confirmations = new HashSet<>();
        void processRestart() { confirmations.clear(); }
        @Override public boolean confirmationPending(String runId) { return confirmations.contains(runId); }

        Env(File root, RebuildFixture fx, Device device, GameJob.Key hubKeyMaterial, PublicKey authority) {
            this.root = root; this.fx = fx; this.device = device; this.hubKeyMaterial = hubKeyMaterial; this.authority = authority;
            jobs = new File(root, "files/rdr-jobs"); ext = new File(root, "ext"); stock = new File(root, "files/rdr-stock");
            jobs.mkdirs(); ext.mkdirs();
            port = new Port(this);
            Map<String, File> roots = new LinkedHashMap<>();
            roots.put(ShellQuote.RDR_DATA, device.rdrData);
            roots.put(ShellQuote.HUB_SAVES, new File(ext, "rdr-saves"));
            roots.put(ShellQuote.DOCS_SAVES, new File(root, "documents/rdr1-saves"));
            shell = new Shell(roots, this);
            shell.owners = device.owners;
            shell.defaultOwner = () -> device.gameUid;
        }

        void tick(String where) {
            calls++;
            callLog.add(where);
            if (calls == killAt) { killAt = -1; throw new Killed(where); }
        }

        @Override public long now() { return clock++; }
        @Override public File runDir(String runId) { return new File(jobs, runId); }
        @Override public File setDir(String runId) { return new File(new File(ext, "rdr-set"), runId); }
        @Override public File savesDir(String runId) { return new File(new File(ext, "rdr-saves"), runId); }
        @Override public File stockManifestFile(String pkg, long code) { return new File(new File(stock, pkg + "-" + code), "AndroidManifest.xml"); }
        /** Kills the job at the first allocatableBytes() call while the journal of {@link #currentRun} is in this state. */
        String killInState, currentRun;
        @Override public long allocatableBytes() {
            tick("allocatable");
            if (killInState != null && currentRun != null && killInState.equals(diskState(currentRun))) { killInState = null; throw new Killed("allocatable in state"); }
            return allocatable;
        }
        @Override public boolean selfUpdatePending() { return selfUpdatePending; }
        @Override public long hubVersionCode() { return 300; }
        @Override public String hubPackageName() { return HUB; }
        @Override public List<Map<String, Object>> catalogTargets() { return Collections.singletonList(target(fx)); }
        @Override public List<String> refusedPackages() { return Collections.singletonList("com.netflix.NGP.Kamo"); }
        @Override public GameJob.Installed probe(String pkg) throws IOException {
            tick("probe");
            GameJob.Installed in = new GameJob.Installed();
            in.input.packageName = pkg;
            in.input.installed = device.installed && RebuildFixture.PKG.equals(pkg);
            if (!in.input.installed) return in;
            in.input.versionCode = device.versionCode;
            in.input.signerSha256 = new ArrayList<>(device.signers);
            in.input.splitNames = device.splitNames();
            InstalledSet.readBase(device.apks.get("base"), in.input);
            in.input.signerHeld = device.signers.size() == 1 && vault.containsKey(device.signers.get(0));
            in.apks.putAll(device.apks);
            in.installer = device.installer;
            return in;
        }
        @Override public GameJob.Key ensureHubKey() {
            tick("hubKey");
            if (hubKey == null) { hubKey = hubKeyMaterial; vault.put(hubKey.sha256, hubKey); }
            return hubKey;
        }
        @Override public GameJob.Key loadKey(String sha) throws IOException {
            tick("loadKey");
            GameJob.Key k = vault.get(sha);
            if (k == null) throw new IOException("personal.keyRequired");
            return k;
        }
        @Override public GameJob.Release findRelease(String pkg, String variant) throws Exception {
            tick("release");
            if (servedPack == null) throw new IOException("core.error.releaseMissing");
            String version = "0.3.0";
            return new GameJob.Release(RecipePack.assetName(version, pkg, variant),
                    "https://github.com/dubrovskiy-yevhen-stakelogic/rdr1-quest/releases/download/v" + version + "/x.vrmod",
                    servedPack.length(), BuildTestSupport.sha(Files.readAllBytes(servedPack.toPath())), version);
        }
        @Override public RecipePack.Trust trust() { return keyId -> "test-authority".equals(keyId) ? authority : null; }
        @Override public PackagePort port() { return port; }
        @Override public ShellBackend shell() { return shellConfigured ? shell : null; }
        @Override public void checkArchive(File base, String pkg, long code) throws IOException { tick("archive"); if (!base.isFile()) throw new IOException("game.installFailed"); }
        @Override public boolean cancelRequested(String runId) { return cancel; }
        @Override public void progress(Journal journal, String phase, long done, long total) { if (phase.startsWith("build:")) tick("progress"); }
        @Override public void sleep(long ms) { clock += ms; for (Runnable r : new ArrayList<>(onSleep)) r.run(); }
        @Override public long opTimeoutMs() { return 30_000L; }
        @Override public int gameUid(String pkg) { return device.installed && RebuildFixture.PKG.equals(pkg) ? device.gameUid : -1; }

        // ---- folder source (section 14): the chosen tree is the device's Documents/RDR1VR/saves
        File hubDocs() { return new File(root, "documents/rdr1-saves"); }
        @Override public boolean savesFolderChosen() { return folderChosen; }
        PickedSaves.Choice choice() throws IOException {
            List<PickedSaves.Candidate> candidates = new ArrayList<>();
            for (String set : PickedSaves.SETS) {
                File dir = set.isEmpty() ? device.docsRoot : new File(device.docsRoot, set);
                File list = new File(dir, PickedSaves.LIST);
                if (!list.isFile()) continue;
                Map<String, Long> files = new HashMap<>();
                File[] all = dir.listFiles();
                if (all != null) for (File f : all) if (f.isFile()) files.put(f.getName(), f.length());
                candidates.add(new PickedSaves.Candidate(set, new String(Files.readAllBytes(list.toPath()), StandardCharsets.UTF_8), files));
            }
            return PickedSaves.choose(candidates);
        }
        @Override public PickedSaves.Copy copyPickedSaves(String runId, File dest) throws IOException {
            tick("picker");
            if (!folderChosen) return null;
            PickedSaves.Choice c = choice();
            if (c == null) return null;
            File dir = c.set.isEmpty() ? device.docsRoot : new File(device.docsRoot, c.set);
            dest.mkdirs();
            for (PickedSaves.Save s : c.list.saves) Files.copy(new File(dir, s.flat).toPath(), new File(dest, s.flat).toPath(), StandardCopyOption.REPLACE_EXISTING);
            Files.write(new File(dest, PickedSaves.LIST).toPath(), c.listText.getBytes(StandardCharsets.UTF_8));
            List<SaveBridge.FileInfo> files = new ArrayList<>();
            for (PickedSaves.Save s : c.list.saves) files.add(new SaveBridge.FileInfo(SaveBridge.EXPORT + "/" + s.flat, s.size, s.mtime, s.sha256));
            return new PickedSaves.Copy(files, c.list.written, c.set);
        }
        @Override public String readPickedSaveList(String runId) throws IOException {
            tick("picker");
            if (!folderChosen) return null;
            PickedSaves.Choice c = choice();
            return c == null ? "" : c.listText;
        }
        @Override public void writeDocsCopy(String docsDir, Map<String, File> relToFile) throws IOException {
            tick("docs");
            for (Map.Entry<String, File> e : relToFile.entrySet()) {
                File out = new File(new File(hubDocs(), docsDir), e.getKey()); out.getParentFile().mkdirs();
                Files.copy(e.getValue().toPath(), out.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        }
        @Override public Map<String, String> docsCopyHashes(String docsDir, List<String> rels) throws IOException {
            Map<String, String> out = new HashMap<>();
            for (String rel : rels) { File f = new File(new File(hubDocs(), docsDir), rel); if (f.isFile()) out.put(rel, BuildTestSupport.sha(Files.readAllBytes(f.toPath()))); }
            return out;
        }
        @Override public void releaseSavesFolder() { folderChosen = false; folderReleases++; }

        Journal journal(String runId) throws IOException { return Journal.load(runDir(runId)); }
        String diskState(String runId) { try { return journal(runId).state(); } catch (IOException e) { return "?"; } }
    }

    static Map<String, Object> target(RebuildFixture fx) {
        Map<String, Object> t = new TreeMap<>();
        CRC32 crc = new CRC32(); crc.update(fx.engine);
        t.put("packageName", RebuildFixture.PKG); t.put("engineVariant", "variant-1"); t.put("baseVersionCode", RebuildFixture.CODE);
        t.put("enginePath", RebuildFixture.ENGINE); t.put("engineSize", (long) fx.engine.length);
        t.put("engineCrc32", String.format(Locale.ROOT, "%08x", crc.getValue()));
        t.put("engineSha256", BuildTestSupport.sha(fx.engine));
        t.put("stockSignerSha256", Collections.singletonList(BuildTestSupport.sha("stock".getBytes())));
        t.put("splits", Arrays.asList("data0", "game0"));
        return t;
    }

    // ===================================================================================== package port

    static final class Port implements PackagePort {
        final Env env;
        int nextSession = 100;
        final Deque<Integer> uninstallResults = new ArrayDeque<>(), installResults = new ArrayDeque<>();
        /** When true, install first reports -1 (pending user action) and the final 0 only after {@link #confirm}. */
        boolean promptInstall;
        Runnable pendingConfirm;
        final List<String> abandoned = new ArrayList<>(), abandonedCommitted = new ArrayList<>();
        Port(Env env) { this.env = env; }

        @Override public int install(String runId, String pkg, List<Apk> apks, boolean inherit) throws Exception {
            env.tick("install");
            int session = nextSession++;
            Integer scripted = installResults.poll();
            int status = scripted == null ? 0 : scripted;
            Runnable apply = () -> {
                try {
                    if (status == 0) {
                        Device d = env.device;
                        if (inherit) {
                            if (!d.installed) throw new IOException("inherit without an install");
                            File target = new File(d.root, "app-" + (++d.generation)); target.mkdirs();
                            for (Map.Entry<String, File> e : d.apks.entrySet()) if (!"base".equals(e.getKey())) {
                                File f = new File(target, e.getValue().getName()); Files.copy(e.getValue().toPath(), f.toPath()); e.setValue(f); }
                            File base = new File(target, "base.apk"); Files.copy(apks.get(0).file.toPath(), base.toPath()); d.apks.put("base", base);
                        } else {
                            String signer = ApkSigning.verify(apks.get(0).file);
                            // Android refuses a full install over a package with another signer (INSTALL_FAILED_UPDATE_INCOMPATIBLE)
                            if (d.installed && !d.signers.equals(Collections.singletonList(signer))) { writeOp(runId, "install", session, 4); return; }
                            File dir = apks.get(0).file.getParentFile();
                            List<String> splits = new ArrayList<>(); for (Apk a : apks) if (!"base".equals(a.split)) splits.add(a.split);
                            d.installFrom(dir, splits, ApkSigning.verify(apks.get(0).file), HUB);
                        }
                        d.installs++;
                    }
                    writeOp(runId, "install", session, status);
                } catch (IOException e) { throw new UncheckedIOException(e); }
            };
            if (promptInstall) { writeOp(runId, "install", session, -1); pendingConfirm = apply; }
            else apply.run();
            env.tick("install-after");
            return session;
        }
        void confirm() { Runnable r = pendingConfirm; pendingConfirm = null; if (r != null) r.run(); }

        @Override public void uninstall(String runId, String pkg) throws Exception {
            env.tick("uninstall");
            // guard 1, observed from outside: the journal on disk is SET_BUILT (a) or SAVES_PACKED (c1) with a valid set
            String state = env.diskState(runId), flow = env.journal(runId).flow();
            String want = Journal.FLOW_FIRST_INSTALL.equals(flow) ? "SET_BUILT" : "SAVES_PACKED";
            if (!want.equals(state)) env.violations.add("uninstall in " + state);
            for (Map<String, Object> apk : env.journal(runId).setApks()) {
                File f = new File(env.setDir(runId), SetBuilder.fileName(Journal.str(apk, "split")));
                if (!SetBuilder.isValid(f)) env.violations.add("uninstall with an invalid set APK " + f.getName());
            }
            if (env.journal(runId).setApks().isEmpty()) env.violations.add("uninstall without a set");
            Integer scripted = uninstallResults.poll();
            int status = scripted == null ? 0 : scripted;
            if (!env.device.installed) { writeOp(runId, "uninstall", 0, 0); return; }
            if (status == 0) { env.device.uninstall(); env.device.uninstalls++; }
            writeOp(runId, "uninstall", 0, status);
            env.tick("uninstall-after");
        }
        @Override public void abandon(String runId) { abandoned.add(runId); }
        /** The committed session of a lost confirmation is abandoned: its dialog can never be confirmed any more. */
        @Override public void abandonCommitted(String runId) { abandonedCommitted.add(runId); abandoned.add(runId); pendingConfirm = null; }
        @Override public File download(String url, long size, String sha256, File dest, java.util.function.LongConsumer progress) throws Exception {
            env.tick("download");
            byte[] bytes = Files.readAllBytes(env.servedPack.toPath());
            if (bytes.length != size || !BuildTestSupport.sha(bytes).equals(sha256)) throw new IOException("core.error.checksumMismatch");
            dest.getParentFile().mkdirs();
            Files.write(dest.toPath(), bytes);
            if (progress != null) progress.accept(size);
            return dest;
        }
        @Override public String latestReleaseJson(String repo) { throw new UnsupportedOperationException(); }

        void writeOp(String runId, String kind, int session, int status) {
            if (status == -1) env.confirmations.add(runId); else env.confirmations.remove(runId); // HubEngine.gameOpResult order
            String text = "{\"kind\":\"" + kind + "\",\"message\":\"\",\"sessionId\":" + session + ",\"status\":" + status + ",\"ts\":" + env.now() + "}\n";
            try {
                File f = new File(env.runDir(runId), "package-op.json"), tmp = new File(f.getPath() + ".tmp");
                Files.write(tmp.toPath(), text.getBytes(StandardCharsets.US_ASCII));
                Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) { throw new UncheckedIOException(e); }
        }
    }

    // ===================================================================================== shell emulator

    static final class Shell implements ShellBackend {
        final Map<String, File> roots;
        final Env env;
        boolean available = true;
        final List<String> commands = new ArrayList<>();
        Consumer<String> beforeCommand;
        /** What a window-less start does (null: nothing), and whether the game already runs. */
        Runnable wake;
        boolean gameRunning;
        static final int SHELL_UID = 2000;
        /** Folder owners by absolute path; a folder not listed belongs to {@link #defaultOwner} (the game). */
        Map<String, Integer> owners = new HashMap<>();
        java.util.function.IntSupplier defaultOwner = () -> 10167;
        Shell(Map<String, File> roots, Env env) { this.roots = roots; this.env = env; }

        /** mkdir -p as one uid: every folder it creates gets that owner. */
        static void mkdirsAs(Map<String, Integer> owners, File dir, int uid) {
            List<File> created = new ArrayList<>();
            for (File f = dir; f != null && !f.exists(); f = f.getParentFile()) created.add(f);
            dir.mkdirs();
            for (File f : created) owners.put(f.getAbsolutePath(), uid);
        }
        static void forget(Map<String, Integer> owners, File root) {
            String r = root.getAbsolutePath();
            owners.keySet().removeIf(k -> k.equals(r) || k.startsWith(r + File.separator));
        }

        @Override public String name() { return "fake"; }
        @Override public boolean available() { return available; }
        @Override public void close() { }

        @Override public Result run(String command) throws IOException {
            if (env != null) env.tick("shell");
            if (!available) throw new IOException("shell gone");
            commands.add(command);
            if (beforeCommand != null) beforeCommand.accept(command);
            String stat = "stat -c '%n|%s|%Y' ", owner = "stat -c '%n|%u' ";
            if (command.startsWith(stat)) return stat(args(command.substring(stat.length())));
            if (command.startsWith(owner)) return owners(args(command.substring(owner.length())));
            int space = command.indexOf(' ');
            String verb = command.substring(0, space);
            String rest = command.substring(space + 1);
            if (verb.equals("ls") && rest.startsWith("-la ")) return ls(single(args(rest.substring(4))));
            if (verb.equals("sha256sum")) return sha(args(rest));
            if (verb.equals("cat")) {
                String path = single(args(rest));
                if (!path.equals(ShellQuote.RDR_DATA + "/" + SaveBridge.SAVE_LIST)) throw new AssertionError("cat of another file: " + command);
                File f = map(path);
                if (!f.isFile()) return new Result(1, "cat: " + path + ": No such file or directory\n");
                return new Result(0, new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            }
            if (verb.equals("mkdir") && rest.startsWith("-p ")) {
                for (String p : args(rest.substring(3))) {
                    // the folder ownership rule: mkdir -p never reaches into the game's folder (it would make files/rdrvr uid 2000)
                    if (p.startsWith(ShellQuote.GAME_FILES)) throw new AssertionError("mkdir -p in the game's folder: " + command);
                    mkdirsAs(owners, map(p), SHELL_UID);
                }
                return new Result(0, "");
            }
            if (verb.equals("mkdir")) {
                String p = single(args(rest));
                if (!p.startsWith(ShellQuote.RDR_DATA + "/") || p.indexOf('/', ShellQuote.RDR_DATA.length() + 1) >= 0) throw new AssertionError("mkdir outside rdrvr: " + command);
                File d = map(p);
                if (d.exists()) return new Result(1, "mkdir: '" + p + "': File exists\n");
                if (!d.getParentFile().isDirectory()) return new Result(1, "mkdir: '" + p + "': No such file or directory\n");
                if (!d.mkdir()) throw new IOException("fake mkdir " + p);
                owners.put(d.getAbsolutePath(), SHELL_UID);
                return new Result(0, "");
            }
            if (verb.equals("cp") && rest.startsWith("-p ")) {
                List<String> a = args(rest.substring(3));
                if (a.size() != 2) throw new AssertionError("cp takes one file: " + command);
                File from = map(a.get(0)), to = map(a.get(1));
                if (!from.isFile() || !to.getParentFile().isDirectory()) return new Result(1, "cp: " + a.get(0) + ": No such file or directory\n");
                Files.copy(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                return new Result(0, "");
            }
            if (verb.equals("rm") && rest.startsWith("-rf ")) {
                String p = single(args(rest.substring(4)));
                if (!p.matches(java.util.regex.Pattern.quote(ShellQuote.HUB_SAVES) + "/[0-9]{8}-[0-9]{6}-[0-9a-f]{8}")) throw new AssertionError("rm -rf outside the Hub backup: " + command);
                deleteTree(map(p));
                return new Result(0, "");
            }
            // the window-less game start (GameJob.wakeGame); without {@link #wake} the fake game does nothing
            if (command.equals("pidof com.rockstargames.rdr")) return gameRunning ? new Result(0, "4711\n") : new Result(1, "");
            if (command.startsWith("am broadcast ") && wake != null) wake.run();
            if (command.equals("am broadcast -n com.rockstargames.rdr/androidx.profileinstaller.ProfileInstallReceiver -a androidx.profileinstaller.action.BENCHMARK_OPERATION --include-stopped-packages")
                    || command.equals("am force-stop com.rockstargames.rdr")) return new Result(0, "");
            throw new AssertionError("command outside the allowed set: " + command);
        }

        private Result ls(String path) {
            File d = map(path);
            if (!d.isDirectory()) return new Result(1, "ls: " + path + ": No such file or directory\n");
            StringBuilder out = new StringBuilder("total 8\n");
            File[] files = d.listFiles(); Arrays.sort(files);
            for (File f : files) out.append(f.isDirectory() ? "drwxrws--- 2" : "-rw-rw---- 1").append(" u0_a1 ext_data_rw ")
                    .append(f.isDirectory() ? 4096 : f.length()).append(" 2026-11-17 01:22 ").append(f.getName()).append('\n');
            return new Result(0, out.toString());
        }
        private Result stat(List<String> paths) {
            StringBuilder out = new StringBuilder(); int rc = 0;
            for (String p : paths) { File f = map(p); if (f.exists()) out.append(p).append('|').append(f.length()).append('|').append(f.lastModified() / 1000).append('\n');
                else { out.append("stat: '").append(p).append("': No such file or directory\n"); rc = 1; } }
            return new Result(rc, out.toString());
        }
        /** The owner check: only the game's files/ and files/rdrvr (ShellQuote.quoteOwnerCheck), in any order. */
        private Result owners(List<String> paths) {
            StringBuilder out = new StringBuilder(); int rc = 0;
            for (String p : paths) {
                File f;
                if (p.equals(ShellQuote.RDR_DATA)) f = roots.get(ShellQuote.RDR_DATA);
                else if (p.equals(ShellQuote.GAME_FILES)) f = roots.get(ShellQuote.RDR_DATA).getParentFile();
                else throw new AssertionError("owner check of another path: " + p);
                if (f.exists()) out.append(p).append('|').append(owners.getOrDefault(f.getAbsolutePath(), defaultOwner.getAsInt())).append('\n');
                else { out.append("stat: '").append(p).append("': No such file or directory\n"); rc = 1; }
            }
            return new Result(rc, out.toString());
        }
        private Result sha(List<String> paths) throws IOException {
            StringBuilder out = new StringBuilder(); int rc = 0;
            for (String p : paths) { File f = map(p); if (f.isFile()) out.append(BuildTestSupport.sha(Files.readAllBytes(f.toPath()))).append("  ").append(p).append('\n');
                else { out.append("sha256sum: ").append(p).append(": No such file or directory\n"); rc = 1; } }
            return new Result(rc, out.toString());
        }
        File map(String path) {
            if (!ShellQuote.allowed(path)) throw new AssertionError("path outside the roots: " + path);
            for (Map.Entry<String, File> r : roots.entrySet()) {
                if (path.equals(r.getKey())) return r.getValue();
                if (path.startsWith(r.getKey() + "/")) return new File(r.getValue(), path.substring(r.getKey().length() + 1));
            }
            throw new AssertionError("unmapped " + path);
        }
        /** Only single-quoted arguments are accepted, so an unquoted path in a command fails the test. */
        static List<String> args(String s) {
            List<String> out = new ArrayList<>();
            int i = 0;
            while (i < s.length()) {
                if (s.charAt(i) == ' ') { i++; continue; }
                if (s.charAt(i) != '\'') throw new AssertionError("unquoted argument in: " + s);
                int end = s.indexOf('\'', i + 1);
                if (end < 0) throw new AssertionError("unterminated quote in: " + s);
                out.add(s.substring(i + 1, end));
                i = end + 1;
            }
            return out;
        }
        static String single(List<String> a) { if (a.size() != 1) throw new AssertionError("one path expected"); return a.get(0); }
    }

    // ===================================================================================== packs and keys

    static KeyPair authority() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA"); g.initialize(3072); return g.generateKeyPair();
    }

    /** A signed schema-2 pack from the fixture recipe (manifest + keyId + sequence, RSA-SHA256 over the canonical bytes). */
    static File signedPack(RebuildFixture fx, File out, KeyPair authority, long sequence) throws Exception {
        Map<String, Object> m = new TreeMap<>(fx.signedManifest());
        m.put("keyId", "test-authority"); m.put("sequence", sequence);
        byte[] raw = Json.canonical(m);
        Signature s = Signature.getInstance("SHA256withRSA"); s.initSign(authority.getPrivate()); s.update(raw);
        out.getParentFile().mkdirs();
        try (ZipOutputStream z = new ZipOutputStream(new FileOutputStream(out))) {
            z.putNextEntry(new ZipEntry("manifest.json")); z.write(raw); z.closeEntry();
            z.putNextEntry(new ZipEntry("manifest.sig")); z.write(s.sign()); z.closeEntry();
            File[] files = new File(fx.recipeDir, "files").listFiles(); Arrays.sort(files);
            for (File f : files) { z.putNextEntry(new ZipEntry("files/" + f.getName())); z.write(Files.readAllBytes(f.toPath())); z.closeEntry(); }
        }
        return out;
    }

    static GameJob.Key key(BuildTestSupport.TestKey k) throws IOException { return new GameJob.Key(k.key, k.chain); }

    static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] c = f.isDirectory() ? f.listFiles() : null;
        if (c != null) for (File x : c) deleteTree(x);
        f.delete();
    }
}
