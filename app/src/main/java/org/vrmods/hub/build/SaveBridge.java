package org.vrmods.hub.build;

import java.io.IOException;
import java.util.*;

/**
 * Save transfer for flow (c1) through a uid-2000 shell (docs/GAME-BUILD-PACK.md sections 9.1, 9.3 and 10). This is the
 * ONLY class that builds shell commands. Every command is one of {@code ls -la}, {@code stat -c '%n|%s|%Y'},
 * {@code stat -c '%n|%u'} (only the game's {@code files} and {@code files/rdrvr}, {@link #gameFolder}),
 * {@code sha256sum}, {@code cat} (only the game's {@code save-files.txt}), {@code mkdir -p} (the Hub's own backup folders),
 * {@code mkdir} without {@code -p} (only {@code save-import} and {@code profiles} directly in the game-owned {@code rdrvr}), {@code cp -p} (one file) and
 * {@code rm -rf} (only the Hub's own {@code rdr-saves/<runId>}); every path comes from {@link ShellQuote}. File names read from the device are used only
 * after {@link ShellQuote#safeName} accepts them.
 *
 * <p>Folder ownership rule (proven on a Quest 3S, 2026-11-17): after an uninstall Android removes the game's
 * {@code Android/data} folder. A folder that the shell creates there is owned by uid 2000 and the FUSE layer does not
 * hand it to the game (only the package folder itself is fixed), so the game gets EACCES in {@code files/rdrvr} and can
 * never import. The Hub therefore never creates {@code files} or {@code files/rdrvr}: the game creates them at its first
 * start, and the Hub creates only folders below a game-owned {@code rdrvr} ({@code save-import}, {@code profiles}).</p>
 *
 * <p>Paths in {@link FileInfo#rel} are relative to the game's {@code rdrvr} folder: {@code save-export/<name>},
 * {@code save-files.txt}, {@code vr.cfg}, {@code graphics.cfg} and {@code profiles/<name>}.</p>
 */
public final class SaveBridge {
    public static final String EXPORT = "save-export", IMPORT = "save-import", PROFILES = "profiles", SAVE_LIST = "save-files.txt";
    public static final List<String> CONFIGS = Collections.unmodifiableList(Arrays.asList("save-files.txt", "vr.cfg", "graphics.cfg"));
    private static final int BATCH = 16;

    public static final class FileInfo {
        public final String rel; public final long size, mtimeSec; public final String sha256;
        public FileInfo(String rel, long size, long mtimeSec, String sha256) { this.rel = rel; this.size = size; this.mtimeSec = mtimeSec; this.sha256 = sha256; }
        public boolean isSave() { return rel.startsWith(EXPORT + "/"); }
        public String name() { return rel.substring(rel.lastIndexOf('/') + 1); }
        public Map<String, Object> toJson() { Map<String, Object> m = new TreeMap<>(); m.put("path", rel); m.put("size", size); m.put("sha256", sha256); return m; }
        public static FileInfo fromJson(Map<String, Object> m) {
            return new FileInfo(Journal.str(m, "path"), Journal.num(m, "size"), 0, Journal.str(m, "sha256"));
        }
    }

    /** Android's uid range per user (UserHandle.PER_USER_RANGE): a uid at or above it belongs to a user other than 0. */
    public static final int PER_USER_RANGE = 100000;

    /** The game's {@code files} and {@code files/rdrvr} folders as the owner check sees them. */
    public enum GameFolder {
        /** One or both are missing: the game has not been started since the install. */
        MISSING,
        /** Both exist and are owned by the game's app uid. */
        GAME,
        /** One of them is owned by another uid (e.g. 2000, made by Hub 0.3.0 or adb): the game cannot write there. */
        FOREIGN
    }

    /** What the first start of the new install did with the staged imports. */
    public static final class ImportStatus {
        public final List<String> done = new ArrayList<>(), pending = new ArrayList<>(), hashMismatch = new ArrayList<>(), exportDiffers = new ArrayList<>();
        /** Every staged import was applied with the backed-up bytes. {@link #exportDiffers} is informational only. */
        public boolean complete() { return pending.isEmpty() && hashMismatch.isEmpty() && !done.isEmpty(); }
    }

    private final ShellBackend shell;
    private int commands;

    public SaveBridge(ShellBackend shell) { this.shell = shell; }
    public int commandCount() { return commands; }

    // ------------------------------------------------------------------ reading the game folder

