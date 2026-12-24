package org.vrmods.hub.game;

import android.content.Context;
import android.content.Intent;
import org.json.JSONArray;
import org.json.JSONObject;
import org.vrmods.hub.build.GameJob;
import org.vrmods.hub.build.InstalledSet;
import org.vrmods.hub.build.Journal;
import org.vrmods.hub.core.HubEngine;
import org.vrmods.hub.personal.PersonalUpdates;
import java.io.File;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * The RDR1 card's controller: classifies the installed game (section 8), offers the flows (a), (b), C0, (c1) and the
 * typed "continue without saves", starts jobs in {@link GameJobService}, and reports job state to the UI.
 * No path or command ever comes from JavaScript: actions name a flow and carry only the typed confirmation phrase.
 */
public final class GameJobs {
    public static final String PACKAGE = "com.rockstargames.rdr";
    private static GameJobs instance;
    private final Context context;
    private final GameEnv env;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Set<String> cancelRuns = Collections.synchronizedSet(new HashSet<>());
    private volatile Runnable listener;
    private volatile String probeClass = "", probeReason = "", probePackage = "";
    private volatile boolean probeDocsSaves;
    private volatile long probedAt, setBytes, baseBytes, freeBytes = -1;
    private volatile boolean probing, shellNow;
    private volatile String runningId = "", phase = "";
    private volatile long done, total, lastEmit;

    public static synchronized GameJobs get(Context context) {
        if (instance == null) instance = new GameJobs(context.getApplicationContext());
        return instance;
    }
    private GameJobs(Context context) { this.context = context; this.env = new GameEnv(context); }
    public GameEnv env() { return env; }
    public void setListener(Runnable listener) { this.listener = listener; }
    private void emit() { Runnable r = listener; if (r != null) r.run(); }

    // ------------------------------------------------------------------ probe

    /** Re-classifies the installed game on a worker (reads only the base APK's central directory). */
    public void refreshProbe() {
        if (probing) return;
        probing = true;
        worker.execute(() -> {
            try {
                GameJob.Installed installed = env.probe(PACKAGE);
                String pkg = PACKAGE;
                if (!installed.input.installed) for (String refused : env.refusedPackages()) {
                    GameJob.Installed other = env.probe(refused);
                    if (other.input.installed) { installed = other; pkg = refused; break; }
                }
                List<InstalledSet.Target> targets = new ArrayList<>();
                for (Map<String, Object> t : env.catalogTargets()) targets.add(InstalledSet.Target.fromCatalog(t));
                InstalledSet.Result result = InstalledSet.classify(installed.input, targets, env.refusedPackages());
                probeClass = result.kind.name(); probeReason = result.reason; probePackage = pkg; setBytes = installed.setBytes();
                baseBytes = installed.apks.containsKey("base") ? installed.apks.get("base").length() : 0;
                try { freeBytes = env.allocatableBytes(); } catch (Exception unknown) { freeBytes = -1; }
                // only a mod that writes Documents/RDR1VR/saves can be a folder source; older mods (0.2.0, 0.3.0) never wrote it
                String build = installed.input.buildJson == null ? "" : new String(installed.input.buildJson, java.nio.charset.StandardCharsets.UTF_8);
                probeDocsSaves = build.contains("\"" + org.vrmods.hub.build.RecipePack.FEATURE_DOCUMENTS_SAVES + "\"");
            } catch (Exception error) {
                probeClass = "UNSUPPORTED"; probeReason = error.getClass().getSimpleName();
            } finally {
                shellNow = LocalAdbShell.get(context).connectedNow();
                try { SavesFolder.refresh(context); } catch (RuntimeException ignored) { }
                probedAt = System.currentTimeMillis(); probing = false;
                emit();
            }
        });
    }

    // ------------------------------------------------------------------ UI state

    public String activeRunId() { return GameJob.activeRunId(env.activeFile()); }

