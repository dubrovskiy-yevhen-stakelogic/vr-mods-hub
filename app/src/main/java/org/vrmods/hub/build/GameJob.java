package org.vrmods.hub.build;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/**
 * The journaled RDR1 job (docs/GAME-BUILD-PACK.md section 9): flows (a) first install from stock, (b) Hub-key update and
 * (c1) reinstall with save transfer. Pure Java; Android glue implements {@link Env} ({@code game/GameEnv}).
 *
 * <p>Every step is idempotent: the journal records the state after a step finished, and a resumed job repeats only the
 * step after it. Failure-safety invariants (guards 1-5 in 9.3) are enforced here, each by one method that the unit tests
 * drive with a fake {@link PackagePort} and {@link ShellBackend}:</p>
 * <ol>
 *   <li>{@link #guardUninstall}: uninstall only from SET_BUILT (a) or SAVES_PACKED (c1), with every set APK re-verified
 *       against its {@code .sha256} and {@code setBytes + 1.5 GiB} allocatable after the uninstall frees the old APKs, both save copies proved and (when the
 *       payload imports packed saves) the base carrying the recorded {@code import.txt};</li>
 *   <li>{@link #guardSavesUnchanged} / {@link #guardFolderUnchanged}: (c1) the saves source re-read right before the
 *       uninstall; a change returns to SAVES_EXPORTED;</li>
 *   <li>the set and the {@code <ext>} save backup are deleted only by {@link #finish} at DONE (the set also at FAILED or
 *       CANCELLED, which exist only before UNINSTALLED); the Documents copy is never deleted;</li>
 *   <li>no job starts while a self-update commit is younger than 1 h ({@link Env#selfUpdatePending});</li>
 *   <li>cancel only before UNINSTALLED ({@link #cancelIdle}, {@link Env#cancelRequested}); once a set exists, also only
 *       while the probed game is still the one preflight saw ({@link #endAllowed}).</li>
 * </ol>
 *
 * <p>One run of a job executes at a time per process ({@link #RUNNING}); cancel and stop take the same slot, so they never
 * race a running step. A job that cannot finish (any state, also after UNINSTALLED or with an unreadable journal) can be
 * ended with the typed "Stop setup, keep files" ({@link #stopKeepFiles}), which keeps the set and every save copy.</p>
 *
 * <p>Flow c1 takes the saves from one of two sources (section 14), recorded as {@code saves.source}: the local ADB shell
 * ({@link SaveBridge}), or the folder {@code Documents/RDR1VR/saves} that the VR mod writes and the player chose in the
 * system picker ({@link Env#copyPickedSaves}). When the payload's mod imports saves from its own APK
 * ({@code payload.saveImport}), SAVES_BACKED_UP → SAVES_PACKED rebuilds the base with the saves in
 * {@code assets/rdrvr/save-import/}, so no shell is needed after the reinstall.</p>
 */
public final class GameJob {
    public static final long GIB = 1L << 30, MIB = 1L << 20;
    /** Journal key: the free bytes the last game.storage check asked for (the card shows it with the free space). */
    public static final String STORAGE_NEED = "storageNeed";
    /**
     * Free space a job needs at its start. Flow b replaces only the base. Flows a and c1 build the new set (setBytes)
     * while the old game is installed; its uninstall frees about as much before the install, so one set plus 3 GiB
     * (1.5 GiB for the uninstall guard, the rest for the pack, save copies and temporary files) is enough.
     */
    public static long needBytes(boolean keyUpdate, long setBytes, long baseBytes) { return keyUpdate ? 3 * baseBytes + GIB : setBytes + 3 * GIB; }
    /** The typed confirmation for a reinstall (first install, migrate). ASCII so every headset keyboard can type it. */
    public static final String CONFIRM_REINSTALL = "REINSTALL";
    /** The typed waiver for "continue without saves". */
    public static final String WAIVER_NO_SAVES = "NO SAVES";
    /** The typed phrase for "Stop setup, keep files". */
    public static final String CONFIRM_STOP = "STOP";
    public static final String PAYLOAD_FILE = "payload.vrmod", LOG_FILE = "log.txt", OP_FILE = "package-op.json", ACTIVE_FILE = "active";
    private static final long LOG_MAX = 1 << 20;
    /** Runs (and cancel/stop calls) executing in this process; one per runId. */
    private static final Set<String> RUNNING = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final Set<String> RETRYABLE = new HashSet<>(Arrays.asList("game.installFailed", "game.uninstallFailed", "game.shellUnavailable",
            "game.storage", "game.savesChanged", "game.savesNotExported", "game.importNotConfirmed", "game.signingFailed",
            "game.dataFolderNotGame", "game.savesSourceMissing", "game.savesNeedShell", "game.savesFolderInvalid"));

    public enum Outcome { DONE, FAILED, CANCELLED, WAITING }

    /** A signing key held by the Hub (Hub key or an imported kit key). */
    public static final class Key {
        public final PrivateKey key; public final List<X509Certificate> chain; public final String sha256;
        public Key(PrivateKey key, List<X509Certificate> chain) throws IOException {
            this.key = key; this.chain = Collections.unmodifiableList(new ArrayList<>(chain)); this.sha256 = ApkSigning.certSha256(chain.get(0));
        }
    }

    /** The installed package as the probe saw it: classification input plus its APK files by split ("base", "data0", …). */
    public static final class Installed {
        public final InstalledSet.Input input = new InstalledSet.Input();
        public final Map<String, File> apks = new LinkedHashMap<>();
        public String installer = "";
        public long setBytes() { long n = 0; for (File f : apks.values()) n += f.length(); return n; }
    }

    /** The release asset selected for (package, engine variant) by the feed (section 6). */
    public static final class Release {
        public final String assetName, url, sha256, version; public final long size;
        public Release(String assetName, String url, long size, String sha256, String version) {
            this.assetName = assetName; this.url = url; this.size = size; this.sha256 = sha256; this.version = version;
        }
    }

    /** Everything platform-specific. Android: {@code game/GameEnv}. Tests: a fake. */
    public interface Env {
        long now();
        /** {@code <files>/rdr-jobs/<runId>}. Its parent holds the {@code active} lock. */
        File runDir(String runId);
        /** {@code <ext>/rdr-set/<runId>}. */
        File setDir(String runId);
        /** {@code <ext>/rdr-saves/<runId>} (the same folder the shell sees under {@link ShellQuote#HUB_SAVES}). */
        File savesDir(String runId);
        /** {@code <files>/rdr-stock/<package>-<versionCode>/AndroidManifest.xml}. */
        File stockManifestFile(String packageName, long versionCode);
        /** Allocatable bytes on the volume of {@link #setDir}. */
        long allocatableBytes() throws IOException;
        boolean selfUpdatePending();
        long hubVersionCode();
        String hubPackageName();
        /** Catalog {@code rdr1.gameBuild.targets} as parsed JSON objects. */
        List<Map<String, Object>> catalogTargets();
        /** Catalog {@code rdr1.gameBuild.refused[].packageName}. */
        List<String> refusedPackages();
        /** The installed package; {@code input.installed == false} when absent. Sets {@code input.signerHeld} from the vault. */
        Installed probe(String packageName) throws IOException;
        /** The Hub key (generated once per headset), stored in the vault and exported to Documents. */
        Key ensureHubKey() throws Exception;
        /** A key held in the vault by its certificate SHA-256. */
        Key loadKey(String sha256) throws Exception;
        Release findRelease(String packageName, String engineVariant) throws Exception;
        RecipePack.Trust trust();
        PackagePort port();
        /** The shell for flow (c1), or null when none is configured. */
        ShellBackend shell();
        /** {@code getPackageArchiveInfo}: package name and versionCode of a built base APK. */
        void checkArchive(File base, String packageName, long versionCode) throws IOException;
        boolean cancelRequested(String runId);
        void progress(Journal journal, String phase, long done, long total);
        void sleep(long ms) throws InterruptedException;
        /** A localizable key for a platform exception (e.g. HubException), or null. */
        default String errorKey(Throwable error) { return null; }
        /** How long one install/uninstall result is awaited before the job pauses (waiting USER_CONFIRM). */
        default long opTimeoutMs() { return 20 * 60_000L; }
        /**
         * True while the system confirmation (PENDING_USER_ACTION) of this run's op is still held in memory. The intent
         * lives only in the Hub process: after a restart it is gone and the op must be requested again.
         */
        default boolean confirmationPending(String runId) { return true; }
        /**
         * The installed package's app uid (PackageManager), or -1 when it is not installed. Read again at every check: a
         * reinstall may give the package a new uid.
         */
        int gameUid(String packageName) throws IOException;

        // ---- flow c1 folder source (section 14); the defaults keep older fakes compiling ----

