package org.vrmods.hub.build;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;

/**
 * The GameJob journal {@code <files>/rdr-jobs/<runId>/journal.json} (docs/GAME-BUILD-PACK.md 9.1, 9.2). Canonical JSON,
 * written {@code journal.json.tmp} → fsync → rename, with the previous version kept as {@code journal.json.bak}.
 * Pure Java. Extra fields written by this class (all optional when read): {@code confirmTyped} (the typed confirmation phrase),
 * {@code saves.docsDir} (the Documents copy folder name) and {@code error.detail} (a short ASCII class name).
 * Section 14 adds {@code saves.source} ({@link #SOURCE_SHELL} or {@link #SOURCE_FOLDER}), {@code saves.packed} (sha256 of
 * the {@code import.txt} packed into the base, empty when none), {@code saves.folderWritten} (unix seconds of the copied
 * Documents list), {@code saves.installedAt} (ms) and {@code payload.saveImport} (the payload's mod imports packed saves).
 */
public final class Journal {
    public static final String FILE = "journal.json";
    public static final String FLOW_FIRST_INSTALL = "first-install", FLOW_KEY_UPDATE = "key-update", FLOW_MIGRATE = "migrate";
    public static final String DONE = "DONE", FAILED = "FAILED", CANCELLED = "CANCELLED";
    public static final String W_NONE = "", W_USER_CONFIRM = "USER_CONFIRM", W_GAME_START_EXPORT = "GAME_START_EXPORT",
            W_GAME_START_IMPORT = "GAME_START_IMPORT", W_SHELL = "SHELL", W_SPACE = "SPACE", W_RETRY = "RETRY",
            /** (c1) VERIFIED: the new install's {@code files/rdrvr} does not exist yet; the game must create it (one start). */
            W_GAME_FIRST_START = "GAME_FIRST_START",
            /** (c1, folder source) the player must choose Documents/RDR1VR/saves again (no tree, or its permission is gone). */
            W_SAVES_FOLDER = "SAVES_FOLDER";
    private static final List<String> WAITING = Arrays.asList(W_NONE, W_USER_CONFIRM, W_GAME_START_EXPORT, W_GAME_START_IMPORT, W_SHELL, W_SPACE, W_RETRY,
            W_GAME_FIRST_START, W_SAVES_FOLDER);
    /** (c1) where the saves come from: the local ADB shell, or the Documents folder the player chose (SAF). */
    public static final String SOURCE_SHELL = "shell", SOURCE_FOLDER = "folder";
    /**
     * op.status before the system call returned (it may not have happened: a resume asks again), and after it returned
     * while no result has arrived. PackageInstaller statuses are -1..7, and canonical JSON has no sign.
     */
    public static final long OP_REQUESTED = 99, OP_SENT = 98;
    public static final int MAX_HISTORY = 64;

    public static final List<String> STATES_A = Collections.unmodifiableList(Arrays.asList(
            "CREATED", "PREFLIGHT_OK", "KEY_READY", "PAYLOAD_OK", "SET_BUILT", "UNINSTALLED", "INSTALLED", "VERIFIED", DONE));
    public static final List<String> STATES_B = Collections.unmodifiableList(Arrays.asList(
            "CREATED", "PREFLIGHT_OK", "KEY_READY", "PAYLOAD_OK", "SET_BUILT", "INSTALLED", "VERIFIED", DONE));
    public static final List<String> STATES_C1 = Collections.unmodifiableList(Arrays.asList(
            "CREATED", "PREFLIGHT_OK", "KEY_READY", "PAYLOAD_OK", "SET_BUILT", "SAVES_EXPORTED", "SAVES_BACKED_UP", "SAVES_PACKED",
            "UNINSTALLED", "INSTALLED", "VERIFIED", "SAVES_RESTORED", DONE));

    private final File dir;
    private final Map<String, Object> data;

    private Journal(File dir, Map<String, Object> data) { this.dir = dir; this.data = data; }