    /** True when a reinstall with saves can read them now: the local shell, or a valid Documents saves folder. */
    public boolean saveSourceReady() {
        if (LocalAdbShell.get(context).connectedNow()) return true;
        try { return SavesFolder.summary().optBoolean("valid"); } catch (RuntimeException e) { return false; }
    }

    /** The {@code game} object of the rdr1 card. */
    public JSONObject state(JSONObject mod) {
        JSONObject s = new JSONObject();
        try {
            String cls = probeClass;
            s.put("class", cls).put("reason", probeReason).put("probed", probedAt > 0).put("shell", shellNow)
                    .put("needGiB", (GameJob.needBytes(false, setBytes, baseBytes) + 999_999_999L) / 1_000_000_000L) // GB as Quest Settings shows them
                    .put("needBytes", GameJob.needBytes(false, setBytes, baseBytes)).put("needUpdateBytes", GameJob.needBytes(true, setBytes, baseBytes))
                    .put("freeBytes", freeBytes)
                    .put("confirmPhrase", GameJob.CONFIRM_REINSTALL).put("waiverPhrase", GameJob.WAIVER_NO_SAVES)
                    .put("stopPhrase", GameJob.CONFIRM_STOP);
            // section 14: where the saves can come from (the local ADB shell, or the Documents folder the player chose)
            JSONObject folder = SavesFolder.summary();
            s.put("savesFolder", folder).put("saveSources", new JSONObject().put("shell", shellNow).put("folder", folder.optBoolean("valid")))
                    .put("docsSaves", probeDocsSaves);
            HubKeys keys = new HubKeys(context);
            String hubKey = keys.signer();
            s.put("hubKey", hubKey != null).put("hubKeyExport", hubKey == null ? "" : HubKeys.exportDisplayPath(hubKey));
            boolean release = mod.optBoolean("personalAvailable");
            s.put("releaseAvailable", release).put("releaseVersion", mod.optString("personalReleaseVersion"))
                    .put("feedStatus", mod.optString("personalFeedStatus"));
            String active = activeRunId();
            JSONArray offers = new JSONArray();
            boolean busy = active != null || HubEngine.get(context).snapshot().optBoolean("busy") || PersonalUpdates.get(context).busy();
            if (!busy && release) {
                if ("STOCK".equals(cls)) offers.put("first-install");
                if ("HUB_KEY".equals(cls) && !"same".equals(mod.optString("personalComparison")) && !"older".equals(mod.optString("personalComparison"))) offers.put("key-update");
            }
            // A mod signed by another key (the PC kit's personal key): the Hub reinstalls it with its own key and moves the saves.
            // No PC key import is offered - the Hub works without a PC. Without a published pack only the 'not published' note shows.
            if (!busy && "FOREIGN_MOD".equals(cls) && release) { offers.put("migrate"); offers.put("migrate-nosaves"); }
            s.put("offers", offers);
            if (active != null) s.put("job", jobState(active));
            else {
                String last = context.getSharedPreferences("game_jobs", Context.MODE_PRIVATE).getString("lastRun", "");
                if (Journal.validRunId(last)) {
                    try {
                        Journal j = Journal.load(env.runDir(last));
                        if (System.currentTimeMillis() - Journal.num(j.snapshot(), "updatedAt") < 24 * 3600_000L)
                            s.put("lastJob", new JSONObject().put("state", j.state()).put("flow", j.flow()).put("errorCode", j.errorCode())
                                    .put("storageNeed", Journal.num(j.snapshot(), GameJob.STORAGE_NEED))
                                    .put("setPath", "Android/data/" + context.getPackageName() + "/files/rdr-set/" + last + "/"));
                    } catch (Exception ignored) { }
                }
            }
        } catch (Exception ignored) { }
        return s;
    }