    /** The current saves and configs of the installed modded game, with sizes, mtimes and hashes. Empty when none. */
    public List<FileInfo> sourceFiles() throws IOException {
        List<String> rels = new ArrayList<>();
        for (String name : listFiles(ShellQuote.RDR_DATA + "/" + EXPORT)) rels.add(EXPORT + "/" + name);
        Set<String> top = new HashSet<>(listFiles(ShellQuote.RDR_DATA));
        for (String c : CONFIGS) if (top.contains(c)) rels.add(c);
        for (String name : listFiles(ShellQuote.RDR_DATA + "/" + PROFILES)) rels.add(PROFILES + "/" + name);
        return describe(ShellQuote.RDR_DATA, rels);
    }

    /** Only {@code save-export/*} (the guard-2 re-read before an uninstall). */
    public List<FileInfo> exportFiles() throws IOException {
        List<String> rels = new ArrayList<>();
        for (String name : listFiles(ShellQuote.RDR_DATA + "/" + EXPORT)) rels.add(EXPORT + "/" + name);
        return describe(ShellQuote.RDR_DATA, rels);
    }

    /** True when every save-export file is newer than {@code afterMs} and at least one exists. */
    public static boolean freshExport(List<FileInfo> files, long afterMs) {
        boolean any = false;
        for (FileInfo f : files) if (f.isSave()) { any = true; if (f.mtimeSec * 1000L <= afterMs) return false; }
        return any;
    }