    /** A new CREATED journal (not yet written). */
    public static Journal create(File runDir, String runId, String flow, String packageName, long now) {
        if (!validRunId(runId)) throw new IllegalArgumentException("runId");
        if (states(flow) == null) throw new IllegalArgumentException("flow");
        Map<String, Object> d = new TreeMap<>();
        d.put("formatVersion", 1L); d.put("runId", runId); d.put("flow", flow); d.put("modId", "rdr1"); d.put("packageName", packageName);
        d.put("state", "CREATED"); d.put("waiting", W_NONE); d.put("createdAt", now); d.put("updatedAt", now); d.put("attempt", 0L);
        d.put("installedClass", ""); d.put("installedSignerSha256", ""); d.put("keySha256", "");
        d.put("payload", new TreeMap<String, Object>());
        Map<String, Object> set = new TreeMap<>(); set.put("apks", new ArrayList<Object>()); d.put("set", set);
        Map<String, Object> saves = new TreeMap<>(); saves.put("waived", false); saves.put("waiverTyped", ""); saves.put("exportAfter", 0L);
        saves.put("files", new ArrayList<Object>()); d.put("saves", saves);
        d.put("op", new TreeMap<String, Object>()); d.put("error", new TreeMap<String, Object>());
        List<Object> history = new ArrayList<>(); history.add(historyItem("CREATED", now)); d.put("history", history);
        return new Journal(runDir, d);
    }

    /** Loads {@code runDir/journal.json}, falling back to {@code .bak}. Throws when neither is a readable journal. */
    public static Journal load(File runDir) throws IOException {
        IOException first = null;
        for (String name : new String[]{FILE, FILE + ".bak"}) {
            File f = new File(runDir, name);
            if (!f.isFile()) continue;
            try {
                if (f.length() > 1 << 20) throw new IOException("journal too large");
                Map<String, Object> d = Json.asObject(Json.parse(Files.readAllBytes(f.toPath())));
                Journal j = new Journal(runDir, normalize(d));
                j.check();
                return j;
            } catch (IOException | RuntimeException e) { if (first == null) first = e instanceof IOException ? (IOException) e : new IOException(e.toString()); }
        }
        throw first != null ? first : new FileNotFoundException("no journal in " + runDir.getName());
    }