    private JSONObject jobState(String runId) throws Exception {
        JSONObject o = new JSONObject().put("runId", runId);
        Journal j;
        try { j = Journal.load(env.runDir(runId)); }
        catch (Exception unreadable) { return o.put("state", "UNKNOWN").put("canCancel", false).put("canStop", !runId.equals(runningId)); }
        boolean running = runId.equals(runningId);
        boolean confirm = HubEngine.get(context).gameConfirmationPending(runId);
        // the dialog was opened: no button until its result arrives (a second approval broke a running install)
        boolean openable = confirm && HubEngine.get(context).gameConfirmationOpenable(runId);
        String waiting = j.waiting();
        o.put("flow", j.flow()).put("state", j.state()).put("waiting", waiting).put("errorCode", j.errorCode())
                .put("storageNeed", Journal.num(j.snapshot(), GameJob.STORAGE_NEED))
                .put("stepIndex", j.index(j.state())).put("stepCount", j.states().size() - 1).put("running", running)
                .put("pastUninstall", j.pastUninstall())
                .put("canCancel", GameJob.cancellable(j)).put("canConfirm", openable).put("confirmOpened", confirm && !openable)
                // the way out of any state that cannot finish; it keeps the set and the save copies (Cancel deletes the set)
                .put("canStop", !running && (!GameJob.cancellable(j) || j.index(j.state()) >= j.index("SET_BUILT")))
                .put("confirmLost", !confirm && Journal.W_USER_CONFIRM.equals(waiting))
                .put("canContinue", !running && gameStartWait(waiting))
                .put("canRetry", !running && !confirm && !gameStartWait(waiting))
                .put("version", Journal.str(j.payload(), "version"))
                .put("setPath", "Android/data/" + context.getPackageName() + "/files/rdr-set/" + runId + "/")
                .put("docsDir", Journal.str(j.saves(), "docsDir"))
                .put("savesSource", j.savesSource()).put("folderMissing", j.folderMissing());
        // section 14: the folder controls appear while the job can use them; the pairing controls while the shell is missing
        boolean c1 = Journal.FLOW_MIGRATE.equals(j.flow()) && !j.savesWaived();
        boolean beforeExport = j.index(j.state()) < j.index("SAVES_EXPORTED");
        boolean folderWait = j.folderSource() ? Journal.W_SAVES_FOLDER.equals(waiting) || Journal.W_GAME_START_EXPORT.equals(waiting) || Journal.W_GAME_START_IMPORT.equals(waiting)
                        || "game.savesFolderInvalid".equals(j.errorCode()) // its text asks to choose the folder again
                :Journal.W_SHELL.equals(waiting) && beforeExport && j.payloadSaveImport(); // a shell job that lost the shell may switch to the folder
        o.put("canPickSaves", c1 && !running && folderWait)
                .put("pairInline", c1 && !running && !shellNow && (Journal.W_SHELL.equals(waiting) || Journal.W_SAVES_FOLDER.equals(waiting)));
        if (running && runId.equals(progressRun)) o.put("phase", phase).put("done", done).put("total", total);
        return o;
    }
    private volatile String progressRun = "";
    /** Waits that the player ends by starting the game; the UI offers Continue (it re-runs the check) instead of Retry. */
    static boolean gameStartWait(String waiting) {
        return Journal.W_GAME_START_EXPORT.equals(waiting) || Journal.W_GAME_START_IMPORT.equals(waiting) || Journal.W_GAME_FIRST_START.equals(waiting)
                || Journal.W_SAVES_FOLDER.equals(waiting);
    }