        /** {@code <ext>/rdr-saves/<runId>/picked}: the copy of the chosen Documents set. */
        default File pickedSavesDir(String runId) { return new File(savesDir(runId), "picked"); }
        /** Folder source: true when the player has chosen a saves folder (a persisted SAF tree). */
        default boolean savesFolderChosen() { return false; }
        /** Copies the newest valid set (save-list.txt + listed files) from the chosen tree into dest; null when no tree or no read permission. */
        default PickedSaves.Copy copyPickedSaves(String runId, File dest) throws IOException { return null; }
        /** Text of the newest usable save-list.txt in the chosen tree; "" when the tree has none; null when no tree or no read permission. */
        default String readPickedSaveList(String runId) throws IOException { return null; }
        /** Hub-owned Documents copy: {@code Documents/VRModsHub/rdr1-saves/<docsDir>/<rel>} through MediaStore. */
        default void writeDocsCopy(String docsDir, Map<String, File> relToFile) throws IOException { throw new IOException("game.storage"); }
        /** SHA-256 of the Hub's own Documents copy files by rel; a missing file is absent from the map. */
        default Map<String, String> docsCopyHashes(String docsDir, List<String> rels) throws IOException { return Collections.emptyMap(); }
        /** Releases the persisted tree permission (the job is DONE). */
        default void releaseSavesFolder() { }
    }

    private final Env env;
    private final String runId;
    /** Continue / Retry pressed on a job that already stood after the reinstall (VERIFIED): the first game start is due. */
    private boolean continuedAfterInstall;

    public GameJob(Env env, String runId) {
        if (!Journal.validRunId(runId)) throw new IllegalArgumentException("runId");
        this.env = env; this.runId = runId;
    }

    // =====================================================================================================
    // creation, cancel, resume