    /**
     * The saves a {@code save-files.txt} lists ({@code <rel>\t<size>\t<mtime>} per line, {@code #} comments), by their
     * export name ({@code '/'} → {@code "__"}) with their size. Null when a line is malformed.
     */
    public static Map<String, Long> listedSaves(String text) {
        if (text == null) return null;
        Map<String, Long> out = new TreeMap<>();
        for (String line : text.replace("\r", "").split("\n")) {
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] t = line.split("\t");
            if (t.length != 3 || t[0].isEmpty() || !t[1].matches("[0-9]{1,15}") || !t[2].matches("-?[0-9]{1,15}")) return null;
            out.put(t[0].replace("/", "__"), Long.parseLong(t[1]));
        }
        return out;
    }

    /** The text of the game's {@code rdrvr/save-files.txt} (written by the kit at every start; a few lines). */
    public String readSaveList() throws IOException {
        ShellBackend.Result r = run("cat " + ShellQuote.quote(ShellQuote.join(ShellQuote.RDR_DATA, SAVE_LIST)), false);
        return r.exitCode == 0 ? r.output : null;
    }

    /** SHA-256 of files in the game's rdrvr folder by relative path; a missing file is absent from the map. */
    public Map<String, String> hashesInGame(List<String> rels) throws IOException { return hashes(ShellQuote.RDR_DATA, rels); }

    /** The new mod imports only {@code <dir>__<file>.SAV} into an empty data folder (kit SaveTransfer). */
    public static boolean importable(String exportName) {
        int p = exportName.indexOf("__");
        if (p <= 0 || exportName.indexOf("__", p + 1) >= 0) return false;
        String dir = exportName.substring(0, p), file = exportName.substring(p + 2);
        return ShellQuote.safeName(dir) && ShellQuote.safeName(file) && !file.contains("__") && file.toUpperCase(Locale.ROOT).endsWith(".SAV") && file.length() > 4;
    }

    // ------------------------------------------------------------------ backup, restore, import check, cleanup

    /** Copies {@code files} to the Hub backup and the Documents copy, then proves both copies by hash. */
    public void backup(String runId, String docsDir, List<FileInfo> files) throws IOException {
        if (!Journal.validRunId(runId) || !ShellQuote.safeName(docsDir)) throw new IllegalArgumentException("folder name");
        String hub = ShellQuote.join(ShellQuote.HUB_SAVES, runId), docs = ShellQuote.join(ShellQuote.DOCS_SAVES, docsDir);
        mkdirs(hub, files); mkdirs(docs, files);
        for (FileInfo f : files) {
            String from = ShellQuote.join(ShellQuote.RDR_DATA, f.rel);
            copy(from, ShellQuote.join(ShellQuote.HUB_SAVES, runId, f.rel));
            copy(from, ShellQuote.join(ShellQuote.DOCS_SAVES, docsDir, f.rel));
        }
        requireHashes(hub, files, "game.savesChanged");
        requireHashes(docs, files, "game.savesChanged");
    }

    /** Proves both save copies (Hub backup and Documents) again against the recorded hashes ({@code game.savesChanged}). */
    public void verifyBackup(String runId, String docsDir, List<FileInfo> files) throws IOException {
        if (!Journal.validRunId(runId) || !ShellQuote.safeName(docsDir)) throw new IOException("game.savesChanged");
        if (files.isEmpty()) throw new IOException("game.savesChanged");
        requireHashes(ShellQuote.join(ShellQuote.HUB_SAVES, runId), files, "game.savesChanged");
        requireHashes(ShellQuote.join(ShellQuote.DOCS_SAVES, docsDir), files, "game.savesChanged");
    }

    /**
     * The owner check (read-only): {@code stat -c '%n|%u'} of exactly {@link ShellQuote#GAME_FILES} and
     * {@link ShellQuote#RDR_DATA}. {@code gameUid} is the game's app uid from PackageManager.
     */
    public GameFolder gameFolder(int gameUid) throws IOException {
        if (gameUid < 10000) throw new IllegalArgumentException("game uid");
        // the shell's /sdcard is user 0's storage; GameJob.preflight refuses flow (c1) for another Android user
        if (gameUid >= PER_USER_RANGE) throw new IllegalArgumentException("game uid of another Android user");
        String files = ShellQuote.GAME_FILES, rdr = ShellQuote.RDR_DATA;
        ShellBackend.Result r = run("stat -c '%n|%u' " + ShellQuote.quoteOwnerCheck(files) + " " + ShellQuote.quoteOwnerCheck(rdr), false);
        Map<String, Long> owners = new HashMap<>();
        int missing = 0;
        for (String line : r.output.split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            int bar = t.lastIndexOf('|');
            String path = bar > 0 ? t.substring(0, bar) : "", uid = bar > 0 ? t.substring(bar + 1) : "";
            if ((files.equals(path) || rdr.equals(path)) && uid.matches("[0-9]{1,10}")) owners.put(path, Long.parseLong(uid));
            else if (t.contains("No such file")) missing++;
            else throw new IOException("game.shellUnavailable");
        }
        if (r.exitCode != 0 && missing == 0) throw new IOException("game.shellUnavailable");
        Long f = owners.get(files), d = owners.get(rdr);
        if (f != null && f != gameUid || d != null && d != gameUid) return GameFolder.FOREIGN;
        if (f == null || d == null) {
            if (missing == 0) throw new IOException("game.shellUnavailable"); // neither listed nor reported missing
            return GameFolder.MISSING;
        }
        return GameFolder.GAME;
    }

    /**
     * Stages the backed-up saves as imports and puts the configs back, then proves the staged copies by hash. A save whose
     * {@code .done} already holds the backed-up bytes was imported by a game start after an earlier restore (the Hub died
     * before it recorded SAVES_RESTORED): it is not staged again, and the configs are left alone, so newer progress made
     * since that start is never overwritten. A save whose {@code save-export} copy already holds the backed-up bytes was
     * imported from the base APK at the first start (section 14): it is not staged either, but the configs are still
     * restored (that start ran before any config existed).
     *
     * <p>First the owner check ({@link #gameFolder}): with {@code files} or {@code rdrvr} missing nothing is done and the
     * result is false (the game must be started once); a folder of another uid is {@code game.dataFolderNotGame} (nothing
     * is deleted). Only folders below the game-owned {@code rdrvr} are created.</p>
     */
    public boolean restore(String runId, List<FileInfo> files, int gameUid) throws IOException {
        if (!Journal.validRunId(runId)) throw new IllegalArgumentException("runId");
        GameFolder folder = gameFolder(gameUid);
        if (folder == GameFolder.MISSING) return false;
        if (folder != GameFolder.GAME) throw new IOException("game.dataFolderNotGame");
        boolean profiles = false;
        for (FileInfo f : files) profiles |= f.rel.startsWith(PROFILES + "/");
        Set<String> imports = new HashSet<>(listFiles(ShellQuote.RDR_DATA + "/" + IMPORT));
        List<String> doneRels = new ArrayList<>();
        for (FileInfo f : files) if (f.isSave() && imports.contains(f.name() + ".done")) doneRels.add(IMPORT + "/" + f.name() + ".done");
        Map<String, String> doneHashes = hashes(ShellQuote.RDR_DATA, doneRels);
        Set<String> applied = new HashSet<>(), inExport = exportEqualsBackup(files);
        for (FileInfo f : files) if (f.isSave() && f.sha256.equals(doneHashes.get(IMPORT + "/" + f.name() + ".done"))) applied.add(f.name());
        // mkdir WITHOUT -p: if files/ or rdrvr vanished since the owner check (the player clearing the folder during a
        // Retry), the mkdir fails instead of recreating them as uid 2000; the job then waits for the first start again.
        if (!mkdirInRdr(IMPORT) || profiles && !mkdirInRdr(PROFILES)) return false;
        List<FileInfo> staged = new ArrayList<>();
        for (FileInfo f : files) {
            if (SAVE_LIST.equals(f.rel)) continue; // written by the game at every start
            if (f.isSave() ? applied.contains(f.name()) || inExport.contains(f.name()) : !applied.isEmpty()) continue; // already in the game
            String target = f.isSave() ? IMPORT + "/" + f.name() : f.rel;
            copy(ShellQuote.join(ShellQuote.HUB_SAVES, runId, f.rel), ShellQuote.join(ShellQuote.RDR_DATA, target));
            staged.add(new FileInfo(target, f.size, 0, f.sha256));
        }
        requireHashes(ShellQuote.RDR_DATA, staged, "game.storage");
        return true;
    }

    /**
     * After the first start: each import was renamed to {@code .done} with unchanged bytes, or the save's
     * {@code save-export} copy holds the backed-up bytes (imported from the base APK, section 14). A later export that
     * differs is informational ({@link ImportStatus#exportDiffers}).
     */
    public ImportStatus importStatus(List<FileInfo> files) throws IOException {
        ImportStatus status = new ImportStatus();
        Set<String> imports = new HashSet<>(listFiles(ShellQuote.RDR_DATA + "/" + IMPORT));
        Set<String> exports = new HashSet<>(listFiles(ShellQuote.RDR_DATA + "/" + EXPORT));
        List<String> doneRels = new ArrayList<>(), exportRels = new ArrayList<>();
        Map<String, String> want = new HashMap<>();
        for (FileInfo f : files) if (f.isSave()) { want.put(f.name(), f.sha256); if (exports.contains(f.name())) exportRels.add(EXPORT + "/" + f.name()); }
        Map<String, String> exported = hashes(ShellQuote.RDR_DATA, exportRels);
        for (FileInfo f : files) {
            if (!f.isSave()) continue;
            String n = f.name();
            if (f.sha256.equals(exported.get(EXPORT + "/" + n))) { status.done.add(n); continue; }
            if (imports.contains(n + ".done") && !imports.contains(n)) { status.done.add(n); doneRels.add(IMPORT + "/" + n + ".done"); }
            else status.pending.add(n);
        }
        Map<String, String> got = hashes(ShellQuote.RDR_DATA, doneRels);
        for (String rel : doneRels) {
            String n = rel.substring(IMPORT.length() + 1, rel.length() - 5);
            if (!want.get(n).equals(got.get(rel))) status.hashMismatch.add(n);
        }
        for (String rel : exportRels) { String n = rel.substring(EXPORT.length() + 1); if (!want.get(n).equals(exported.get(rel))) status.exportDiffers.add(n); }
        return status;
    }

    /** Backed-up saves whose current {@code save-export} copy holds exactly the backed-up bytes. */
    private Set<String> exportEqualsBackup(List<FileInfo> files) throws IOException {
        Set<String> exports = new HashSet<>(listFiles(ShellQuote.RDR_DATA + "/" + EXPORT));
        List<String> rels = new ArrayList<>();
        for (FileInfo f : files) if (f.isSave() && exports.contains(f.name())) rels.add(EXPORT + "/" + f.name());
        Map<String, String> got = hashes(ShellQuote.RDR_DATA, rels);
        Set<String> out = new HashSet<>();
        for (FileInfo f : files) if (f.isSave() && f.sha256.equals(got.get(EXPORT + "/" + f.name()))) out.add(f.name());
        return out;
    }

    /**
     * {@code mkdir} (no {@code -p}) of one folder directly in the game-owned {@code rdrvr}. True when it exists afterwards
     * ("File exists" counts); false when its parent is gone ("No such file"), so nothing above {@code rdrvr} is ever created.
     */
    private boolean mkdirInRdr(String name) throws IOException {
        ShellBackend.Result r = run("mkdir " + ShellQuote.quote(ShellQuote.join(ShellQuote.RDR_DATA, name)), false);
        if (r.exitCode == 0 || r.output.contains("File exists")) return true;
        if (r.output.contains("No such file")) return false;
        throw new IOException("game.shellUnavailable");
    }

    /** Removes the Hub's own backup folder of this run (never the Documents copy). */
    public void cleanup(String runId) throws IOException {
        run("rm -rf " + ShellQuote.quote(ShellQuote.join(ShellQuote.HUB_SAVES, runId)), true);
    }

    // ------------------------------------------------------------------ primitives

    /** Regular files directly in {@code dir} whose names are safe. A missing folder is empty. */
    List<String> listFiles(String dir) throws IOException {
        ShellBackend.Result r = run("ls -la " + ShellQuote.quote(dir), false);
        List<String> names = new ArrayList<>();
        if (r.exitCode != 0) {
            if (r.output.contains("No such file")) return names;
            throw new IOException("game.shellUnavailable");
        }
        for (String line : r.output.split("\n")) {
            String[] t = line.trim().split("\\s+");
            if (t.length < 8 || t[0].isEmpty() || t[0].charAt(0) != '-') continue;
            boolean toybox = t.length == 8, busybox = t.length == 9 && t[5].matches("[A-Z][a-z]{2}");
            if (!toybox && !busybox) continue; // a name with spaces: never used
            String name = t[t.length - 1];
            if (ShellQuote.safeName(name)) names.add(name);
        }
        Collections.sort(names);
        return names;
    }

    private List<FileInfo> describe(String root, List<String> rels) throws IOException {
        List<FileInfo> out = new ArrayList<>();
        Map<String, long[]> stats = new HashMap<>();
        for (List<String> batch : batches(rels)) {
            StringBuilder c = new StringBuilder("stat -c '%n|%s|%Y'");
            for (String rel : batch) c.append(' ').append(ShellQuote.quote(ShellQuote.join(root, rel)));
            ShellBackend.Result r = run(c.toString(), true);
            for (String line : r.output.split("\n")) {
                String[] p = line.trim().split("\\|");
                if (p.length == 3 && p[0].startsWith(root + "/") && p[1].matches("[0-9]{1,15}") && p[2].matches("[0-9]{1,15}"))
                    stats.put(p[0].substring(root.length() + 1), new long[]{Long.parseLong(p[1]), Long.parseLong(p[2])});
            }
        }
        Map<String, String> sums = hashes(root, rels);
        for (String rel : rels) {
            long[] s = stats.get(rel); String h = sums.get(rel);
            if (s == null || h == null) throw new IOException("game.shellUnavailable");
            out.add(new FileInfo(rel, s[0], s[1], h));
        }
        return out;
    }

    private Map<String, String> hashes(String root, List<String> rels) throws IOException {
        Map<String, String> out = new HashMap<>();
        for (List<String> batch : batches(rels)) {
            StringBuilder c = new StringBuilder("sha256sum");
            for (String rel : batch) c.append(' ').append(ShellQuote.quote(ShellQuote.join(root, rel)));
            ShellBackend.Result r = run(c.toString(), false);
            for (String line : r.output.split("\n")) {
                String t = line.trim();
                if (t.length() < 67 || !t.substring(0, 64).matches("[0-9a-f]{64}")) continue;
                String path = t.substring(64).trim();
                if (path.startsWith(root + "/")) out.put(path.substring(root.length() + 1), t.substring(0, 64));
            }
        }
        return out;
    }

    private void requireHashes(String root, List<FileInfo> files, String key) throws IOException {
        List<String> rels = new ArrayList<>();
        for (FileInfo f : files) rels.add(f.rel);
        Map<String, String> got = hashes(root, rels);
        for (FileInfo f : files) if (!f.sha256.equals(got.get(f.rel))) throw new IOException(key);
    }

    private void mkdirs(String base, List<FileInfo> files) throws IOException {
        Set<String> dirs = new TreeSet<>();
        dirs.add(base);
        for (FileInfo f : files) { int slash = f.rel.lastIndexOf('/'); if (slash > 0) dirs.add(base + "/" + f.rel.substring(0, slash)); }
        StringBuilder c = new StringBuilder("mkdir -p");
        for (String d : dirs) c.append(' ').append(ShellQuote.quote(d));
        run(c.toString(), true);
    }

    private void copy(String from, String to) throws IOException {
        run("cp -p " + ShellQuote.quote(from) + " " + ShellQuote.quote(to), true);
    }

    private ShellBackend.Result run(String command, boolean requireSuccess) throws IOException {
        if (shell == null) throw new IOException("game.shellUnavailable");
        commands++;
        ShellBackend.Result r;
        try { r = shell.run(command); }
        catch (IOException e) { throw new IOException("game.shellUnavailable", e); }
        if (r == null) throw new IOException("game.shellUnavailable");
        if (requireSuccess && r.exitCode != 0) throw new IOException("game.shellUnavailable");
        return r;
    }

    private static List<List<String>> batches(List<String> all) {
        List<List<String>> out = new ArrayList<>();
        for (int i = 0; i < all.size(); i += BATCH) out.add(all.subList(i, Math.min(all.size(), i + BATCH)));
        return out;
    }
}