    /**
     * The player chose a saves folder (SavesFolder.onResult): inspect it, update the UI, and resume the active job when it
     * waits for the folder or a game start (the folder may already hold the newer list), or for the shell before export.
     */
    void savesFolderChosen() {
        worker.execute(() -> {
            try {
                SavesFolder.refresh(context);
                String active = activeRunId();
                if (active == null || active.equals(runningId)) return;
                Journal j = Journal.load(env.runDir(active));
                String w = j.waiting();
                boolean folderJob = Journal.FLOW_MIGRATE.equals(j.flow()) && !j.savesWaived();
                boolean resume = Journal.W_SAVES_FOLDER.equals(w)
                        || (Journal.W_GAME_START_EXPORT.equals(w) || Journal.W_GAME_START_IMPORT.equals(w) || "game.savesFolderInvalid".equals(j.errorCode())) && j.folderSource()
                        || Journal.W_SHELL.equals(w) && j.index(j.state()) < j.index("SAVES_EXPORTED") && j.payloadSaveImport();
                if (folderJob && resume) resume(active, true);
            } catch (Exception ignored) {
            } finally { emit(); }
        });
    }

    // ------------------------------------------------------------------ actions

    /**
     * Starts a flow after the typed confirmation: {@code first-install} and {@code migrate} need {@link GameJob#CONFIRM_REINSTALL};
     * {@code migrate-nosaves} needs {@link GameJob#WAIVER_NO_SAVES}; {@code key-update} needs none.
     */
    public void start(String flow, String typed, Consumer<String> message) {
        worker.execute(() -> {
            try {
                String cls = probeClass;
                boolean waive = "migrate-nosaves".equals(flow);
                String jobFlow = waive ? Journal.FLOW_MIGRATE : flow;
                String want = "first-install".equals(flow) ? "STOCK" : "key-update".equals(flow) ? "HUB_KEY" : "FOREIGN_MOD";
                if (Journal.states(jobFlow) == null) { message.accept("native.unknownAction"); return; }
                if (!want.equals(cls)) { message.accept("game.unsupportedInstall"); return; }
                if (("first-install".equals(flow) || "migrate".equals(flow)) && !GameJob.CONFIRM_REINSTALL.equals(typed)) { message.accept("rdr.typedMismatch"); return; }
                if (waive && !GameJob.WAIVER_NO_SAVES.equals(typed)) { message.accept("rdr.typedMismatch"); return; }
                if (HubEngine.get(context).snapshot().optBoolean("busy") || PersonalUpdates.get(context).busy()) { message.accept("game.busyJob"); return; }
                if ("migrate".equals(flow) && !LocalAdbShell.get(context).available() && !SavesFolder.refresh(context).optBoolean("valid")) {
                    message.accept("game.savesSourceMissing"); return;
                }
                String runId = GameJob.newRunId(System.currentTimeMillis(), new SecureRandom());
                // the waiver phrase is the stronger consent: it also confirms the reinstall
                GameJob.create(env, runId, jobFlow, PACKAGE, waive ? GameJob.CONFIRM_REINSTALL : typed, waive, waive ? typed : "",
                        System.currentTimeMillis());
                context.getSharedPreferences("game_jobs", Context.MODE_PRIVATE).edit().putString("lastRun", runId).apply();
                resume(runId, false);
            } catch (Exception error) {
                String key = error.getMessage();
                message.accept(key != null && key.matches("game\\.[A-Za-z]+") ? key : "native.actionFailed");
            } finally { emit(); }
        });
    }

    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    private volatile boolean limitTimer;
    /**
     * A job stopped by the GitHub limit (it waits for Retry) goes on by itself once the limit is over: when the Hub
     * opens, after a check, and at the end of the limit while the Hub stays open. The player does not need Retry.
     */
    public void resumeAfterRateLimit() {
        worker.execute(() -> {
            try {
                String active = activeRunId();
                if (active == null || active.equals(runningId)) return;
                Journal j = Journal.load(env.runDir(active));
                if (j.terminal() || !Journal.W_RETRY.equals(j.waiting()) || !"core.error.rateLimit".equals(j.errorCode())) return;
                long until = HubEngine.get(context).githubLimitedUntil();
                if (until == 0) { resume(active, true); return; }
                if (limitTimer) return;
                limitTimer = true;
                main.postDelayed(() -> { limitTimer = false; resumeAfterRateLimit(); }, Math.max(1_000L, until - System.currentTimeMillis() + 5_000L));
            } catch (Exception ignored) { } // e.g. no foreground-service start from the background: the next Hub start resumes it
        });
    }