    /** Writes the journal atomically (tmp, fsync, keep .bak, rename). */
    public synchronized void save(long now) throws IOException {
        data.put("updatedAt", now);
        byte[] bytes = Json.canonical(data);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("game.storage");
        File tmp = new File(dir, FILE + ".tmp"), cur = new File(dir, FILE), bak = new File(dir, FILE + ".bak");
        try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(bytes); out.getFD().sync(); }
        if (cur.isFile()) Files.copy(cur.toPath(), bak.toPath(), StandardCopyOption.REPLACE_EXISTING);
        try { Files.move(tmp.toPath(), cur.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
        catch (java.nio.file.AtomicMoveNotSupportedException e) { Files.move(tmp.toPath(), cur.toPath(), StandardCopyOption.REPLACE_EXISTING); }
    }

    // ------------------------------------------------------------------ accessors

    public File dir() { return dir; }
    public String runId() { return str(data, "runId"); }
    public String flow() { return str(data, "flow"); }
    public String packageName() { return str(data, "packageName"); }
    public String state() { return str(data, "state"); }
    public String waiting() { return str(data, "waiting"); }
    public long createdAt() { return num(data, "createdAt"); }
    public long attempt() { return num(data, "attempt"); }
    public List<String> states() { return states(flow()); }
    public boolean terminal() { return isTerminal(state()); }
    public static boolean isTerminal(String state) { return DONE.equals(state) || FAILED.equals(state) || CANCELLED.equals(state); }
    /** True once the installed game was removed (flows a and c1): FAILED and CANCELLED are not allowed any more. */
    public boolean pastUninstall() {
        List<String> s = states(); int u = s.indexOf("UNINSTALLED"), i = s.indexOf(state());
        return u >= 0 && i >= u;
    }
    public int index(String state) { return states().indexOf(state); }
    public boolean reached(String state) { int want = index(state), cur = index(state()); return want >= 0 && cur >= want; }

    public String installedClass() { return str(data, "installedClass"); }
    public String installedSigner() { return str(data, "installedSignerSha256"); }
    public String keySha256() { return str(data, "keySha256"); }
    public String confirmTyped() { return str(data, "confirmTyped"); }
    public Map<String, Object> payload() { return obj(data, "payload"); }
    public Map<String, Object> saves() { return obj(data, "saves"); }
    public Map<String, Object> op() { return obj(data, "op"); }
    public Map<String, Object> error() { return obj(data, "error"); }
    public String errorCode() { return str(error(), "code"); }
    public List<Map<String, Object>> setApks() { return list(obj(data, "set"), "apks"); }
    public List<Map<String, Object>> saveFiles() { return list(saves(), "files"); }
    public boolean savesWaived() { return Boolean.TRUE.equals(saves().get("waived")); }
    /** Waiting GAME_FIRST_START although the player selected Continue and the Hub started the game's process itself. */
    public boolean folderMissing() { return W_GAME_FIRST_START.equals(waiting()) && Boolean.TRUE.equals(saves().get("folderMissing")); }
    public long exportAfter() { return num(saves(), "exportAfter"); }
    /** (c1) {@link #SOURCE_SHELL}, {@link #SOURCE_FOLDER}, or empty before preflight decided. */
    public String savesSource() { return str(saves(), "source"); }
    public boolean folderSource() { return SOURCE_FOLDER.equals(savesSource()); }
    /** The payload's mod imports {@code assets/rdrvr/save-import/*} from its own base (build.json feature). */
    public boolean payloadSaveImport() { return Boolean.TRUE.equals(payload().get("saveImport")); }
    public List<Map<String, Object>> history() { return list(data, "history"); }
    /** A deep copy for display (canonical-JSON value model). */
    public Map<String, Object> snapshot() { return copy(data); }

    // ------------------------------------------------------------------ mutators (callers save)

    public void setState(String state, long now) {
        if (!states().contains(state) && !isTerminal(state)) throw new IllegalArgumentException("state " + state);
        data.put("state", state);
        List<Map<String, Object>> h = history();
        h.add(historyItem(state, now));
        while (h.size() > MAX_HISTORY) h.remove(0);
    }
    public void setWaiting(String waiting) {
        if (!WAITING.contains(waiting)) throw new IllegalArgumentException("waiting " + waiting);
        data.put("waiting", waiting);
    }
    public void setError(String code, String detail) {
        Map<String, Object> e = new TreeMap<>();
        if (code != null && !code.isEmpty()) {
            e.put("code", ascii(code, 80)); e.put("state", state());
            if (detail != null && !detail.isEmpty()) e.put("detail", ascii(detail, 120));
        }
        data.put("error", e);
    }
    /** Also drops "storageNeed": a space check puts it right before it throws, so only the error it caused carries it. */
    public void clearError() { data.put("error", new TreeMap<String, Object>()); data.remove("storageNeed"); }
    public void bumpAttempt() { data.put("attempt", attempt() + 1); }
    public void put(String key, Object value) { data.put(key, value); }
    public void setPayload(Map<String, Object> payload) { data.put("payload", new TreeMap<>(payload)); }
    public void setSet(List<Map<String, Object>> apks) { Map<String, Object> s = new TreeMap<>(); s.put("apks", new ArrayList<Object>(apks)); data.put("set", s); }
    public void setSaves(String key, Object value) { saves().put(key, value); }
    public void setOp(String kind, long sessionId, long status, long ts) {
        Map<String, Object> op = new TreeMap<>(); op.put("kind", kind); op.put("sessionId", sessionId); op.put("status", status); op.put("ts", ts);
        data.put("op", op);
    }
    public void clearOp() { data.put("op", new TreeMap<String, Object>()); }

    // ------------------------------------------------------------------ helpers

    public static List<String> states(String flow) {
        if (FLOW_FIRST_INSTALL.equals(flow)) return STATES_A;
        if (FLOW_KEY_UPDATE.equals(flow)) return STATES_B;
        if (FLOW_MIGRATE.equals(flow)) return STATES_C1;
        return null;
    }
    public static boolean validRunId(String v) { return v != null && v.matches("[0-9]{8}-[0-9]{6}-[0-9a-f]{8}"); }

    private void check() throws IOException {
        if (num(data, "formatVersion") != 1 || states(flow()) == null || !validRunId(runId()) || !dir.getName().equals(runId()))
            throw new IOException("not a journal of this run");
        if (!states().contains(state()) && !isTerminal(state())) throw new IOException("unknown state");
        if (!WAITING.contains(waiting())) throw new IOException("unknown waiting");
    }
    /** Missing optional objects (a seeded CREATED journal may carry empty objects) become empty values. */
    private static Map<String, Object> normalize(Map<String, Object> d) {
        Map<String, Object> m = copy(d);
        for (String k : new String[]{"payload", "op", "error", "set", "saves"}) if (!(m.get(k) instanceof Map)) m.put(k, new TreeMap<String, Object>());
        Map<String, Object> set = obj(m, "set"); if (!(set.get("apks") instanceof List)) set.put("apks", new ArrayList<Object>());
        Map<String, Object> saves = obj(m, "saves");
        if (!(saves.get("files") instanceof List)) saves.put("files", new ArrayList<Object>());
        if (!(saves.get("waived") instanceof Boolean)) saves.put("waived", false);
        if (!(saves.get("waiverTyped") instanceof String)) saves.put("waiverTyped", "");
        if (!(saves.get("exportAfter") instanceof Long)) saves.put("exportAfter", 0L);
        if (!(m.get("history") instanceof List)) m.put("history", new ArrayList<Object>());
        for (String k : new String[]{"installedClass", "installedSignerSha256", "keySha256", "waiting"}) if (!(m.get(k) instanceof String)) m.put(k, "");
        for (String k : new String[]{"attempt", "createdAt", "updatedAt"}) if (!(m.get(k) instanceof Long)) m.put(k, 0L);
        return m;
    }
    private static Map<String, Object> historyItem(String state, long ts) { Map<String, Object> h = new TreeMap<>(); h.put("state", state); h.put("ts", ts); return h; }
    static String ascii(String s, int max) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length() && b.length() < max; i++) { char c = s.charAt(i); b.append(c >= 0x20 && c <= 0x7e ? c : '?'); }
        return b.toString();
    }
    static Map<String, Object> copy(Map<String, Object> m) {
        Map<String, Object> out = new TreeMap<>();
        for (Map.Entry<String, Object> e : m.entrySet()) out.put(e.getKey(), copyValue(e.getValue()));
        return out;
    }
    @SuppressWarnings("unchecked")
    private static Object copyValue(Object v) {
        if (v instanceof Map) return copy((Map<String, Object>) v);
        if (v instanceof List) { List<Object> l = new ArrayList<>(); for (Object o : (List<Object>) v) l.add(copyValue(o)); return l; }
        if (v instanceof Integer) return ((Integer) v).longValue();
        return v;
    }
    public static String str(Map<String, Object> m, String k) { Object v = m == null ? null : m.get(k); return v instanceof String ? (String) v : ""; }
    public static long num(Map<String, Object> m, String k) { Object v = m == null ? null : m.get(k); return v instanceof Number ? ((Number) v).longValue() : 0; }
    @SuppressWarnings("unchecked")
    public static Map<String, Object> obj(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (!(v instanceof Map)) { v = new TreeMap<String, Object>(); m.put(k, v); }
        return (Map<String, Object>) v;
    }
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> list(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (!(v instanceof List)) { v = new ArrayList<Object>(); m.put(k, v); }
        return (List<Map<String, Object>>) v;
    }
    /** Canonical text (the journal holds no secrets) for the UI bridge. */
    public String text() { return Json.canonicalString(data); }
}
