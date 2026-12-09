package org.vrmods.hub.build;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Saves without a shell (flow c1, docs/GAME-BUILD-PACK.md section 14). Pure Java: the formats and checks only; the SAF
 * folder access lives in {@code game/SavesFolder}.
 * <ul>
 *   <li>The Documents save list ({@code Documents/RDR1VR/saves[/set-N]/save-list.txt}, written by the VR mod at every
 *       game start with saves): {@link #parse}, {@link #choose}, {@link #validate}, {@link #confirm}.</li>
 *   <li>The saves the Hub packs into the base it builds ({@code assets/rdrvr/save-import/*}): {@link #importTxt},
 *       {@link #validName}.</li>
 * </ul>
 */
public final class PickedSaves {
    private PickedSaves() { }

    /** The list file in each Documents set folder. */
    public static final String LIST = "save-list.txt";
    public static final String LIST_HEADER = "# rdrvr documents save list v1";
    public static final String IMPORT_HEADER = "# rdrvr apk save import v1";
    /** The save import index inside the base APK. */
    public static final String IMPORT_TXT = RecipePack.HUB_RESERVED + "import.txt";
    /** Set folders in the order the mod tries them: the root, then set-2 … set-9. */
    public static final List<String> SETS = Collections.unmodifiableList(Arrays.asList("", "set-2", "set-3", "set-4", "set-5", "set-6", "set-7", "set-8", "set-9"));
    public static final int MAX_SAVES = 32;
    public static final long MAX_SAVE = 64L << 20, MAX_TOTAL = 256L << 20;
    public static final int MAX_LIST = 64 * 1024;
    private static final Pattern NAME = Pattern.compile("(?i)[A-Za-z0-9._-]+__(RDR2SAVE[0-9]{1,2}|RDR2EXTRAS)\\.SAV");
    private static final Pattern HEX64 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern NUM = Pattern.compile("[0-9]{1,15}");
    private static final Pattern MTIME = Pattern.compile("-?[0-9]{1,15}");
    private static final Pattern BUILD = Pattern.compile("[\\x21-\\x7e]{1,80}");
    private static final Pattern KEY = Pattern.compile("[a-z][A-Za-z0-9]{0,31}");
    private static final List<String> IMPORT_STATES = Arrays.asList("none", "imported", "skipped", "failed");

    /** One save line of a Documents list. {@link #flat} is the save-export name ({@code '/'} → {@code "__"}). */
    public static final class Save {
        public final String rel, flat, sha256; public final long size, mtime;
        Save(String rel, long size, long mtime, String sha256) { this.rel = rel; this.flat = rel.replace("/", "__"); this.size = size; this.mtime = mtime; this.sha256 = sha256; }
    }

    /** A parsed Documents list (1.1). */
    public static final class SaveList {
        public long written;
        public String build = "", apkImportId = "-", apkImportState = "none";
        public final List<Save> saves = new ArrayList<>();
        public Save save(String flat) { for (Save s : saves) if (s.flat.equals(flat)) return s; return null; }
    }

    /** A set folder as the picker sees it: its list text and the files present (name → size). */
    public static final class Candidate {
        public final String set; public final String listText; public final Map<String, Long> files;
        public Candidate(String set, String listText, Map<String, Long> files) { this.set = set; this.listText = listText; this.files = files; }
    }

    /** The newest usable set: its folder, list text and parsed list. */
    public static final class Choice {
        public final String set, listText; public final SaveList list;
        Choice(String set, String listText, SaveList list) { this.set = set; this.listText = listText; this.list = list; }
    }

    /** The result of copying the chosen set into the Hub's {@code picked} folder. */
    public static final class Copy {
        public final List<SaveBridge.FileInfo> files; public final long written; public final String set;
        public Copy(List<SaveBridge.FileInfo> files, long written, String set) { this.files = Collections.unmodifiableList(new ArrayList<>(files)); this.written = written; this.set = set; }
    }

    // ------------------------------------------------------------------ names

    /** A save name the Hub may pack and the mod imports into an empty data folder ({@code <dir>__RDR2SAVE<n>.SAV}). */
    public static boolean validName(String flat) {
        return flat != null && flat.length() <= 96 && NAME.matcher(flat).matches() && SaveBridge.importable(flat);
    }

    // ------------------------------------------------------------------ Documents list (1.1)

    /** Parses a Documents list; null when anything is malformed or out of the limits. */
    public static SaveList parse(String text) {
        if (text == null || text.length() > MAX_LIST) return null;
        SaveList out = new SaveList();
        Set<String> seenKeys = new HashSet<>(), names = new HashSet<>();
        boolean header = false, ended = false;
        long total = 0;
        for (String line : text.split("\n", -1)) {
            if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
            if (line.isEmpty()) continue;
            if (ended) return null; // nothing after end
            if (line.startsWith("#")) { if (LIST_HEADER.equals(line)) header = true; continue; }
            String[] t = line.split("\t", -1);
            switch (t[0]) {
                case "written":
                    if (t.length != 2 || !NUM.matcher(t[1]).matches() || !seenKeys.add("written")) return null;
                    out.written = Long.parseLong(t[1]); break;
                case "build":
                    if (t.length != 2 || !BUILD.matcher(t[1]).matches() || !seenKeys.add("build")) return null;
                    out.build = t[1]; break;
                case "apkImport":
                    if (t.length != 3 || !("-".equals(t[1]) || Journal.validRunId(t[1])) || !IMPORT_STATES.contains(t[2]) || !seenKeys.add("apkImport")) return null;
                    out.apkImportId = t[1]; out.apkImportState = t[2]; break;
                case "save": {
                    if (t.length != 5 || !NUM.matcher(t[2]).matches() || !MTIME.matcher(t[3]).matches() || !HEX64.matcher(t[4]).matches()) return null;
                    String rel = t[1];
                    int slash = rel.indexOf('/');
                    if (slash <= 0 || rel.indexOf('/', slash + 1) >= 0) return null;
                    String dir = rel.substring(0, slash);
                    if (".".equals(dir) || "..".equals(dir)) return null;
                    Save s = new Save(rel, Long.parseLong(t[2]), Long.parseLong(t[3]), t[4]);
                    if (!validName(s.flat) || !names.add(s.flat.toUpperCase(Locale.ROOT))) return null;
                    if (s.size < 1 || s.size > MAX_SAVE || (total += s.size) > MAX_TOTAL || out.saves.size() >= MAX_SAVES) return null;
                    out.saves.add(s);
                    break;
                }
                case "end":
                    if (t.length != 2 || !NUM.matcher(t[1]).matches() || Long.parseLong(t[1]) != out.saves.size()) return null;
                    ended = true; break;
                default:
                    // a later list version may add keys; an unknown key never carries a save
                    if (!KEY.matcher(t[0]).matches()) return null;
            }
        }
        if (!header || !ended || !seenKeys.contains("written") || out.saves.isEmpty()) return null;
        return out;
    }

    /**
     * The newest set (largest {@code written}) whose list parses and whose listed files are all present with the listed
     * sizes. Null when none is usable. Ties keep the earlier set in {@link #SETS} order.
     */
    public static Choice choose(List<Candidate> candidates) {
        Choice best = null;
        for (Candidate c : candidates) {
            SaveList list = parse(c.listText);
            if (list == null) continue;
            boolean complete = true;
            for (Save s : list.saves) { Long size = c.files.get(s.flat); if (size == null || size != s.size) { complete = false; break; } }
            if (!complete) continue;
            if (best == null || list.written > best.list.written) best = new Choice(c.set, c.listText, list);
        }
        return best;
    }

    /**
     * Checks a copied set ({@code dir/save-list.txt} plus the listed files) and returns the saves as
     * {@code save-export/<flat>} entries. Throws {@code game.savesFolderInvalid} on any difference.
     */
    public static List<SaveBridge.FileInfo> validate(File dir) throws IOException {
        File listFile = new File(dir, LIST);
        if (!listFile.isFile() || listFile.length() > MAX_LIST) throw new IOException("game.savesFolderInvalid");
        SaveList list = parse(new String(Files.readAllBytes(listFile.toPath()), StandardCharsets.UTF_8));
        if (list == null) throw new IOException("game.savesFolderInvalid");
        List<SaveBridge.FileInfo> out = new ArrayList<>();
        for (Save s : list.saves) {
            File f = new File(dir, s.flat);
            if (!f.isFile() || f.length() != s.size || !s.sha256.equals(fileSha256(f))) throw new IOException("game.savesFolderInvalid");
            out.add(new SaveBridge.FileInfo(SaveBridge.EXPORT + "/" + s.flat, s.size, Math.max(0, s.mtime), s.sha256));
        }
        out.sort(Comparator.comparing(f -> f.rel));
        return out;
    }

    // ------------------------------------------------------------------ APK import (1.2)

    /** The canonical {@code import.txt} bytes: header, id, then one line per save sorted by name. */
    public static byte[] importTxt(String runId, List<SaveBridge.FileInfo> saves) {
        if (!Journal.validRunId(runId)) throw new IllegalArgumentException("runId");
        List<SaveBridge.FileInfo> sorted = new ArrayList<>();
        for (SaveBridge.FileInfo f : saves) if (f.isSave()) sorted.add(f);
        sorted.sort(Comparator.comparing(SaveBridge.FileInfo::name));
        if (sorted.isEmpty() || sorted.size() > MAX_SAVES) throw new IllegalArgumentException("save count");
        StringBuilder b = new StringBuilder(IMPORT_HEADER).append('\n').append("id\t").append(runId).append('\n');
        long total = 0;
        for (SaveBridge.FileInfo f : sorted) {
            if (!validName(f.name()) || f.size < 1 || f.size > MAX_SAVE || !HEX64.matcher(f.sha256).matches()) throw new IllegalArgumentException("save " + f.name());
            if ((total += f.size) > MAX_TOTAL) throw new IllegalArgumentException("total size");
            b.append("save\t").append(f.name()).append('\t').append(f.size).append('\t').append(f.sha256).append('\n');
        }
        return b.toString().getBytes(StandardCharsets.US_ASCII);
    }

    // ------------------------------------------------------------------ import check (folder source)

    /**
     * The import check of the folder source after the reinstall: {@code "done"} when a list written after the install
     * either reports this run's APK import as imported or lists every backed-up save with its hash; {@code "wait"} when
     * there is no usable list yet or it is not newer than the install; {@code "mismatch"} when the mod reports this run's
     * import as skipped or failed, or a backed-up save is listed with another hash.
     */
    public static String confirm(String listText, List<SaveBridge.FileInfo> backed, String runId, long installedAtMs) {
        SaveList list = parse(listText);
        if (list == null || list.written * 1000L <= installedAtMs) return "wait";
        if (runId.equals(list.apkImportId)) {
            if ("imported".equals(list.apkImportState)) return "done";
            if ("skipped".equals(list.apkImportState) || "failed".equals(list.apkImportState)) return "mismatch";
        }
        boolean all = true, any = false;
        for (SaveBridge.FileInfo f : backed) {
            if (!f.isSave()) continue;
            any = true;
            Save s = list.save(f.name());
            if (s == null) { all = false; continue; }
            if (!s.sha256.equals(f.sha256)) return "mismatch";
        }
        return any && all ? "done" : "wait";
    }

    static String fileSha256(File f) throws IOException {
        MessageDigest md = GameContent.sha256();
        try (InputStream in = new BufferedInputStream(new FileInputStream(f), 1 << 16)) {
            byte[] buf = new byte[1 << 16]; int r;
            while ((r = in.read(buf)) > 0) md.update(buf, 0, r);
        }
        return GameContent.hex(md.digest());
    }
}