    /** Starts (or nudges) the service for a run. {@code user}: Retry / Continue pressed. */
    public void resume(String runId, boolean user) {
        if (!Journal.validRunId(runId)) return;
        Intent intent = new Intent(HubEngine.ACTION_GAME_JOB_RESUME).setClass(context, GameJobService.class)
                .putExtra("runId", runId).putExtra("user", user);
        context.startForegroundService(intent);
    }

    /** Cancel (guard 5: only before UNINSTALLED). A running job sees the request at its next step or byte block. */
    public void cancel(String runId, Consumer<String> message) {
        if (!Journal.validRunId(runId)) return;
        if (runId.equals(runningId)) { cancelRuns.add(runId); HubEngine.get(context).cancelGameTransfer(); return; }
        worker.execute(() -> {
            try { if (!GameJob.cancelIdle(env, runId)) message.accept("rdr.cancelRefused"); }
            catch (Exception error) {
                // the service started this run meanwhile: hand the cancel to the running job
                if ("game.busyJob".equals(error.getMessage())) { cancelRuns.add(runId); HubEngine.get(context).cancelGameTransfer(); }
                else message.accept("native.actionFailed");
            }
            finally { refreshProbe(); emit(); }
        });
    }

    /** "Stop setup, keep files" after the typed {@link GameJob#CONFIRM_STOP}: ends a job that cannot finish, keeps every file. */
    public void stop(String runId, String typed, Consumer<String> message) {
        if (!Journal.validRunId(runId)) return;
        if (!GameJob.CONFIRM_STOP.equals(typed)) { message.accept("rdr.typedMismatch"); return; }
        worker.execute(() -> {
            try { GameJob.stopKeepFiles(env, runId); message.accept("game.stopped"); }
            catch (Exception error) { message.accept("game.busyJob".equals(error.getMessage()) ? "game.busyJob" : "native.actionFailed"); }
            finally { refreshProbe(); emit(); }
        });
    }

    /**
     * True when a Hub self-update must not replace the Hub now: an RDR job is running, has a package op out or a pending
     * system dialog, or its journal cannot be read (use Stop first). A job idling in a journaled wait does not block.
     */
    public static boolean blocksSelfUpdate(Context context) {
        GameJobs jobs = get(context);
        if (!jobs.env.activeFile().exists()) return false;
        String active = jobs.activeRunId();
        if (active == null || active.equals(jobs.runningId) || GameJob.isRunning(active)) return true;
        if (HubEngine.get(context).gameConfirmationPending(active)) return true;
        try { return !GameJob.idleForSelfUpdate(Journal.load(jobs.env.runDir(active))); }
        catch (Exception unreadable) { return true; }
    }
    boolean cancelRequested(String runId) { return cancelRuns.contains(runId); }

    // ------------------------------------------------------------------ service callbacks

    void running(String runId, boolean on) {
        runningId = on ? runId : "";
        if (!on) {
            cancelRuns.remove(runId); phase = ""; done = 0; total = 0; refreshProbe();
            // the job may have just hit the GitHub limit with the Hub open: go on at the limit's end. Only while a limit is
            // known (gh.retryAt), so a 403 from a download host (no retry time) never restarts the job in a loop.
            if (HubEngine.get(context).githubLimitedUntil() > 0) resumeAfterRateLimit();
        }
        emit();
    }
    void progress(String runId, String phase, long done, long total) {
        this.progressRun = runId; this.phase = phase; this.done = done; this.total = total;
        long now = System.currentTimeMillis();
        if (now - lastEmit < 700) return;
        lastEmit = now;
        GameJobService.progress(context, phase, done, total);
        emit();
    }
}