    /** A new runId {@code yyyyMMdd-HHmmss-<8 hex>} (UTC). */
    public static String newRunId(long now, Random random) {
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date(now)) + "-" + String.format(Locale.ROOT, "%08x", random.nextInt());
    }

    /**
     * Writes a CREATED journal, then the {@code active} lock (9.1). Refuses while another job is active (game.busyJob) or a
     * self-update is pending (guard 4, game.busySelfUpdate). The typed phrases are checked again at PREFLIGHT_OK.
     */
    public static Journal create(Env env, String runId, String flow, String packageName, String confirmTyped,
                                 boolean waiveSaves, String waiverTyped, long exportAfter) throws IOException {
        File active = activeFile(env, runId);
        if (activeRunId(active) != null) throw new IOException("game.busyJob");
        if (env.selfUpdatePending()) throw new IOException("game.busySelfUpdate");
        Journal j = Journal.create(env.runDir(runId), runId, flow, packageName, env.now());
        j.put("confirmTyped", confirmTyped == null ? "" : Journal.ascii(confirmTyped, 32));
        j.setSaves("waived", waiveSaves);
        j.setSaves("waiverTyped", waiverTyped == null ? "" : Journal.ascii(waiverTyped, 32));
        j.setSaves("exportAfter", Math.max(0, exportAfter));
        j.save(env.now());
        writeAtomic(active, (runId + "\n").getBytes(StandardCharsets.US_ASCII));
        return j;
    }

    /** The runId in {@code <files>/rdr-jobs/active}, or null. */
    public static String activeRunId(File activeFile) {
        try {
            if (!activeFile.isFile() || activeFile.length() > 128) return null;
            String id = new String(Files.readAllBytes(activeFile.toPath()), StandardCharsets.US_ASCII).trim();
            return Journal.validRunId(id) ? id : null;
        } catch (IOException e) { return null; }
    }
    static File activeFile(Env env, String runId) { return new File(env.runDir(runId).getParentFile(), ACTIVE_FILE); }

    /**
     * Cancels a job that is not running (guard 5: only before UNINSTALLED, and with a set only while the game is untouched).
     * Returns false when cancel is not allowed; throws {@code game.busyJob} while the run executes (the caller then sets a
     * cancel request that the running job sees at its next step). The journal is read under the run slot.
     */
    public static boolean cancelIdle(Env env, String runId) throws IOException {
        if (!RUNNING.add(runId)) throw new IOException("game.busyJob");
        try {
            Journal j = Journal.load(env.runDir(runId));
            if (j.terminal()) return true;
            GameJob job = new GameJob(env, runId);
            if (!job.endAllowed(j)) return false;
            job.terminate(j, Journal.CANCELLED, "game.cancelled", null);
            return true;
        } finally { RUNNING.remove(runId); }
    }

    /**
     * "Stop setup, keep files" (typed {@link #CONFIRM_STOP}): the way out of a job that cannot finish, in any state. The job
     * becomes FAILED with {@code game.stopped}; the set, the payload, the Hub save backup and the Documents copy all stay
     * (the UI shows the set path and the {@code adb install-multiple} fallback), uncommitted sessions are abandoned and the
     * lock is released. An unreadable journal only loses its lock. Throws {@code game.busyJob} while the run executes.
     */
    public static void stopKeepFiles(Env env, String runId) throws IOException {
        if (!RUNNING.add(runId)) throw new IOException("game.busyJob");
        try {
            GameJob job = new GameJob(env, runId);
            Journal j;
            try { j = Journal.load(env.runDir(runId)); }
            catch (IOException unreadable) { job.releaseLock(); return; }
            if (!j.terminal()) {
                String state = j.state();
                try { env.port().abandon(runId); } catch (RuntimeException ignored) { }
                j.setError("game.stopped", state);
                j.setState(Journal.FAILED, env.now());
                j.setWaiting(Journal.W_NONE);
                j.save(env.now());
                job.log(j, "stopped by the user in " + state + "; set and save copies kept");
            }
            job.releaseLock();
        } finally { RUNNING.remove(runId); }
    }

    /** True while a run, cancel or stop of this runId executes in this process. */
    public static boolean isRunning(String runId) { return RUNNING.contains(runId); }

    /**
     * True when a Hub self-update may replace the Hub now: the job idles in a wait that a restart resumes from the journal
     * (no package op out). The caller also checks {@link #isRunning}.
     */
    public static boolean idleForSelfUpdate(Journal j) {
        if (j.terminal()) return true;
        if (opPending(j)) return false;
        String w = j.waiting();
        return Journal.W_GAME_START_EXPORT.equals(w) || Journal.W_GAME_START_IMPORT.equals(w) || Journal.W_GAME_FIRST_START.equals(w)
                || Journal.W_RETRY.equals(w) || Journal.W_SPACE.equals(w) || Journal.W_SHELL.equals(w) || Journal.W_SAVES_FOLDER.equals(w);
    }

    /**
     * Guard 5: a job may end (CANCELLED or FAILED) only before UNINSTALLED and while no uninstall request is out. A
     * pending system uninstall dialog could still remove the game after the set was deleted.
     */
    public static boolean cancellable(Journal j) { return !j.terminal() && !j.pastUninstall() && !opPending(j, "uninstall"); }

    /**
     * {@link #cancellable} plus, for flows (a) and (c1) once a set exists, proof that the game is untouched: installed,
     * signed by the signer preflight recorded, with the expected versionCode. A journal restored from {@code .bak} or an
     * uninstall that "failed" after removing the game would otherwise let CANCELLED/FAILED delete the only set.
     */
    boolean endAllowed(Journal j) {
        if (!cancellable(j)) return false;
        if (Journal.FLOW_KEY_UPDATE.equals(j.flow()) || j.index(j.state()) < j.index("SET_BUILT")) return true;
        try {
            Installed in = env.probe(j.packageName());
            String signer = j.installedSigner();
            return in.input.installed && !signer.isEmpty() && in.input.signerSha256.equals(Collections.singletonList(signer))
                    && in.input.versionCode == Journal.num(target(j.packageName()), "baseVersionCode");
        } catch (IOException | RuntimeException e) { return false; }
    }

    /**
     * Runs the job until DONE, FAILED, CANCELLED or a wait. {@code userAction}: the user pressed Retry / Continue, which
     * clears a recorded error or wait first. Without it, a job waiting for RETRY or SPACE stays paused; other waits
     * (a package-op result, a game start, the shell) are re-checked.
     */
    public Outcome run(boolean userAction) throws IOException {
        if (!RUNNING.add(runId)) return Outcome.WAITING; // already executing (or being cancelled/stopped) in this process
        try { return runLocked(userAction); }
        finally { RUNNING.remove(runId); }
    }

    private Outcome runLocked(boolean userAction) throws IOException {
        Journal j = Journal.load(env.runDir(runId));
        if (j.terminal()) return outcome(j);
        if (env.selfUpdatePending()) { log(j, "a Hub self-update is pending; the job waits"); return Outcome.WAITING; }
        continuedAfterInstall = userAction && "VERIFIED".equals(j.state());
        if (userAction) {
            j.clearError(); j.setWaiting(Journal.W_NONE); j.bumpAttempt();
            if (opPending(j)) {
                long[] r = readOp(j);
                if (r == null) j.clearOp(); // no result: ask the system again
                else if (r[0] == -1 && !env.confirmationPending(runId)) dropLostConfirmation(j);
            }
            j.save(env.now());
        } else if ((Journal.W_RETRY.equals(j.waiting()) || Journal.W_SPACE.equals(j.waiting())) && !j.errorCode().isEmpty()) {
            return Outcome.WAITING;
        }
        while (true) {
            if (j.terminal()) return outcome(j);
            if (env.cancelRequested(runId) && endAllowed(j)) { terminate(j, Journal.CANCELLED, "game.cancelled", null); return Outcome.CANCELLED; }
            try {
                if (!step(j)) return Outcome.WAITING;
                if (!j.errorCode().isEmpty() || !j.waiting().isEmpty()) { j.clearError(); j.setWaiting(Journal.W_NONE); }
                j.save(env.now());
            } catch (Exception error) {
                Outcome o = handle(j, error);
                if (o != null) return o;
            }
        }
    }

    private static Outcome outcome(Journal j) {
        switch (j.state()) {
            case Journal.DONE: return Outcome.DONE;
            case Journal.CANCELLED: return Outcome.CANCELLED;
            case Journal.FAILED: return Outcome.FAILED;
            default: return Outcome.WAITING;
        }
    }

    /** Records an error. Before UNINSTALLED a permanent error ends the job (FAILED); otherwise the job waits for Retry. */
    private Outcome handle(Journal j, Exception error) throws IOException {
        String code = errorKey(error);
        log(j, "error in " + j.state() + ": " + code + " " + GameContent.describe(error));
        if (endAllowed(j)) {
            if ("game.cancelled".equals(code) || env.cancelRequested(runId)) { terminate(j, Journal.CANCELLED, "game.cancelled", null); return Outcome.CANCELLED; }
            boolean retry = RETRYABLE.contains(code) || code.startsWith("core.error.") && !"core.error.unexpected".equals(code)
                    && !"core.error.releaseMissing".equals(code) && !"core.error.noCompatibleAsset".equals(code);
            if ("CREATED".equals(j.state()) || !retry) { terminate(j, Journal.FAILED, code, detail(error)); return Outcome.FAILED; }
        }
        j.setError(code, detail(error));
        boolean shell = "game.shellUnavailable".equals(code) || "game.savesSourceMissing".equals(code) || "game.savesNeedShell".equals(code);
        j.setWaiting(shell ? Journal.W_SHELL : "game.storage".equals(code) ? Journal.W_SPACE : Journal.W_RETRY);
        j.save(env.now());
        return Outcome.WAITING;
    }

    String errorKey(Throwable error) {
        String platform = env.errorKey(error);
        if (platform != null) return platform;
        if (error instanceof RecipePack.Failure) return ((RecipePack.Failure) error).key;
        if (error instanceof InterruptedException) return "game.cancelled";
        for (Throwable t = error; t != null; t = t.getCause()) {
            String m = t.getMessage();
            if (m != null && m.matches("(game|core\\.error|personal)\\.[A-Za-z]+")) return m;
            String nested = t == error ? null : env.errorKey(t);
            if (nested != null) return nested;
        }
        return "core.error.unexpected";
    }
    private static String detail(Throwable error) { return error.getClass().getSimpleName(); }

    // =====================================================================================================
    // the state machine

    /** Performs the step after the current state. Returns false when the job now waits (journal saved). */
    boolean step(Journal j) throws Exception {
        String flow = j.flow(), state = j.state();
        boolean a = Journal.FLOW_FIRST_INSTALL.equals(flow), b = Journal.FLOW_KEY_UPDATE.equals(flow), c1 = Journal.FLOW_MIGRATE.equals(flow);
        switch (state) {
            case "CREATED": preflight(j); advance(j, "PREFLIGHT_OK"); return true;
            case "PREFLIGHT_OK": keyReady(j); advance(j, "KEY_READY"); return true;
            case "KEY_READY": payload(j); advance(j, "PAYLOAD_OK"); return true;
            case "PAYLOAD_OK": buildSet(j); advance(j, "SET_BUILT"); return true;
            case "SET_BUILT":
                if (a) { if (!uninstall(j)) return false; advance(j, "UNINSTALLED"); return true; }
                if (b) { if (!install(j, true)) return false; advance(j, "INSTALLED"); return true; }
                if (!exportSaves(j)) return false;
                advance(j, "SAVES_EXPORTED"); return true;
            case "SAVES_EXPORTED": backupSaves(j); advance(j, "SAVES_BACKED_UP"); return true;
            case "SAVES_BACKED_UP":
                if (!packSaves(j)) return true; // moved back to SAVES_EXPORTED
                advance(j, "SAVES_PACKED"); return true;
            case "SAVES_PACKED":
                // guard 2 only while the game is still installed (an uninstall whose result was lost may have removed it)
                if (!j.savesWaived() && env.probe(j.packageName()).input.installed) {
                    int g = j.folderSource() ? guardFolderUnchanged(j) : guardSavesUnchanged(j) ? GUARD_OK : GUARD_MOVED;
                    if (g == GUARD_MOVED) return true;
                    if (g == GUARD_WAIT) return false;
                }
                if (!uninstall(j)) return false;
                advance(j, "UNINSTALLED"); return true;
            case "UNINSTALLED":
                if (!install(j, false)) return false;
                if (c1) { long ts = Journal.num(j.op(), "ts"); j.setSaves("installedAt", ts > 0 ? ts : env.now()); } // the install result's time
                advance(j, "INSTALLED"); return true;
            case "INSTALLED": verifyInstalled(j); advance(j, "VERIFIED"); return true;
            case "VERIFIED":
                if (!c1 || j.savesWaived()) { finish(j); return true; }
                if (j.folderSource()) {
                    // the base carries the saves: the mod imports them at its first start and reports it in its Documents list
                    advance(j, "SAVES_RESTORED");
                    j.setWaiting(Journal.W_GAME_START_IMPORT); j.save(env.now());
                    return false;
                }
                if (!restoreSaves(j)) return false; // waits GAME_FIRST_START: the game must create files/rdrvr itself
                advance(j, "SAVES_RESTORED");
                // packed saves were imported at that first start already: check now instead of asking for another start
                // the import runs at once (packed saves at that first start, staged ones by a window-less start): one
                // Continue after the first start is enough; checkImport waits GAME_START_IMPORT only when that did not work
                return checkImport(j);
            case "SAVES_RESTORED": return checkImport(j);
            default: throw new IllegalStateException("state " + state);
        }
    }

    private void advance(Journal j, String state) throws IOException {
        j.setState(state, env.now());
        j.clearError(); j.setWaiting(Journal.W_NONE);
        j.save(env.now());
        log(j, "state " + state);
    }

    // ---- CREATED → PREFLIGHT_OK ------------------------------------------------------------------------------

    void preflight(Journal j) throws Exception {
        if (env.selfUpdatePending()) throw new IOException("game.busySelfUpdate");
        String flow = j.flow();
        boolean b = Journal.FLOW_KEY_UPDATE.equals(flow), c1 = Journal.FLOW_MIGRATE.equals(flow);
        Installed installed = env.probe(j.packageName());
        InstalledSet.Result cls = classify(installed);
        InstalledSet.Kind want = b ? InstalledSet.Kind.HUB_KEY : c1 ? InstalledSet.Kind.FOREIGN_MOD : InstalledSet.Kind.STOCK;
        if (cls.kind == InstalledSet.Kind.NETFLIX) throw new IOException("game.netflix");
        if (cls.kind != want) throw GameContent.fail("game.unsupportedInstall", "installed class " + cls);
        j.put("installedClass", cls.kind.name());
        j.put("installedSignerSha256", installed.input.signerSha256.size() == 1 ? installed.input.signerSha256.get(0) : "");
        if (!b && !CONFIRM_REINSTALL.equals(j.confirmTyped())) throw GameContent.fail("game.cancelled", "typed confirmation missing");
        if (c1) {
            if (j.savesWaived()) { if (!WAIVER_NO_SAVES.equals(Journal.str(j.saves(), "waiverTyped"))) throw GameContent.fail("game.cancelled", "typed waiver missing"); }
            else {
                ShellBackend shell = env.shell();
                if (shell != null && shell.available()) {
                    // The shell's /sdcard is Android user 0's storage: on another user the save transfer and the owner check
                    // would act on someone else's game folder. Refused before anything changes.
                    int uid = env.gameUid(j.packageName());
                    if (uid >= SaveBridge.PER_USER_RANGE) throw GameContent.fail("game.unsupportedInstall", "Android user " + uid / SaveBridge.PER_USER_RANGE + ": the shell sees user 0's storage");
                    j.setSaves("source", Journal.SOURCE_SHELL);
                } else if (env.savesFolderChosen()) {
                    j.setSaves("source", Journal.SOURCE_FOLDER); // SAF works per Android user: no uid check
                } else throw new IOException("game.savesSourceMissing");
            }
        }
        long setBytes = installed.setBytes(), base = installed.apks.containsKey("base") ? installed.apks.get("base").length() : 0;
        long need = needBytes(b, setBytes, base);
        if (env.allocatableBytes() < need) { j.put(STORAGE_NEED, need); throw GameContent.fail("game.storage", "need " + need / MIB + " MiB"); }
    }

    InstalledSet.Result classify(Installed installed) throws IOException {
        List<InstalledSet.Target> targets = new ArrayList<>();
        for (Map<String, Object> t : env.catalogTargets()) targets.add(InstalledSet.Target.fromCatalog(t));
        return InstalledSet.classify(installed.input, targets, env.refusedPackages());
    }

    // ---- PREFLIGHT_OK → KEY_READY ----------------------------------------------------------------------------

    void keyReady(Journal j) throws Exception {
        Key key;
        if (Journal.FLOW_KEY_UPDATE.equals(j.flow())) {
            if (j.installedSigner().isEmpty()) throw new IOException("game.unsupportedInstall");
            key = env.loadKey(j.installedSigner());
        } else key = env.ensureHubKey();
        if (key == null) throw new IOException("game.signingFailed");
        j.put("keySha256", key.sha256);
    }

    // ---- KEY_READY → PAYLOAD_OK ------------------------------------------------------------------------------

    void payload(Journal j) throws Exception {
        Map<String, Object> target = target(j.packageName());
        Map<String, Object> p = j.payload();
        if (Journal.str(p, "url").isEmpty()) {
            Release r = env.findRelease(j.packageName(), Journal.str(target, "engineVariant"));
            if (r == null) throw new IOException("core.error.releaseMissing");
            Map<String, Object> m = new TreeMap<>();
            m.put("assetName", r.assetName); m.put("url", r.url); m.put("size", r.size); m.put("sha256", r.sha256); m.put("version", r.version);
            j.setPayload(m); j.save(env.now());
            p = j.payload();
        }
        File file = new File(env.runDir(runId), PAYLOAD_FILE);
        env.progress(j, "download", 0, Journal.num(p, "size"));
        env.port().download(Journal.str(p, "url"), Journal.num(p, "size"), Journal.str(p, "sha256"), file,
                done -> env.progress(j, "download", done, Journal.num(j.payload(), "size")));
        try (RecipePack pack = openPack(j, file)) {
            RecipePack.Manifest m = pack.manifest();
            p.put("buildId", m.buildId); p.put("sequence", m.sequence); p.put("version", m.version); p.put("saveImport", m.saveImport);
        }
    }

    RecipePack openPack(Journal j, File file) throws IOException {
        Map<String, Object> target = target(j.packageName());
        RecipePack.Expect expect = RecipePack.Expect.fromTarget(target, env.hubVersionCode());
        expect.assetVersion = Journal.str(j.payload(), "version");
        if (Journal.FLOW_KEY_UPDATE.equals(j.flow())) {
            Installed installed = env.probe(j.packageName());
            Map<String, Object> revision = parseOrNull(installed.input.revisionJson);
            if (revision != null && "rdr1".equals(Journal.str(revision, "modId"))) {
                expect.installedSequence = Journal.num(revision, "sequence");
                expect.installedBuildId = Journal.str(revision, "buildId");
            }
        }
        return RecipePack.open(file, env.trust(), expect);
    }

    // ---- PAYLOAD_OK → SET_BUILT ------------------------------------------------------------------------------

    void buildSet(Journal j) throws Exception {
        Installed installed = env.probe(j.packageName());
        if (!installed.input.installed || !installed.apks.containsKey("base")) throw new IOException("game.unsupportedInstall");
        if (Journal.FLOW_FIRST_INSTALL.equals(j.flow())) saveStockManifest(j, installed.apks.get("base"));
        boolean baseOnly = Journal.FLOW_KEY_UPDATE.equals(j.flow());
        List<Map<String, Object>> apks = new ArrayList<>();
        for (SetBuilder.ApkResult r : build(j, installed, Collections.emptyList(), baseOnly, "build:")) apks.add(apkJson(r));
        j.setSet(apks);
    }

    private static Map<String, Object> apkJson(SetBuilder.ApkResult r) {
        Map<String, Object> m = new TreeMap<>(); m.put("split", r.split); m.put("size", r.size); m.put("sha256", r.sha256); return m;
    }

    /**
     * Builds the base (and without {@code baseOnly} every split) from the installed set with the job key and the
     * downloaded payload, with {@code saveImports} in the base (section 14), then {@link Env#checkArchive}s the base.
     * {@code phase} prefixes the progress phase ("build:" or "pack:").
     */
    private List<SetBuilder.ApkResult> build(Journal j, Installed installed, List<ApkRewriter.Added> saveImports, boolean baseOnly, String phase) throws Exception {
        Key key = env.loadKey(j.keySha256());
        if (key == null || !key.sha256.equals(j.keySha256())) throw new IOException("game.signingFailed");
        File payload = new File(env.runDir(runId), PAYLOAD_FILE);
        File out = env.setDir(runId);
        List<SetBuilder.ApkResult> results = new ArrayList<>();
        try (RecipePack pack = openPack(j, payload); ZipFile zip = new ZipFile(payload)) {
            SetBuilder.Options options = new SetBuilder.Options();
            options.tmpDir = new File(out, "tmp");
            options.saveImports = saveImports;
            final long[] progress = {0, 0};
            options.listener = new SetBuilder.Listener() {
                String split = "";
                public void phase(String s, String p) { split = s; log(j, "set " + s + ": " + p); env.progress(j, phase + s, progress[0], progress[1]); }
                public void bytes(long delta) { progress[0] += delta; env.progress(j, phase + split, progress[0], progress[1]); }
                public boolean canceled() { return env.cancelRequested(runId); }
            };
            SetBuilder builder = new SetBuilder(pack.manifest().json, SetBuilder.PackFiles.zip(zip), installed.apks, out, key.key, key.chain, options);
            progress[1] = builder.streamBytes("base");
            if (!baseOnly) for (String s : builder.content().splits()) progress[1] += builder.streamBytes(s);
            if (baseOnly) results.add(builder.buildBase()); else results.addAll(builder.buildAll());
        }
        env.checkArchive(new File(out, "base.apk"), j.packageName(), Journal.num(target(j.packageName()), "baseVersionCode"));
        return results;
    }

    private void saveStockManifest(Journal j, File base) throws IOException {
        File target = env.stockManifestFile(j.packageName(), Journal.num(target(j.packageName()), "baseVersionCode"));
        if (target.isFile()) return; // never replaced or deleted automatically
        byte[] manifest;
        try (ApkRewriter.Zip zip = ApkRewriter.Zip.open(base)) {
            ApkRewriter.Zip.Entry e = zip.entry(GameContent.MANIFEST_PATH);
            if (e == null) throw new IOException("game.unsupportedInstall");
            manifest = zip.readSmall(e, 4 << 20);
        }
        writeAtomic(target, manifest);
    }

    // ---- guard 1 + uninstall ---------------------------------------------------------------------------------

    /**
     * Guard 1: called right before {@link PackagePort#uninstall}. The journal must be in SET_BUILT (flow a) or
     * SAVES_PACKED (flow c1), every set APK must re-verify against its {@code .sha256} (and the journal), and
     * {@code setBytes + 1.5 GiB} must be allocatable once the installed game's APKs are freed. (c1, saves not waived) both save copies must still hold the recorded
     * hashes, and when the payload imports packed saves the base must carry the {@code import.txt} recorded at the pack.
     */
    void guardUninstall(Journal j) throws IOException {
        String required = Journal.FLOW_FIRST_INSTALL.equals(j.flow()) ? "SET_BUILT" : Journal.FLOW_MIGRATE.equals(j.flow()) ? "SAVES_PACKED" : null;
        if (required == null || !required.equals(j.state())) throw new IllegalStateException("uninstall is not allowed in " + j.flow() + "/" + j.state());
        long bytes = verifySet(j, false);
        // the uninstall frees the installed game's APKs before the new set is installed: they count as free space here
        long freed = env.probe(j.packageName()).setBytes(), need = bytes + 3 * GIB / 2;
        if (env.allocatableBytes() + freed < need) { j.put(STORAGE_NEED, Math.max(GIB, need - freed)); throw GameContent.fail("game.storage", "uninstall space"); }
        if (!Journal.FLOW_MIGRATE.equals(j.flow()) || j.savesWaived()) return;
        // (c1) both save copies must still exist with the recorded hashes (hours may pass in a wait before this)
        if (j.folderSource()) verifyFolderCopies(j);
        else bridge().verifyBackup(runId, Journal.str(j.saves(), "docsDir"), files(j));
        if (j.payloadSaveImport()) {
            String packed = Journal.str(j.saves(), "packed");
            if (packed.isEmpty() || !packed.equals(baseImportSha())) throw GameContent.fail("game.contentMismatch", "the base does not carry the packed saves");
        }
    }

    /** sha256 of {@code import.txt} in the set's base, or "" when it has none. */
    String baseImportSha() throws IOException {
        try (ApkRewriter.Zip zip = ApkRewriter.Zip.open(new File(env.setDir(runId), "base.apk"), GameContent.MAX_ENTRIES_PER_APK + 128)) {
            ApkRewriter.Zip.Entry e = zip.entry(PickedSaves.IMPORT_TXT);
            return e == null || e.method != 8 ? "" : GameContent.sha256(zip.readSmall(e, PickedSaves.MAX_LIST));
        }
    }

    /** Re-hashes every set APK against its .sha256 file and the journal. Returns the set size. */
    long verifySet(Journal j, boolean baseOnly) throws IOException {
        List<Map<String, Object>> apks = j.setApks();
        if (apks.isEmpty()) throw GameContent.fail("game.contentMismatch", "empty set");
        File dir = env.setDir(runId);
        long bytes = 0;
        boolean base = false;
        for (Map<String, Object> apk : apks) {
            String split = Journal.str(apk, "split");
            File f = new File(dir, SetBuilder.fileName(split));
            if (!SetBuilder.isValid(f) || f.length() != Journal.num(apk, "size")
                    || !Journal.str(apk, "sha256").equals(new String(Files.readAllBytes(new File(f.getPath() + ".sha256").toPath()), StandardCharsets.US_ASCII).trim()))
                throw GameContent.fail("game.contentMismatch", "set APK changed: " + split);
            base |= "base".equals(split);
            bytes += f.length();
        }
        if (!base || baseOnly && apks.size() != 1) throw GameContent.fail("game.contentMismatch", "set layout");
        return bytes;
    }

    /** A recorded uninstall request whose package is already gone (the process died after the system call). */
    private boolean uninstallHappened(Journal j) throws IOException {
        return opPending(j, "uninstall") && !env.probe(j.packageName()).input.installed;
    }

    private boolean uninstall(Journal j) throws Exception {
        if (uninstallHappened(j)) { j.setOp("uninstall", 0, 0, env.now()); j.save(env.now()); log(j, "package gone"); return true; }
        if (!opSent(j, "uninstall")) {
            guardUninstall(j);
            long ts = env.now();
            j.setOp("uninstall", 0, Journal.OP_REQUESTED, ts);
            j.save(env.now());
            env.port().uninstall(runId, j.packageName());
            j.setOp("uninstall", 0, Journal.OP_SENT, ts);
            j.save(env.now());
            log(j, "uninstall requested");
        }
        return awaitOp(j, "uninstall");
    }

    // ---- install ---------------------------------------------------------------------------------------------

    private boolean install(Journal j, boolean inherit) throws Exception {
        // No request yet, or the process died before the call returned: (re)request. A retry abandons this run's
        // uncommitted sessions first (PackagePort.install).
        if (!opSent(j, "install")) {
            long bytes = verifySet(j, inherit);
            if (env.allocatableBytes() < bytes + 3 * GIB / 2) { j.put(STORAGE_NEED, bytes + 3 * GIB / 2); throw GameContent.fail("game.storage", "install space"); }
            List<PackagePort.Apk> apks = new ArrayList<>();
            File dir = env.setDir(runId);
            for (Map<String, Object> apk : j.setApks()) {
                String split = Journal.str(apk, "split");
                if (inherit && !"base".equals(split)) continue;
                apks.add(new PackagePort.Apk(split, new File(dir, SetBuilder.fileName(split))));
            }
            long ts = env.now();
            j.setOp("install", 0, Journal.OP_REQUESTED, ts);
            j.save(env.now());
            int session = env.port().install(runId, j.packageName(), apks, inherit);
            j.setOp("install", session, Journal.OP_SENT, ts);
            j.save(env.now());
            log(j, "install requested, session " + session + (inherit ? " (inherit)" : ""));
        }
        return awaitOp(j, "install");
    }

    // ---- package-op.json -------------------------------------------------------------------------------------

    private static boolean opPending(Journal j, String kind) { return opPending(j) && kind.equals(Journal.str(j.op(), "kind")); }
    private static boolean opPending(Journal j) {
        long status = Journal.num(j.op(), "status");
        return (status == Journal.OP_REQUESTED || status == Journal.OP_SENT) && !Journal.str(j.op(), "kind").isEmpty();
    }
    /** The system call returned; only its result is missing. */
    private static boolean opSent(Journal j, String kind) { return Journal.num(j.op(), "status") == Journal.OP_SENT && kind.equals(Journal.str(j.op(), "kind")); }

    private static final Pattern OP_KIND = Pattern.compile("\"kind\":\"(install|uninstall)\"");
    private static final Pattern OP_SESSION = Pattern.compile("\"sessionId\":(-?[0-9]{1,10})");
    private static final Pattern OP_STATUS = Pattern.compile("\"status\":(-?[0-9]{1,4})");
    private static final Pattern OP_TS = Pattern.compile("\"ts\":([0-9]{1,15})");

    /** The package-op.json result for the journal's pending op: {status, sessionId, ts}, or null when none matches yet. */
    long[] readOp(Journal j) {
        File f = new File(env.runDir(runId), OP_FILE);
        if (!f.isFile() || f.length() > 64 * 1024 || !opPending(j)) return null;
        String text;
        try { text = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8); } catch (IOException e) { return null; }
        Matcher kind = OP_KIND.matcher(text), session = OP_SESSION.matcher(text), status = OP_STATUS.matcher(text), ts = OP_TS.matcher(text);
        if (!kind.find() || !session.find() || !status.find() || !ts.find()) return null;
        String want = Journal.str(j.op(), "kind");
        long sid = Long.parseLong(session.group(1)), st = Long.parseLong(status.group(1)), t = Long.parseLong(ts.group(1));
        long wantSession = Journal.num(j.op(), "sessionId");
        if (!want.equals(kind.group(1)) || t < Journal.num(j.op(), "ts")) return null;
        if ("install".equals(want) && (wantSession <= 0 || sid != wantSession)) return null;
        return new long[]{st, sid, t};
    }

    /** Waits for the pending op's result. True = success; false = paused (journal waits USER_CONFIRM); throws on failure. */
    private boolean awaitOp(Journal j, String kind) throws Exception {
        long deadline = env.now() + env.opTimeoutMs(), lastProbe = 0;
        while (true) {
            long[] r = readOp(j);
            if (r != null && r[0] != -1) {
                j.setOp(kind, r[1], Math.max(0, r[0]), r[2]);
                j.save(env.now());
                if (r[0] == 0) { log(j, kind + " confirmed"); return true; }
                // a "failed" uninstall that removed the package anyway (e.g. a second dialog for the same package)
                if ("uninstall".equals(kind) && !env.probe(j.packageName()).input.installed) { j.setOp(kind, 0, 0, env.now()); j.save(env.now()); log(j, "package gone"); return true; }
                throw GameContent.fail("install".equals(kind) ? "game.installFailed" : "game.uninstallFailed", "status " + r[0]);
            }
            if (r != null && !env.confirmationPending(runId)) {
                // PENDING_USER_ACTION, but the dialog intent died with an earlier Hub process: Retry requests it again
                j.setWaiting(Journal.W_USER_CONFIRM); j.save(env.now());
                log(j, kind + " confirmation lost; waiting for Retry");
                return false;
            }
            if ("uninstall".equals(kind) && env.now() - lastProbe >= 5000) {
                lastProbe = env.now();
                if (!env.probe(j.packageName()).input.installed) { j.setOp(kind, 0, 0, env.now()); j.save(env.now()); log(j, "package gone"); return true; }
            }
            if (r != null && !Journal.W_USER_CONFIRM.equals(j.waiting())) { j.setWaiting(Journal.W_USER_CONFIRM); j.save(env.now()); }
            if (env.now() >= deadline) { j.setWaiting(Journal.W_USER_CONFIRM); j.save(env.now()); return false; }
            env.sleep(1000);
        }
    }

    /**
     * The op waits for a confirmation that no longer exists (Hub restarted, or the dialog could not be opened). The op is
     * cleared so the step requests it again: an install abandons its sessions first (also the committed one that waits
     * for the lost dialog); an uninstall goes through guard 1 again, and a package that is already gone is reported at once.
     */
    private void dropLostConfirmation(Journal j) {
        String kind = Journal.str(j.op(), "kind");
        log(j, "the " + kind + " confirmation was lost; requesting it again");
        if ("install".equals(kind)) { try { env.port().abandonCommitted(runId); } catch (RuntimeException ignored) { } }
        j.clearOp();
    }

    // ---- INSTALLED → VERIFIED --------------------------------------------------------------------------------

    void verifyInstalled(Journal j) throws Exception {
        Map<String, Object> target = target(j.packageName());
        Installed installed = env.probe(j.packageName());
        InstalledSet.Input in = installed.input;
        List<String> splits = new ArrayList<>(in.splitNames); Collections.sort(splits);
        List<String> want = new ArrayList<>();
        for (Object o : (List<?>) target.get("splits")) want.add(String.valueOf(o));
        Collections.sort(want);
        String problem = null;
        if (!in.installed) problem = "not installed";
        else if (in.versionCode != Journal.num(target, "baseVersionCode")) problem = "versionCode";
        else if (!splits.equals(want)) problem = "split set";
        else if (!in.signerSha256.equals(Collections.singletonList(j.keySha256()))) problem = "signer";
        else if (!Journal.FLOW_KEY_UPDATE.equals(j.flow()) && !env.hubPackageName().equals(installed.installer)) problem = "installer " + installed.installer;
        else {
            Map<String, Object> build = parseOrNull(in.buildJson);
            if (build == null || !Journal.str(j.payload(), "version").equals(Journal.str(build, "modVersion"))) problem = "build.json modVersion";
        }
        if (problem != null) throw GameContent.fail("game.installFailed", "verify: " + problem);
    }

    // ---- flow c1: saves --------------------------------------------------------------------------------------

    private SaveBridge bridge() throws IOException {
        ShellBackend shell = env.shell();
        if (shell == null || !shell.available()) throw new IOException("game.shellUnavailable");
        return new SaveBridge(shell);
    }

    private boolean shellAvailable() {
        ShellBackend shell = env.shell();
        return shell != null && shell.available();
    }

    /**
     * SET_BUILT → SAVES_EXPORTED: a fresh export (the user started the game after exportAfter) is listed and hashed. The
     * source is decided again on every run until this step succeeds: the shell when it is available now; otherwise the
     * chosen Documents folder (a shell job without a chosen folder keeps waiting for the shell).
     */
    private boolean exportSaves(Journal j) throws IOException {
        if (j.savesWaived()) { j.setSaves("files", new ArrayList<Object>()); return true; }
        boolean shell = shellAvailable();
        // a job that preflight gave the folder source skipped the user-0 check: the shell's /sdcard is user 0's storage
        if (shell && !Journal.SOURCE_SHELL.equals(j.savesSource()) && env.gameUid(j.packageName()) >= SaveBridge.PER_USER_RANGE) {
            log(j, "the shell sees Android user 0's storage, not this user's game; it is not used for the saves");
            shell = false;
        }
        boolean folder = !shell && (j.folderSource() || env.savesFolderChosen());
        if (!folder && !shell && shellAvailable()) throw new IOException("game.savesSourceMissing");
        if (!folder) {
            List<SaveBridge.FileInfo> files = currentExport(j, bridge());
            // no fresh export yet: start the game's process without its window, the VR mod exports at its start
            if (files == null && wakeGameForExport(j)) files = currentExport(j, bridge());
            boolean anySave = false;
            if (files != null) for (SaveBridge.FileInfo f : files) anySave |= f.isSave();
            if (files != null && !anySave) {
                // never block a player without saves: the job goes on as a reinstall without saves (nothing to lose)
                log(j, "the game has no saves; nothing to move");
                j.setSaves("waived", true); j.setSaves("waiverTyped", WAIVER_NO_SAVES); j.setSaves("noSavesFound", true);
                j.setSaves("files", new ArrayList<Object>());
                return true;
            }
            if (files == null) {
                j.setWaiting(Journal.W_GAME_START_EXPORT); j.save(env.now());
                log(j, "waiting for a game start to export saves");
                return false;
            }
            recordExport(j, files);
            j.setSaves("source", Journal.SOURCE_SHELL);
            return true;
        }
        j.setSaves("source", Journal.SOURCE_FOLDER);
        // an older mod payload cannot import saves from its APK, and without a shell nothing could restore them
        if (!j.payloadSaveImport()) throw new IOException("game.savesNeedShell");
        return copyFolder(j) != null;
    }

    /**
     * Starts the game's process through its exported androidx ProfileInstallReceiver: no activity, no VR scene; the
     * process start runs the VR mod's loader, which writes a fresh save export. Waits up to 30 s for it, then stops the
     * process. Never touches a running game (the player quits it first). False when nothing fresh appeared.
     */
    private boolean wakeGameForExport(Journal j) {
        return wakeGame(j, "save export", 30_000, () -> currentExport(j, bridge()) != null);
    }

    private interface Ready { boolean now() throws IOException; }
    /**
     * The window-less start described at {@link #wakeGameForExport}, for {@code why}, with its own time limit. The
     * broadcast names stopped packages too: a new install, and a game that an earlier call force-stopped, are "stopped".
     */
    private boolean wakeGame(Journal j, String why, long limitMs, Ready ready) {
        String pkg = j.packageName();
        if (pkg == null || !pkg.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")) return false;
        ShellBackend shell = env.shell();
        if (shell == null) return false;
        try {
            if (shell.run("pidof " + pkg).output.trim().matches("[0-9 ]+")) { log(j, "the game is running; the " + why + " happens at its next start"); return false; }
            shell.run("am broadcast -n " + pkg + "/androidx.profileinstaller.ProfileInstallReceiver -a androidx.profileinstaller.action.BENCHMARK_OPERATION --include-stopped-packages");
            log(j, "game process started without its window for the " + why);
            try {
                long deadline = env.now() + limitMs;
                while (env.now() < deadline) {
                    env.sleep(1500);
                    if (ready.now()) { log(j, why + " done by the window-less start"); return true; }
                }
                log(j, "no " + why + " after the window-less start");
            } finally { shell.run("am force-stop " + pkg); }
        } catch (Exception e) { log(j, "window-less game start failed: " + e.getClass().getSimpleName()); }
        return false;
    }

    /**
     * Folder source: copies the newest Documents set into {@code picked}, checks it and records it. Returns the list's
     * {@code written}, or null when the job now waits (SAVES_FOLDER without a readable folder, GAME_START_EXPORT when
     * the list is not newer than the job).
     */
    private Long copyFolder(Journal j) throws IOException {
        File picked = env.pickedSavesDir(runId);
        PickedSaves.Copy copy = env.copyPickedSaves(runId, picked);
        if (copy == null) {
            j.setWaiting(Journal.W_SAVES_FOLDER); j.save(env.now());
            log(j, "no readable saves folder; waiting for the player to choose it");
            return null;
        }
        if (copy.written * 1000L <= j.exportAfter()) {
            j.setWaiting(Journal.W_GAME_START_EXPORT); j.save(env.now());
            log(j, "the Documents save list (" + (copy.set.isEmpty() ? "saves" : copy.set) + ") is older than the job; waiting for a game start");
            return null;
        }
        List<SaveBridge.FileInfo> files = PickedSaves.validate(picked);
        recordExport(j, files);
        j.setSaves("folderWritten", copy.written);
        log(j, "saves read from the Documents folder " + (copy.set.isEmpty() ? "saves" : copy.set) + ": " + files.size());
        return copy.written;
    }

    private static void recordExport(Journal j, List<SaveBridge.FileInfo> files) throws IOException {
        for (SaveBridge.FileInfo f : files) if (f.isSave() && !SaveBridge.importable(f.name())) throw GameContent.fail("game.unsupportedInstall", "save name");
        List<Object> list = new ArrayList<>();
        for (SaveBridge.FileInfo f : files) list.add(f.toJson());
        j.setSaves("files", list);
        j.setSaves("docsDir", "");
        j.setSaves("packed", "");
    }

    /** Moves a c1 job back before the backup (guard 2, a changed copy): the backup and the pack run again. */
    private void backTo(Journal j, String state, String waiting) throws IOException {
        j.setSaves("packed", "");
        j.setState(state, env.now());
        j.setWaiting(waiting);
        j.save(env.now());
    }

    /**
     * The saves of the last game start after {@code exportAfter}, or null when no such start is visible yet. That start
     * wrote {@code save-files.txt} (newer than exportAfter); every save it lists must have an export newer than
     * exportAfter with the listed size (a failed copy of one save would otherwise be missed). Export files that the list
     * does not name are stale (a deleted slot; older kits never remove them) and are left out of the backup.
     */
    List<SaveBridge.FileInfo> currentExport(Journal j, SaveBridge bridge) throws IOException {
        long after = j.exportAfter();
        List<SaveBridge.FileInfo> all = bridge.sourceFiles();
        SaveBridge.FileInfo list = null;
        for (SaveBridge.FileInfo f : all) if (SaveBridge.SAVE_LIST.equals(f.rel)) list = f;
        if (list == null || list.mtimeSec * 1000L <= after) return null;
        Map<String, Long> listed = SaveBridge.listedSaves(bridge.readSaveList());
        if (listed == null) { log(j, "save-files.txt unreadable"); return null; }
        // a fresh list without saves: the game has none (a player who never saved); exportSaves goes on without saves
        if (listed.isEmpty()) { log(j, "save-files.txt lists no save"); List<SaveBridge.FileInfo> none = new ArrayList<>(); for (SaveBridge.FileInfo f : all) if (!f.isSave()) none.add(f); return none; }
        List<SaveBridge.FileInfo> out = new ArrayList<>();
        Set<String> seen = new TreeSet<>();
        for (SaveBridge.FileInfo f : all) {
            if (!f.isSave()) { out.add(f); continue; }
            Long size = listed.get(f.name());
            if (size == null) { log(j, "stale export left out: " + f.name()); continue; }
            if (f.size != size || f.mtimeSec * 1000L <= after) { log(j, "export of " + f.name() + " is not from the last start"); return null; }
            out.add(f); seen.add(f.name());
        }
        if (!seen.equals(listed.keySet())) { log(j, "a listed save has no export"); return null; }
        return out;
    }

    /**
     * SAVES_EXPORTED → SAVES_BACKED_UP: both copies written and proved, plus hashes.txt in the Hub backup. Shell source:
     * the shell copies from the game's folder. Folder source: the Hub copies its {@code picked} copy into its backup and
     * writes the Documents copy through MediaStore.
     */
    private void backupSaves(Journal j) throws IOException {
        if (j.savesWaived()) return;
        List<SaveBridge.FileInfo> files = files(j);
        if (files.isEmpty()) throw new IOException("game.savesNotExported");
        String docs = Journal.str(j.saves(), "docsDir");
        if (docs.isEmpty()) { docs = stamp(env.now()); j.setSaves("docsDir", docs); j.save(env.now()); }
        File own = env.savesDir(runId);
        if (!own.isDirectory() && !own.mkdirs()) throw new IOException("game.storage");
        if (j.folderSource()) {
            File picked = env.pickedSavesDir(runId);
            Map<String, File> copies = new TreeMap<>();
            for (SaveBridge.FileInfo f : files) {
                File target = new File(own, f.rel);
                copyVerified(new File(picked, f.name()), target, f.sha256);
                copies.put(f.rel, target);
            }
            try { env.writeDocsCopy(docs, copies); }
            catch (IOException e) {
                // a clash in MediaStore (e.g. a renamed " (1)" file): the next try uses a new folder name
                j.setSaves("docsDir", ""); j.save(env.now());
                throw e;
            }
            verifyFolderCopies(j);
        } else bridge().backup(runId, docs, files);
        StringBuilder hashes = new StringBuilder();
        for (SaveBridge.FileInfo f : files) hashes.append(f.sha256).append("  ").append(f.rel).append('\n');
        writeAtomic(new File(own, "hashes.txt"), hashes.toString().getBytes(StandardCharsets.US_ASCII));
        log(j, "saves backed up: " + files.size() + " files, Documents copy " + docs);
    }

    /**
     * Guard 2 (flow c1), right before the uninstall request. (i) The game was started again after the backup: every start
     * rewrites save-files.txt, so its hash (or a backed-up save's hash) differs; the job re-reads the export and backs up
     * again (SAVES_EXPORTED), or waits for a consistent start (SET_BUILT). (ii) A save copy was deleted or changed while
     * the job waited: it backs up again (SAVES_EXPORTED). Returns true when nothing changed.
     */
    boolean guardSavesUnchanged(Journal j) throws IOException {
        if (opSent(j, "uninstall")) return true; // the request is out already; the backup was proved before it
        SaveBridge bridge = bridge();
        List<SaveBridge.FileInfo> backed = files(j);
        List<String> rels = new ArrayList<>();
        Map<String, String> was = new TreeMap<>();
        for (SaveBridge.FileInfo f : backed) if (f.isSave() || SaveBridge.SAVE_LIST.equals(f.rel)) { rels.add(f.rel); was.put(f.rel, f.sha256); }
        Map<String, String> is = bridge.hashesInGame(rels);
        if (!was.equals(is)) {
            log(j, "the game was started after the backup; reading the export again");
            List<SaveBridge.FileInfo> current = currentExport(j, bridge);
            if (current == null) { backTo(j, "SET_BUILT", Journal.W_GAME_START_EXPORT); return false; }
            recordExport(j, current);
            backTo(j, "SAVES_EXPORTED", Journal.W_NONE);
            return false;
        }
        try { bridge.verifyBackup(runId, Journal.str(j.saves(), "docsDir"), backed); }
        catch (IOException changed) {
            if (!"game.savesChanged".equals(changed.getMessage())) throw changed;
            log(j, "a save copy changed or is gone; backing up again");
            j.setSaves("docsDir", "");
            backTo(j, "SAVES_EXPORTED", Journal.W_NONE);
            return false;
        }
        return true;
    }

    static final int GUARD_OK = 0, GUARD_MOVED = 1, GUARD_WAIT = 2;

    /**
     * Guard 2 for the folder source, right before the uninstall request: the newest Documents list must still be the one
     * that was copied ({@code saves.folderWritten}); a newer one (the game was started again) is copied, checked and
     * recorded, and the job backs up again (SAVES_EXPORTED), or waits for a newer start (SET_BUILT). A lost folder
     * permission waits SAVES_FOLDER (fail closed). A changed or missing save copy also backs up again.
     */
    int guardFolderUnchanged(Journal j) throws IOException {
        if (opSent(j, "uninstall")) return GUARD_OK; // the request is out already; the copies were proved before it
        String text = env.readPickedSaveList(runId);
        if (text == null) {
            j.setWaiting(Journal.W_SAVES_FOLDER); j.save(env.now());
            log(j, "the saves folder cannot be read before the uninstall; waiting for the player to choose it");
            return GUARD_WAIT;
        }
        PickedSaves.SaveList list = PickedSaves.parse(text);
        if (list == null || list.written != Journal.num(j.saves(), "folderWritten")) {
            log(j, "the Documents save list changed after the backup; reading it again");
            Long written = copyFolder(j); // records the new export, or sets a wait
            if (written == null) {
                String wait = j.waiting();
                backTo(j, "SET_BUILT", wait.isEmpty() ? Journal.W_GAME_START_EXPORT : wait);
                return GUARD_WAIT;
            }
            backTo(j, "SAVES_EXPORTED", Journal.W_NONE);
            return GUARD_MOVED;
        }
        try { verifyFolderCopies(j); }
        catch (IOException changed) {
            if (!"game.savesChanged".equals(changed.getMessage())) throw changed;
            log(j, "a save copy changed or is gone; backing up again");
            j.setSaves("docsDir", "");
            backTo(j, "SAVES_EXPORTED", Journal.W_NONE);
            return GUARD_MOVED;
        }
        return GUARD_OK;
    }

    /** Folder source: the Hub backup and the Hub's Documents copy hold every recorded hash ({@code game.savesChanged}). */
    private void verifyFolderCopies(Journal j) throws IOException {
        List<SaveBridge.FileInfo> backed = files(j);
        String docs = Journal.str(j.saves(), "docsDir");
        if (backed.isEmpty() || docs.isEmpty()) throw new IOException("game.savesChanged");
        File own = env.savesDir(runId);
        List<String> rels = new ArrayList<>();
        for (SaveBridge.FileInfo f : backed) {
            File copy = new File(own, f.rel);
            if (!copy.isFile() || copy.length() != f.size || !f.sha256.equals(GamecodeFill.fileSha256(copy))) throw new IOException("game.savesChanged");
            rels.add(f.rel);
        }
        Map<String, String> docsHashes = env.docsCopyHashes(docs, rels);
        for (SaveBridge.FileInfo f : backed) if (!f.sha256.equals(docsHashes.get(f.rel))) throw new IOException("game.savesChanged");
    }

    /** Copies one file (tmp, fsync, rename) and checks its hash. */
    private static void copyVerified(File from, File to, String sha256) throws IOException {
        File parent = to.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IOException("game.storage");
        File tmp = new File(to.getPath() + ".tmp");
        java.security.MessageDigest md = GameContent.sha256();
        try (InputStream in = new FileInputStream(from); FileOutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[1 << 16]; int r;
            while ((r = in.read(buf)) > 0) { md.update(buf, 0, r); out.write(buf, 0, r); }
            out.getFD().sync();
        } catch (FileNotFoundException missing) { tmp.delete(); throw new IOException("game.savesChanged", missing); }
        if (!GameContent.hex(md.digest()).equals(sha256)) { tmp.delete(); throw new IOException("game.savesChanged"); }
        try { Files.move(tmp.toPath(), to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE); }
        catch (java.nio.file.AtomicMoveNotSupportedException e) { Files.move(tmp.toPath(), to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
    }

    /**
     * SAVES_BACKED_UP → SAVES_PACKED (section 14). When the payload's mod imports saves from its APK, the base is rebuilt
     * with {@code assets/rdrvr/save-import/import.txt} and the backed-up saves (re-hashed first), and the set entry and
     * {@code saves.packed} are updated. Waived saves, or an older payload (shell source), only advance. Returns false
     * when a backed-up save no longer matches its hash: the job goes back to SAVES_EXPORTED and backs up again.
     */
    private boolean packSaves(Journal j) throws Exception {
        if (j.savesWaived() || !j.payloadSaveImport()) return true;
        if (opPending(j, "uninstall")) return true; // never rebuild while an uninstall request of an older Hub is out
        List<SaveBridge.FileInfo> saves = new ArrayList<>();
        for (SaveBridge.FileInfo f : files(j)) if (f.isSave()) saves.add(f);
        if (saves.isEmpty()) throw new IOException("game.savesNotExported");
        File own = env.savesDir(runId);
        for (SaveBridge.FileInfo f : saves) {
            File copy = new File(own, f.rel);
            String sha;
            try { sha = copy.isFile() ? GamecodeFill.fileSha256(copy) : ""; }
            catch (IOException unreadable) { sha = ""; }
            if (copy.length() != f.size || !f.sha256.equals(sha)) {
                log(j, "the backup of " + f.name() + " changed or cannot be read before the pack; backing up again");
                j.setSaves("docsDir", "");
                backTo(j, "SAVES_EXPORTED", Journal.W_NONE);
                throw new IOException("game.savesChanged"); // Retry backs up again (no loop inside one run)
            }
        }
        byte[] index = PickedSaves.importTxt(runId, saves);
        List<ApkRewriter.Added> added = new ArrayList<>();
        added.add(ApkRewriter.bytes(PickedSaves.IMPORT_TXT, 8, index));
        for (SaveBridge.FileInfo f : saves) added.add(ApkRewriter.file(RecipePack.HUB_RESERVED + f.name(), 8, new File(own, f.rel), f.sha256));
        Installed installed = env.probe(j.packageName());
        if (!installed.input.installed || !installed.apks.containsKey("base")) throw new IOException("game.unsupportedInstall");
        env.progress(j, "pack", 0, 0);
        SetBuilder.ApkResult base = build(j, installed, added, true, "pack:").get(0);
        List<Map<String, Object>> apks = new ArrayList<>();
        for (Map<String, Object> apk : j.setApks()) apks.add("base".equals(Journal.str(apk, "split")) ? apkJson(base) : apk);
        j.setSet(apks);
        j.setSaves("packed", GameContent.sha256(index));
        log(j, "saves packed into the base: " + saves.size());
        return true;
    }

    /**
     * VERIFIED → SAVES_RESTORED. The owner check comes first ({@link SaveBridge#restore}): the uninstall removed the game's
     * Android/data folder, and a {@code files} or {@code rdrvr} folder made by the shell would stay owned by uid 2000, so
     * the game could never write there. While they are missing the job waits GAME_FIRST_START (the player starts the game
     * once to its main menu); every resume checks again. When they are still missing after Continue, the Hub starts the
     * game's process without its window (the VR mod's loader creates rdrvr once it has hashed the engine) and checks
     * again; if that does not help either, {@code saves.folderMissing} makes the UI say so. A folder of another uid is {@code game.dataFolderNotGame} (Retry;
     * nothing is deleted, the save copies stay).
     */
    private boolean restoreSaves(Journal j) throws IOException {
        int uid = env.gameUid(j.packageName());
        if (uid < 10000) throw GameContent.fail("game.installFailed", "no app uid for the installed game");
        boolean restored;
        try {
            restored = bridge().restore(runId, files(j), uid);
            if (!restored && continuedAfterInstall) {
                env.progress(j, "restore", 0, 0);
                wakeGame(j, "game data folder", 60_000, () -> bridge().gameFolder(uid) != SaveBridge.GameFolder.MISSING);
                restored = bridge().restore(runId, files(j), uid);
                j.setSaves("folderMissing", !restored);
            }
        }
        catch (IOException e) {
            // A resume nudge (boot, service restart) without the shell keeps the first-start wait and its text; Continue
            // (userAction clears the wait first) shows the shell error.
            if (Journal.W_GAME_FIRST_START.equals(j.waiting()) && "game.shellUnavailable".equals(errorKey(e))) {
                log(j, "shell unavailable while waiting for the first game start; still waiting");
                return false;
            }
            throw e;
        }
        if (!restored) {
            if (!Journal.W_GAME_FIRST_START.equals(j.waiting())) log(j, "the game's files/rdrvr folder does not exist yet; waiting for the first game start");
            j.setWaiting(Journal.W_GAME_FIRST_START); j.save(env.now());
            return false;
        }
        j.setSaves("folderMissing", false);
        log(j, "saves staged in save-import");
        return true;
    }

    /**
     * SAVES_RESTORED → DONE once every staged import was renamed to {@code .done} with the backed-up bytes (the kit renames
     * only after the save was written). A later save-export is informational only: the player may have played and saved
     * again before the Hub looked, and on the first start of a fresh install the export runs before the import.
     */
    private boolean checkImport(Journal j) throws IOException {
        if (j.savesWaived()) { finish(j); return true; }
        if (j.folderSource()) {
            // folder source: the mod's Documents list of a start after the install reports the APK import (section 14)
            String text = env.readPickedSaveList(runId);
            if (text == null) {
                j.setWaiting(Journal.W_SAVES_FOLDER); j.save(env.now());
                log(j, "the saves folder cannot be read; waiting for the player to choose it again");
                return false;
            }
            String result = PickedSaves.confirm(text, files(j), runId, Journal.num(j.saves(), "installedAt"));
            if ("done".equals(result)) { log(j, "import confirmed by the Documents save list"); finish(j); return true; }
            if ("mismatch".equals(result)) throw GameContent.fail("game.importNotConfirmed", "Documents save list");
            j.setWaiting(Journal.W_GAME_START_IMPORT); j.save(env.now());
            return false;
        }
        SaveBridge.ImportStatus status = bridge().importStatus(files(j));
        // the staged saves are imported at the game's process start: start it without its window instead of asking the player
        if (!status.complete() && status.hashMismatch.isEmpty() && wakeGame(j, "save import", 30_000, () -> bridge().importStatus(files(j)).complete()))
            status = bridge().importStatus(files(j));
        if (!status.exportDiffers.isEmpty()) log(j, "save-export differs from the backup (played since the import): " + status.exportDiffers);
        if (status.complete()) { log(j, "imports confirmed: " + status.done.size()); finish(j); return true; }
        if (!status.hashMismatch.isEmpty()) throw GameContent.fail("game.importNotConfirmed", "hash");
        j.setWaiting(Journal.W_GAME_START_IMPORT); j.save(env.now());
        return false;
    }

    private static List<SaveBridge.FileInfo> files(Journal j) {
        List<SaveBridge.FileInfo> out = new ArrayList<>();
        for (Map<String, Object> m : j.saveFiles()) out.add(SaveBridge.FileInfo.fromJson(m));
        return out;
    }

    // ---- terminal states (guard 3) ---------------------------------------------------------------------------

    /** DONE: deletes the set, the payload and the Hub save backup (never the Documents copy), then the lock. */
    void finish(Journal j) throws IOException {
        if (Journal.FLOW_MIGRATE.equals(j.flow()) && !j.savesWaived()) {
            try { ShellBackend shell = env.shell(); if (shell != null && shell.available()) new SaveBridge(shell).cleanup(runId); } catch (IOException ignored) { }
            deleteTree(env.savesDir(runId));
            env.releaseSavesFolder();
        }
        deleteTree(env.setDir(runId));
        new File(env.runDir(runId), PAYLOAD_FILE).delete();
        j.setState(Journal.DONE, env.now());
        j.clearError(); j.setWaiting(Journal.W_NONE);
        j.save(env.now());
        releaseLock();
        log(j, "DONE");
    }

    /** FAILED or CANCELLED (only before UNINSTALLED): the installed game is untouched, so the set and payload go too. */
    void terminate(Journal j, String state, String code, String detail) throws IOException {
        if (!cancellable(j)) throw new IllegalStateException(state + " after UNINSTALLED or with an uninstall request out");
        try { env.port().abandon(runId); } catch (RuntimeException ignored) { }
        deleteTree(env.setDir(runId));
        new File(env.runDir(runId), PAYLOAD_FILE).delete();
        j.setError(code, detail);
        j.setState(state, env.now());
        j.setWaiting(Journal.W_NONE);
        j.save(env.now());
        releaseLock();
        log(j, state + " " + code);
    }

    private void releaseLock() {
        File active = activeFile(env, runId);
        if (runId.equals(activeRunId(active))) active.delete();
    }

    // =====================================================================================================
    // helpers

    Map<String, Object> target(String packageName) throws IOException {
        for (Map<String, Object> t : env.catalogTargets()) if (packageName.equals(Journal.str(t, "packageName"))) return t;
        throw new IOException("game.unsupportedInstall");
    }

    private static Map<String, Object> parseOrNull(byte[] bytes) {
        if (bytes == null) return null;
        try { return Json.asObject(Json.parse(bytes)); } catch (IOException | RuntimeException e) { return null; }
    }

    static String stamp(long now) {
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date(now));
    }

    void log(Journal j, String line) {
        File f = new File(env.runDir(runId), LOG_FILE);
        if (f.length() > LOG_MAX) return;
        try (FileOutputStream out = new FileOutputStream(f, true)) {
            out.write((stamp(env.now()) + " " + Journal.ascii(line, 300) + "\n").getBytes(StandardCharsets.US_ASCII));
        } catch (IOException ignored) { }
    }

    static void writeAtomic(File target, byte[] bytes) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IOException("game.storage");
        File tmp = new File(target.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(bytes); out.getFD().sync(); }
        try { Files.move(tmp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE); }
        catch (java.nio.file.AtomicMoveNotSupportedException e) { Files.move(tmp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
    }

    static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.isDirectory() && !Files.isSymbolicLink(f.toPath()) ? f.listFiles() : null;
        if (children != null) for (File c : children) deleteTree(c);
        f.delete();
    }
}
