package org.vrmods.hub.smoke;

import android.content.pm.PackageInfo;
import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Real RDR1 flows (docs/GAME-BUILD-PACK.md section 9) and the Hub self-update, driven through the Hub's own
 * GameJobService / HubEngine. Run only manually, with explicit approval, and only through
 * tests/run-device-smoke.ps1 -GameMode ... -ConfirmRealGame com.rockstargames.rdr. Payloads come from
 * tests/fake-github.mjs; nothing is downloaded from or published to GitHub.
 *
 * Modes:
 *   rdr-probe              read-only facts (classification inputs, save-export hashes); changes nothing
 *   rdr-firstinstall       flow (a)  STOCK      -> Hub key set, until DONE
 *   rdr-migrate            flow (c1) FOREIGN_MOD -> Hub key set, until VERIFIED waiting GAME_FIRST_START (or
 *                          SAVES_RESTORED waiting GAME_START_IMPORT); -e until DONE with -e hostGameStart true runs to DONE
 *   rdr-migrate-finish     after the user started the game: resume until DONE, compare saves round trip
 *   rdr-keyupdate          flow (b)  HUB_KEY    -> base-only INHERIT_EXISTING update, until DONE
 *   rdr-resume             resume the active job (after a host force-stop) until -e until STATE (default DONE)
 *   hub-selfupdate         download VR-Mods-Hub-X.Y.Z.apk from the fake release and commit (process is replaced)
 *   hub-selfupdate-check   after replacement: versionCode/versionName/signer, pending.json
 * Prompts are off (adopted INSTALL/DELETE identity + USER_ACTION_UNSPECIFIED) unless -e prompts true
 * (real-flow variant: the user taps the system dialogs in the headset).
 *
 * Opt-in host stand-ins for the player (test seams only; never used unless the host passes them):
 *   -e hostUninstall true  with prompts off, when the job waits USER_CONFIRM for an UNINSTALL (on Quest the adopted
 *                          DELETE_PACKAGES identity still gets PENDING_USER_ACTION), run "pm uninstall" once per request
 *                          instead of the user's tap. Never for installs.
 *   -e hostGameStart true  when the job waits GAME_FIRST_START or GAME_START_IMPORT, start the game's launcher activity
 *                          (am start; works while the headset sleeps), wait up to 90 s for rdrvr owned by the game uid or
 *                          every staged import renamed to .done, then am force-stop and nudge the job.
 */
public final class GameSmoke extends GameSmokeBase {
    static final String RDR = "com.rockstargames.rdr";
    static final long RDR_CODE = 63226194L;
    static final List<String> RDR_SPLITS = Collections.unmodifiableList(Arrays.asList("data0", "data1", "game0", "game1", "game2", "game3"));
    static final String STOCK_SIGNER = "a54b28d5675941c1d39d6937b4f8e4c69966dede417aca2785bd8dc840c8d1d8";
    static final String HUB_SIGNER = "117bfbe93153f9ac5504534764dee440a3080b5930bc80f02ad9f6e44928f802";
    static final String ENGINE = "lib/arm64-v8a/librdr.so", ENGINE_CRC = "806ae375";
    static final long ENGINE_SIZE = 1323108640L;
    static final String RDR_DATA = "/sdcard/Android/data/com.rockstargames.rdr/files/rdrvr";
    static final String DOCS = "/sdcard/Documents/VRModsHub";

    static final int MAX_HOST_STARTS = 3;
    /** After a host game start the next one for the same wait needs the job to have re-checked, and this much time. */
    static final long HOST_START_GAP_MS = 60_000L, HOST_START_SETTLED_MS = 10_000L;
    private boolean hostUninstall, hostGameStart;

    @Override protected String defaultMode() { return "rdr-probe"; }
    @Override protected String scope() {
        return mode.startsWith("hub-") ? "Hub self-update from a local fake release; RDR untouched"
                : "rdr-probe".equals(mode) ? "Read-only RDR facts; nothing installed or removed"
                : "rdr-migrate-folder".equals(mode) ? "Read-only saves-folder check (section 14); nothing installed or removed"
                : "Real RDR install flow through the Hub GameJob; user-approved run only";
    }

    @Override protected void run() throws Exception {
        hostUninstall = boolArg("hostUninstall", false);
        hostGameStart = boolArg("hostGameStart", false);
        observe("hostUninstall", hostUninstall);
        observe("hostGameStart", hostGameStart);
        if (hostUninstall) check(!boolArg("prompts", false), "hostUninstall is used only with prompts off");
        // the seams remove or start the real game: every mode that may use them needs the typed confirmation too
        if (hostUninstall || hostGameStart) check(RDR.equals(arg("confirmPackage", "")), "Host passed the typed real-game confirmation for the host stand-ins");
        switch (mode) {
            case "rdr-probe": writeJson(mode + "-facts.json", probe(boolArg("hashSplits", false))); check(true, "Read-only probe written"); break;
            case "rdr-firstinstall": job("first-install"); break;
            case "rdr-migrate": job("migrate"); break;
            case "rdr-keyupdate": job("key-update"); break;
            case "rdr-migrate-finish": finishMigrate(); break;
            case "rdr-migrate-folder": savesFolder(); break;
            case "rdr-resume": resumeActive(); break;
            case "hub-selfupdate": selfUpdate(); break;
            case "hub-selfupdate-check": selfUpdateCheck(); break;
            default: throw new AssertionError("Unknown mode " + mode);
        }
    }

    // ---- facts -----------------------------------------------------------------------------------------------
    private JSONObject probe(boolean hashSplits) throws Exception {
        PackageInfo info = packageInfo(RDR);
        JSONObject facts = apkFacts(info, hashSplits);
        if (info != null) {
            String[] engine = SmokeSupport.zipCrcAndSize(new File(info.applicationInfo.sourceDir), ENGINE);
            facts.put("engine", engine == null ? new JSONObject() : new JSONObject().put("crc32", engine[0]).put("size", Long.parseLong(engine[1])).put("method", Integer.parseInt(engine[2])));
        }
        facts.put("saveExport", hashDir(RDR_DATA + "/save-export"));
        facts.put("configs", shell.runUnbounded("cd " + RDR_DATA + " 2>/dev/null && for f in vr.cfg graphics.cfg; do [ -f \"$f\" ] && sha256sum \"$f\"; done; true", 30_000).output);
        facts.put("classGuess", classGuess(facts));
        return facts;
    }
    /** sha256sum + stat of every regular file directly in dir (save names are [A-Za-z0-9._-]). */
    private JSONObject hashDir(String dir) throws Exception {
        String sums = shell.runUnbounded("[ -d " + dir + " ] && for f in " + dir + "/*; do [ -f \"$f\" ] && sha256sum \"$f\"; done; true", 120_000).output;
        String stats = shell.runUnbounded("[ -d " + dir + " ] && for f in " + dir + "/*; do [ -f \"$f\" ] && stat -c '%n|%s|%Y' \"$f\"; done; true", 30_000).output;
        long oldest = Long.MAX_VALUE, newest = 0;
        for (String line : stats.split("\n")) {
            String[] parts = line.trim().split("\\|");
            if (parts.length == 3 && parts[2].matches("\\d+")) { long t = Long.parseLong(parts[2]) * 1000L; oldest = Math.min(oldest, t); newest = Math.max(newest, t); }
        }
        List<String> hashes = SmokeSupport.hashesOf(sums);
        return new JSONObject().put("dir", dir).put("sha256sum", sums).put("stat", stats).put("hashes", new JSONArray(hashes))
                .put("count", hashes.size()).put("oldestMtimeMs", oldest == Long.MAX_VALUE ? 0 : oldest).put("newestMtimeMs", newest);
    }
    private String classGuess(JSONObject facts) {
        if (!facts.optBoolean("installed")) return "NOT_INSTALLED";
        JSONObject engine = facts.optJSONObject("engine");
        if (facts.optLong("versionCode") != RDR_CODE || engine == null || !ENGINE_CRC.equals(engine.optString("crc32")) || engine.optLong("size") != ENGINE_SIZE
                || !RDR_SPLITS.equals(toList(facts.optJSONArray("splitNames")))) return "UNSUPPORTED";
        boolean marked = facts.optJSONObject("buildJson").length() > 0 || facts.optJSONObject("revisionJson").length() > 0;
        String signer = onlySigner(facts);
        if (STOCK_SIGNER.equals(signer) && !marked) return "STOCK";
        String hubKey = arg("hubKeySha256", "");
        if (!hubKey.isEmpty() && hubKey.equals(signer)) return "HUB_KEY";
        if (facts.optJSONObject("buildJson").length() > 0) return "FOREIGN_MOD_OR_HUB_KEY";
        return "UNSUPPORTED";
    }

    /**
     * Saves without ADB (GAME-BUILD-PACK.md section 14), read-only: the Documents/RDR1VR/saves folder the player chose in
     * the Hub, as GameJobs sees it. The system folder picker needs a person, so this mode never starts a job: it reports
     * whether a usable set is chosen (the host prints the manual picker step when not) and what the mod wrote there.
     */
    private void savesFolder() throws Exception {
        JSONObject folder = org.vrmods.hub.game.SavesFolder.refresh(hub());
        observe("savesFolder", folder);
        observe("endState", folder.optBoolean("valid") ? "FOLDER_READY" : "SAVES_FOLDER");
        String listing = shell.runUnbounded("for d in /sdcard/Documents/RDR1VR/saves /sdcard/Documents/RDR1VR/saves/set-*; do [ -d \"$d\" ] && ls -la \"$d\"; done; true", 30_000).output;
        observe("documentsListing", listing);
        check(true, "Saves folder state read (chosen " + folder.optBoolean("chosen") + ", valid " + folder.optBoolean("valid") + ", saves " + folder.optInt("saves") + ")");
    }

    // ---- flows (a), (b), (c1) --------------------------------------------------------------------------------
    private void job(String flow) throws Exception {
        check(RDR.equals(arg("confirmPackage", "")), "Host passed the typed real-game confirmation for " + RDR);
        boolean promptsOff = !boolArg("prompts", false);
        boolean keyUpdate = "key-update".equals(flow), migrate = "migrate".equals(flow);
        JSONObject before = probe(keyUpdate && boolArg("hashSplits", true));
        writeJson(mode + "-before.json", before);
        check(before.optBoolean("installed"), "RDR is installed before the run");
        String guess = before.optString("classGuess");
        String expectedClass;
        if ("first-install".equals(flow)) {
            expectedClass = "STOCK";
            check("STOCK".equals(guess), "Installed RDR classifies as STOCK (signer a54b28d5, no build.json/revision.json)");
        } else if (migrate) {
            expectedClass = "FOREIGN_MOD";
            check(guess.startsWith("FOREIGN_MOD"), "Installed RDR is a modded build (build.json present, not stock)");
            check(before.getJSONObject("saveExport").optInt("count") > 0, "save-export has files (start the game to the menu once before rdr-migrate)");
        } else {
            expectedClass = "HUB_KEY";
            check(guess.equals("HUB_KEY") || (arg("hubKeySha256", "").isEmpty() && guess.startsWith("FOREIGN_MOD")),
                    "Installed RDR is signed by the Hub key (-e hubKeySha256 from the previous run)");
        }
        installFakeGithub();
        if (promptsOff) { setPromptsOff(); adoptInstallIdentity(); }
        installShellOverride(migrate);
        launchHub();
        File pending = GameSeams.pendingSelfUpdate(hub());
        check(!pending.exists() || System.currentTimeMillis() - pending.lastModified() > 3_600_000L, "No self-update commit younger than 1 h (guard 4)");
        long exportAfter = 0;
        if (migrate) {
            long explicit = longArg("exportAfterMs", -1);
            exportAfter = explicit >= 0 ? explicit : Math.max(0, before.getJSONObject("saveExport").optLong("oldestMtimeMs") - 1000);
            observe("exportAfter", exportAfter);
            observe("exportAfterSource", explicit >= 0 ? "host" : "existing save-export mtimes");
        }
        String runId = GameSeams.newRunId();
        observe("runId", runId);
        JSONObject journal = GameSeams.createdJournal(runId, flow, RDR, expectedClass, onlySigner(before), exportAfter);
        GameSeams.seedJob(hub(), journal);
        check(GameSeams.activeFile(hub()).isFile(), "CREATED journal and active lock seeded");
        GameSeams.resume(hub(), runId);
        String target = migrate ? arg("until", hostGameStart ? "DONE" : "SAVES_RESTORED") : "DONE";
        check("DONE".equals(target) || "SAVES_RESTORED".equals(target), "Target state is SAVES_RESTORED or DONE");
        observe("target", target);
        JSONObject end = awaitJob(runId, target, promptsOff);
        writeJson(mode + "-journal.json", end);
        verifyInstalled(flow, before, end);
    }

    private JSONObject awaitJob(String runId, String target, boolean promptsOff) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + longArg("timeoutMin", 120) * 60_000L;
        JSONArray timeline = new JSONArray();
        report.put("timeline", timeline);
        String last = "", uninstalledFor = "";
        long since = SystemClock.elapsedRealtime(), lastResume = since;
        java.util.Map<String, Integer> hostStarts = new java.util.HashMap<>();
        // the last host game start: its journal key and updatedAt, and when it ended (elapsed)
        String hostStartKey = "";
        long hostStartUpdatedAt = 0, hostStartEnded = 0, lastHostNudge = 0;
        while (true) {
            JSONObject journal = GameSeams.readJournal(hub(), runId);
            if (journal == null) throw new AssertionError("Journal missing for " + runId);
            String state = journal.optString("state"), waiting = journal.optString("waiting"), key = state + "/" + waiting;
            long now = SystemClock.elapsedRealtime();
            if (!key.equals(last)) {
                timeline.put(new JSONObject().put("state", state).put("waiting", waiting).put("ts", System.currentTimeMillis()));
                progress("job " + runId + ": " + key);
                last = key; since = now;
            }
            JSONObject error = journal.optJSONObject("error");
            if (error != null && !error.optString("code").isEmpty())
                throw new AssertionError("Job error " + error.optString("code") + " in " + error.optString("state") + " (state " + state + ")");
            if ("FAILED".equals(state) || "CANCELLED".equals(state)) throw new AssertionError("Job ended " + state);
            if ("CREATED".equals(state) && now - since > 90_000L) {
                // Nothing was done yet (CREATED precedes PREFLIGHT_OK), so remove the seed instead of leaving a lock behind.
                String active = GameSeams.activeFile(hub()).isFile() ? SmokeSupport.readText(GameSeams.activeFile(hub()), 128).trim() : "";
                if (runId.equals(active)) GameSeams.activeFile(hub()).delete();
                File dir = GameSeams.runDir(hub(), runId);
                File[] files = dir.listFiles();
                if (files != null) for (File file : files) file.delete();
                dir.delete();
                throw new AssertionError("GameJobService did not pick up the seeded CREATED journal within 90 s; seed and lock removed");
            }
            if (target.equals(state) || "DONE".equals(state)) {
                if (!"SAVES_RESTORED".equals(target) || "DONE".equals(state) || "GAME_START_IMPORT".equals(waiting)) return journal;
            }
            boolean gameStartWait = "GAME_FIRST_START".equals(waiting) || "GAME_START_IMPORT".equals(waiting);
            // flow (c1) without a host game start: the reinstalled game must create files/rdrvr itself (the player's start)
            if ("GAME_FIRST_START".equals(waiting) && "SAVES_RESTORED".equals(target) && !hostGameStart) return journal;
            if (!waiting.isEmpty()) {
                boolean userConfirm = "USER_CONFIRM".equals(waiting);
                JSONObject op = journal.optJSONObject("op");
                String opTs = op == null ? "" : op.optString("ts");
                if (userConfirm && promptsOff && hostUninstall && op != null && "uninstall".equals(op.optString("kind")) && !opTs.equals(uninstalledFor)) {
                    uninstalledFor = opTs; // once per uninstall request; the job keeps waiting and sees the package gone
                    hostUninstall(state);
                    since = SystemClock.elapsedRealtime();
                    continue;
                }
                int starts = hostStarts.getOrDefault(waiting, 0);
                long updatedAt = journal.optLong("updatedAt");
                if (gameStartWait && hostGameStart && starts < MAX_HOST_STARTS) {
                    // A new wait gets its first start at once (the job saved it after its step finished). Another start for
                    // the same wait only after the Hub re-checked and kept waiting (updatedAt moved), the key stayed for
                    // 10 s and 60 s passed: a start during the Hub's restore could import a half-copied save.
                    boolean sameWait = key.equals(hostStartKey);
                    boolean recheckedSince = updatedAt != hostStartUpdatedAt;
                    boolean allowed = !sameWait || recheckedSince && now - since >= HOST_START_SETTLED_MS && now - hostStartEnded >= HOST_START_GAP_MS;
                    if (allowed) {
                        hostStarts.put(waiting, starts + 1);
                        hostGameStart(runId, state, waiting, sameWait ? "same wait after a re-check (updatedAt " + hostStartUpdatedAt + " -> " + updatedAt + ")" : "new wait " + key);
                        JSONObject after = GameSeams.readJournal(hub(), runId);
                        hostStartKey = key; hostStartUpdatedAt = after == null ? updatedAt : after.optLong("updatedAt");
                        hostStartEnded = SystemClock.elapsedRealtime();
                        since = hostStartEnded; lastResume = since; // hostGameStart nudged the job
                        continue;
                    }
                    if (sameWait && !recheckedSince && now - hostStartEnded >= HOST_START_GAP_MS && now - lastHostNudge >= HOST_START_GAP_MS) {
                        GameSeams.resume(hub(), runId); lastHostNudge = now; // the job has not looked yet: nudge again, never start
                    }
                }
                boolean afterHostUninstall = userConfirm && !uninstalledFor.isEmpty();
                long grace = userConfirm && !promptsOff ? 30 * 60_000L : afterHostUninstall ? 120_000L : userConfirm ? 20_000L
                        : gameStartWait && hostGameStart ? (starts < MAX_HOST_STARTS ? 10 * 60_000L : 3 * 60_000L) : 30_000L;
                if (now - since > grace) throw new AssertionError("Job waits for " + waiting + " in " + state + (userConfirm && promptsOff ? " although prompts are off" : "")
                        + (gameStartWait ? (hostGameStart ? " after " + starts + " host game starts" : " (start the game, or pass -HostGameStart)") : ""));
            }
            if (now - since > 5 * 60_000L && now - lastResume > 5 * 60_000L) { GameSeams.resume(hub(), runId); lastResume = now; } // idempotent nudge
            if (now > deadline) throw new AssertionError("Job did not reach " + target + "; last " + key);
            SystemClock.sleep(1000);
        }
    }

    // ---- host stand-ins for the player (opt-in test seams) -------------------------------------------------------
    /** The user's tap on the system uninstall dialog, replaced by "pm uninstall" through UiAutomation (uid 2000). */
    private void hostUninstall(String state) throws Exception {
        // --user: only the Hub's own Android user, as PackageInstaller.uninstall does (never other users' installs)
        String command = "pm uninstall --user " + userId() + " " + RDR;
        String output = hostCommand(command);
        hostActions().put(new JSONObject().put("action", command).put("state", state).put("output", output.trim()).put("ts", System.currentTimeMillis()));
        progress("host: " + command + " -> " + output.trim());
    }

    /**
     * The player's game start: am start of the launcher activity, wait (90 s) for the condition of this wait, am force-stop,
     * then nudge the job. GAME_FIRST_START: files/ and files/rdrvr owned by the game's app uid. GAME_START_IMPORT: every
     * staged save-import file renamed to .done.
     */
    private void hostGameStart(String runId, String state, String waiting, String reason) throws Exception {
        String component = resolveLauncher();
        int uid = hub().getPackageManager().getApplicationInfo(RDR, 0).uid;
        long started = System.currentTimeMillis(), t0 = SystemClock.elapsedRealtime();
        String start = hostCommand("am start --user " + userId() + " -n " + component);
        boolean met = false;
        String seen = "";
        while (SystemClock.elapsedRealtime() - t0 < 90_000L) {
            SystemClock.sleep(2000);
            seen = "GAME_FIRST_START".equals(waiting) ? owners() : imports();
            met = "GAME_FIRST_START".equals(waiting) ? seen.equals(uid + "|" + uid) : importsDone(seen);
            if (met) break;
        }
        long waited = SystemClock.elapsedRealtime() - t0;
        // Let the kit finish what follows (save-export rewrite, save-files.txt, save-transfer.log, configs via .tmp +
        // rename) before the stop: at least 10 s after the import (5 s after the first-start folders), then until those
        // rdrvr files are unchanged for 6 s, at most 45 s.
        long settled = met ? settle("GAME_START_IMPORT".equals(waiting) ? 10_000L : 5_000L) : 0;
        String stop = hostCommand("am force-stop --user " + userId() + " " + RDR);
        GameSeams.resume(hub(), runId);
        hostActions().put(new JSONObject().put("action", "game start").put("reason", reason).put("state", state).put("waiting", waiting).put("component", component)
                .put("gameUid", uid).put("amStart", start.trim()).put("forceStop", stop.trim()).put("conditionMet", met).put("seen", seen)
                .put("waitedMs", waited).put("settledMs", settled).put("startedAt", started));
        progress("host game start for " + waiting + " (" + reason + "): " + (met ? "condition met" : "condition NOT met") + " after " + waited + " ms, settled " + settled + " ms");
    }
    /** Waits at least minMs, then until the kit's rdrvr files stop changing for 6 s (45 s at most). Returns the time waited. */
    private long settle(long minMs) throws Exception {
        long t0 = SystemClock.elapsedRealtime(), stableSince = t0;
        String last = null;
        while (true) {
            String seen = hostCommand("stat -c %n:%s:%Y " + RDR_DATA + "/save-transfer.log " + RDR_DATA + "/save-files.txt " + RDR_DATA + "/vr.cfg " + RDR_DATA + "/graphics.cfg")
                    + hostCommand("ls -l " + RDR_DATA + "/save-export");
            long t = SystemClock.elapsedRealtime();
            if (!seen.equals(last)) { last = seen; stableSince = t; }
            if (t - t0 >= minMs && t - stableSince >= 6_000L || t - t0 >= 45_000L) return t - t0;
            SystemClock.sleep(1000);
        }
    }
    /** The Hub's (and this instrumentation's) Android user id: the host stand-ins act for this user only. */
    private int userId() { return hub().getApplicationInfo().uid / 100_000; }
    private String resolveLauncher() throws Exception {
        java.util.regex.Pattern component = java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(RDR) + "/[A-Za-z0-9_.]+");
        for (String command : new String[]{"cmd package resolve-activity --brief --user " + userId() + " -a android.intent.action.MAIN -c android.intent.category.LAUNCHER " + RDR,
                "cmd package resolve-activity --brief --user " + userId() + " " + RDR}) {
            String[] lines = hostCommand(command).trim().split("\n");
            String lastLine = lines[lines.length - 1].trim();
            if (component.matcher(lastLine).matches()) { observe("gameLauncher", lastLine); return lastLine; }
        }
        throw new AssertionError("Launcher activity of " + RDR + " not resolved (cmd package resolve-activity --brief)");
    }
    /** "uidOfFiles|uidOfRdrvr" ("-" for a missing folder). */
    // Read through hostCommand (its own UiAutomation call), not the ShellBackend the Hub job is using at the same time.
    // The paths hold no spaces; executeShellCommand splits on whitespace without a shell, so they are not quoted.
    private String owners() throws Exception {
        String files = RDR_DATA.substring(0, RDR_DATA.lastIndexOf('/'));
        StringBuilder out = new StringBuilder();
        for (String dir : new String[]{files, RDR_DATA}) {
            String uid = hostCommand("stat -c %u " + dir).trim();
            if (out.length() > 0) out.append('|');
            out.append(uid.matches("[0-9]+") ? uid : "-");
        }
        return out.toString();
    }
    private String imports() throws Exception {
        String names = hostCommand("ls " + RDR_DATA + "/save-import").trim();
        return names.contains("No such file") ? "" : names.replace("\n", " ");
    }
    private static boolean importsDone(String names) {
        boolean done = false;
        for (String name : names.split("\\s+")) {
            if (name.isEmpty()) continue;
            if (name.toUpperCase(java.util.Locale.ROOT).endsWith(".SAV")) return false; // still staged
            done |= name.endsWith(".done");
        }
        return done;
    }
    private JSONArray hostActions() throws Exception {
        JSONArray actions = report.optJSONArray("hostActions");
        if (actions == null) { actions = new JSONArray(); report.put("hostActions", actions); }
        return actions;
    }

    private void verifyInstalled(String flow, JSONObject before, JSONObject end) throws Exception {
        boolean keyUpdate = "key-update".equals(flow), migrate = "migrate".equals(flow);
        JSONObject after = probe(keyUpdate && boolArg("hashSplits", true));
        writeJson(mode + "-after.json", after);
        String runId = end.getString("runId"), key = end.optString("keySha256");
        JSONObject payload = end.optJSONObject("payload") == null ? new JSONObject() : end.optJSONObject("payload");
        observe("keySha256", key);
        observe("payloadVersion", payload.optString("version"));
        observe("basePath", after.optString("sourceDir"));
        check(after.optBoolean("installed"), "RDR installed after the job");
        check(after.optLong("versionCode") == RDR_CODE, "versionCode stays 63226194");
        check(RDR_SPLITS.equals(toList(after.optJSONArray("splitNames"))), "Split set is data0 data1 game0 game1 game2 game3");
        check(key.matches("[0-9a-f]{64}") && key.equals(onlySigner(after)), "Installed signer == journal keySha256");
        check(GameSeams.HUB.equals(after.optString("installer")), "Installer of record is org.vrmods.hub");
        check(!payload.optString("version").isEmpty() && payload.optString("version").equals(modVersion(after)), "build.json modVersion == payload version");
        String buildId = after.getJSONObject("buildJson").optString("buildId");
        check(buildId.isEmpty() || buildId.equals(payload.optString("buildId")), "build.json buildId == payload buildId");
        JSONObject revision = after.getJSONObject("revisionJson");
        check(revision.length() > 0 && "rdr1".equals(revision.optString("modId")) && revision.optLong("sequence") == payload.optLong("sequence"),
                "assets/vrmods-hub/revision.json carries modId rdr1 and the pack sequence");
        JSONObject engine = after.optJSONObject("engine");
        check(engine != null && ENGINE_CRC.equals(engine.optString("crc32")) && engine.optLong("size") == ENGINE_SIZE && engine.optInt("method") == 0,
                "Engine entry unchanged and STORED (CRC 806ae375)");
        if ("first-install".equals(flow)) {
            check(!STOCK_SIGNER.equals(key), "Stock signer replaced by the Hub key");
            File stockManifest = new File(hub().getFilesDir(), "rdr-stock/com.rockstargames.rdr-63226194/AndroidManifest.xml");
            check(stockManifest.isFile() && SmokeSupport.sha256(stockManifest).equals(before.optString("manifestSha256")), "Stock AndroidManifest.xml kept in rdr-stock (flow a)");
        }
        if (!keyUpdate) {
            String keys = shell.runUnbounded("ls " + DOCS + "/keys/ 2>/dev/null; true", 20_000).output;
            check(keys.contains("hub-key-" + key.substring(0, 8) + ".p12"), "Hub key exported to Documents/VRModsHub/keys");
        }
        if (keyUpdate) {
            check(key.equals(onlySigner(before)), "Key update keeps the held signer");
            check(after.optLong("firstInstallTime") == before.optLong("firstInstallTime"), "firstInstallTime unchanged (update, not reinstall)");
            check(after.optLong("lastUpdateTime") > before.optLong("lastUpdateTime"), "lastUpdateTime advanced");
            if (boolArg("hashSplits", true)) {
                check(splitHashes(after).equals(splitHashes(before)), "Every split APK is byte-identical (inherited)");
                check(!after.optString("baseSha256").equals(before.optString("baseSha256")), "Base APK changed");
            }
        }
        if (migrate) {
            String endState = end.optString("state"), endWaiting = end.optString("waiting");
            boolean done = "DONE".equals(endState), firstStartPending = "GAME_FIRST_START".equals(endWaiting);
            observe("endState", endState);
            observe("endWaiting", endWaiting);
            List<String> exported = toList(before.getJSONObject("saveExport").getJSONArray("hashes"));
            String owners = owners();
            observe("gameFolderOwners", owners);
            int uid = hub().getPackageManager().getApplicationInfo(RDR, 0).uid;
            if (firstStartPending) {
                check(!owners.endsWith("|" + uid), "Job waits GAME_FIRST_START while files/rdrvr is not the game's (the Hub did not create it)");
            } else {
                check(owners.equals(uid + "|" + uid), "files/ and files/rdrvr are owned by the game uid " + uid);
                JSONObject imported = hashDir(RDR_DATA + "/save-import");
                observe("saveImport", imported);
                check(toList(imported.getJSONArray("hashes")).containsAll(exported) && !exported.isEmpty(), "save-import holds every exported save byte-identically (.done after the import start)");
            }
            if (!done) {
                File backup = GameSeams.savesDir(hub(), runId);
                String backupHashes = shell.runUnbounded("cat " + backup.getAbsolutePath() + "/hashes.txt 2>/dev/null; true", 20_000).output;
                observe("backupHashesTxt", backupHashes);
                check(SmokeSupport.hashesOf(backupHashes).containsAll(exported), "Hub backup hashes.txt covers every exported save");
            }
            String docs = shell.runUnbounded("for d in " + DOCS + "/rdr1-saves/*/; do echo \"$d\"; done | tail -n 1", 20_000).output.trim();
            observe("docsCopy", docs);
            String docsHashes = docs.isEmpty() ? "" : shell.runUnbounded("find " + docs + " -type f -exec sha256sum {} \\; 2>/dev/null; true", 60_000).output;
            check(SmokeSupport.hashesOf(docsHashes).containsAll(exported), "Second save copy in Documents/VRModsHub/rdr1-saves matches");
            boolean configsSame = after.optString("configs").equals(before.optString("configs")) || before.optString("configs").trim().isEmpty();
            observe("configsSame", configsSame);
            // the game may rewrite its configs once it ran (host game start); before that they must be the restored bytes
            if (!firstStartPending && !hostGameStart) check(configsSame, "vr.cfg / graphics.cfg restored byte-identically");
            check("GAME_START_IMPORT".equals(endWaiting) || firstStartPending || done, "Job waits for a game start (GAME_FIRST_START / GAME_START_IMPORT) or is DONE");
            if (done) verifyDone(end);
        } else {
            verifyDone(end);
        }
    }

    private void verifyDone(JSONObject end) throws Exception {
        String runId = end.getString("runId");
        check("DONE".equals(end.optString("state")), "Journal reached DONE");
        check(!GameSeams.activeFile(hub()).exists(), "active lock removed at DONE");
        check(!GameSeams.setDir(hub(), runId).exists(), "Output set directory deleted at DONE");
        check(!GameSeams.savesDir(hub(), runId).exists(), "Hub save backup in <ext>/rdr-saves deleted at DONE");
    }

    private void finishMigrate() throws Exception {
        String runId = arg("runId", "");
        if (runId.isEmpty() && GameSeams.activeFile(hub()).isFile()) runId = SmokeSupport.readText(GameSeams.activeFile(hub()), 128).trim();
        check(!runId.isEmpty(), "Run id known (-e runId or the active lock)");
        observe("runId", runId);
        JSONObject journal = GameSeams.readJournal(hub(), runId);
        check(journal != null && "migrate".equals(journal.optString("flow")), "Migrate journal present");
        observe("resumedFrom", journal.optString("state") + "/" + journal.optString("waiting"));
        String log = shell.runUnbounded("tail -n 80 " + RDR_DATA + "/save-transfer.log 2>/dev/null; true", 20_000).output;
        observe("saveTransferLog", log);
        // Resumed from the first-start wait without -HostGameStart: this run restores (after the player's start the folders
        // are the game's), then the job rightly waits GAME_START_IMPORT for a second start. Stop there instead of failing.
        boolean fromFirstStart = "VERIFIED".equals(journal.optString("state")) && "GAME_FIRST_START".equals(journal.optString("waiting"));
        // a start with nothing to import may not log; after the first start the owner check below is the proof instead
        if (!hostGameStart && !fromFirstStart) check(!log.trim().isEmpty(), "save-transfer.log written by the game start");
        installShellOverride(true);
        launchHub();
        String target = fromFirstStart && !hostGameStart ? "SAVES_RESTORED" : "DONE";
        observe("target", target);
        long resumedAt = journal.optLong("updatedAt");
        GameSeams.resume(hub(), runId);
        if (fromFirstStart && !hostGameStart) {
            // awaitJob returns at once on GAME_FIRST_START with this target: first let the Hub re-check (updatedAt moves)
            long t0 = SystemClock.elapsedRealtime();
            while (SystemClock.elapsedRealtime() - t0 < 120_000L) {
                JSONObject current = GameSeams.readJournal(hub(), runId);
                if (current != null && (current.optLong("updatedAt") != resumedAt || !"VERIFIED".equals(current.optString("state")))) break;
                SystemClock.sleep(1000);
            }
        }
        JSONObject end = awaitJob(runId, target, true);
        observe("saveTransferLogAfter", shell.runUnbounded("tail -n 80 " + RDR_DATA + "/save-transfer.log 2>/dev/null; true", 20_000).output);
        writeJson(mode + "-journal.json", end);
        observe("endState", end.optString("state"));
        observe("endWaiting", end.optString("waiting"));
        if (!"DONE".equals(end.optString("state"))) {
            String endWaiting = end.optString("waiting");
            check("GAME_FIRST_START".equals(endWaiting) || "GAME_START_IMPORT".equals(endWaiting),
                    "Job waits for a game start (" + end.optString("state") + "/" + endWaiting + "); start the game once more, then run rdr-migrate-finish again");
            String owners = owners();
            observe("gameFolderOwners", owners);
            if ("GAME_START_IMPORT".equals(endWaiting)) {
                int uid = hub().getPackageManager().getApplicationInfo(RDR, 0).uid;
                check(owners.equals(uid + "|" + uid), "files/ and files/rdrvr are owned by the game uid " + uid + " (made by the game's start)");
            }
            String docs = shell.runUnbounded("ls " + DOCS + "/rdr1-saves/ 2>/dev/null; true", 20_000).output;
            check(!docs.trim().isEmpty(), "Documents save copy is never deleted");
            return;
        }
        verifyDone(end);
        // Only the saves round-trip through save-import (configs are copied back as files; save-files.txt is rewritten).
        List<String> expected = new ArrayList<>();
        JSONArray files = end.getJSONObject("saves").optJSONArray("files");
        for (int i = 0; files != null && i < files.length(); i++)
            if (files.getJSONObject(i).optString("path").startsWith("save-export/")) expected.add(files.getJSONObject(i).optString("sha256"));
        Collections.sort(expected);
        // The first start of the fresh install exports BEFORE it imports, so the proof of that start is save-import/*.done
        // (renamed by the kit only after the save was written). save-export holds the imported saves from the 2nd start on.
        JSONObject imports = hashDir(RDR_DATA + "/save-import");
        observe("saveImportAfter", imports);
        check(!expected.isEmpty() && toList(imports.getJSONArray("hashes")).containsAll(expected), "save-import/*.done hold every backed-up save (imported at the first start)");
        JSONObject export = hashDir(RDR_DATA + "/save-export");
        observe("saveExportAfter", export);
        boolean exportRoundTrip = toList(export.getJSONArray("hashes")).containsAll(expected);
        observe("saveExportRoundTrip", exportRoundTrip);
        // -e requireExport true after a SECOND game start without saving: save-export must equal the pre-migration backup
        if (boolArg("requireExport", false)) check(exportRoundTrip, "save-export after a second start equals the pre-migration backup (round trip)");
        String docs = shell.runUnbounded("ls " + DOCS + "/rdr1-saves/ 2>/dev/null; true", 20_000).output;
        check(!docs.trim().isEmpty(), "Documents save copy is never deleted");
    }

    private void resumeActive() throws Exception {
        String runId = arg("runId", "");
        if (runId.isEmpty() && GameSeams.activeFile(hub()).isFile()) runId = SmokeSupport.readText(GameSeams.activeFile(hub()), 128).trim();
        check(!runId.isEmpty(), "Active job to resume");
        observe("runId", runId);
        boolean promptsOff = !boolArg("prompts", false);
        installFakeGithub();
        if (promptsOff) { setPromptsOff(); adoptInstallIdentity(); }
        installShellOverride(false);
        launchHub();
        JSONObject start = GameSeams.readJournal(hub(), runId);
        observe("resumedFrom", start == null ? "" : start.optString("state") + "/" + start.optString("waiting"));
        GameSeams.resume(hub(), runId);
        JSONObject end = awaitJob(runId, arg("until", "DONE"), promptsOff);
        writeJson(mode + "-journal.json", end);
        check(true, "Resumed to " + end.optString("state"));
    }

    // ---- Hub self-update ---------------------------------------------------------------------------
    private JSONObject selfRow() throws Exception {
        JSONArray mods = engine.snapshot().getJSONArray("mods");
        for (int i = 0; i < mods.length(); i++) {
            JSONObject mod = mods.getJSONObject(i);
            if (mod.optBoolean("self") || GameSeams.HUB.equals(mod.optString("packageName"))) return mod;
        }
        return null;
    }
    private void selfUpdate() throws Exception {
        long expectCode = longArg("expectVersionCode", -1);
        String expectName = arg("expectVersionName", "");
        check(expectCode > 0 && expectName.matches("(0|[1-9][0-9]*)\\.(0|[1-9][0-9]?)\\.(0|[1-9][0-9]?)"), "Expected self-update version passed by the host");
        String[] parts = expectName.split("\\.");
        check(expectCode == Long.parseLong(parts[0]) * 10000 + Long.parseLong(parts[1]) * 100 + Long.parseLong(parts[2]), "versionCode = X*10000 + Y*100 + Z");
        JSONObject own = apkFacts(packageInfo(GameSeams.HUB), false);
        observe("before", own);
        check(own.optLong("versionCode") < expectCode, "Offered Hub is newer than the installed Hub");
        installFakeGithub();
        if (boolArg("adopt", false)) adoptInstallIdentity(); // default: the real silent self-update path, no adopted identity
        check(!GameSeams.activeFile(hub()).exists(), "No RDR job active (the Hub refuses a self-update commit otherwise)");
        launchHub();
        runOnMainSync(() -> engine.refresh());
        SystemClock.sleep(500);
        awaitIdle(180_000);
        JSONObject row = selfRow();
        check(row != null, "Catalog hub object is loaded as the self row");
        observe("selfRowChecked", row);
        check(("v" + expectName).equals(row.optString("latestVersion")), "Fake release tag v" + expectName + " seen through HubEngine.transport");
        String id = row.getString("id");
        if (!row.optBoolean("canInstall")) {
            check(row.optBoolean("canDownload"), "Self update offered for download");
            runOnMainSync(() -> engine.download(id));
            SystemClock.sleep(500);
            awaitIdle(600_000);
            row = selfRow();
        }
        observe("selfRowReady", row);
        check(row.optBoolean("canInstall"), "Self-update APK downloaded and verified");
        check(("VR-Mods-Hub-" + expectName + ".apk").equals(row.optString("assetName")), "Asset VR-Mods-Hub-X.Y.Z.apk selected");
        writeProvisional("commit-requested");
        runOnMainSync(() -> engine.install(id));
        long deadline = SystemClock.elapsedRealtime() + 120_000;
        while (SystemClock.elapsedRealtime() < deadline) {
            JSONObject current = selfRow();
            if (current != null && current.optBoolean("canConfirm")) { observe("promptRequested", true); throw new AssertionError("Self-update asked for user confirmation (D12 expects USER_ACTION_NOT_REQUIRED)"); }
            if (current != null && "error".equals(current.optString("status"))) throw new AssertionError("Self-update failed: " + current.optString("errorKey") + " " + current.optString("messageKey"));
            SystemClock.sleep(500);
        }
        throw new AssertionError("Hub process was not replaced within 120 s after the self-update commit");
    }
    private void selfUpdateCheck() throws Exception {
        long expectCode = longArg("expectVersionCode", -1);
        String expectName = arg("expectVersionName", "");
        JSONObject own = apkFacts(packageInfo(GameSeams.HUB), false);
        observe("after", own);
        check(own.optLong("versionCode") == expectCode, "Hub versionCode is " + expectCode + " after the self-update");
        check(expectName.equals(own.optString("versionName")), "Hub versionName is " + expectName);
        check(arg("hubSignerSha256", HUB_SIGNER).equals(onlySigner(own)), "Hub signer is the pinned release cert (or the expected rotation successor)");
        File pending = GameSeams.pendingSelfUpdate(hub());
        observe("pendingJson", pending.isFile() ? SmokeSupport.readText(pending, 4096) : "");
        observe("pendingJsonAgeMs", pending.isFile() ? System.currentTimeMillis() - pending.lastModified() : -1);
    }

    // ---- helpers ---------------------------------------------------------------------------------------------
    private static List<String> toList(JSONArray array) {
        List<String> list = new ArrayList<>();
        for (int i = 0; array != null && i < array.length(); i++) list.add(array.optString(i));
        return list;
    }
    private static List<String> splitHashes(JSONObject facts) {
        List<String> hashes = new ArrayList<>();
        JSONArray splits = facts.optJSONArray("splits");
        for (int i = 0; splits != null && i < splits.length(); i++) hashes.add(splits.optJSONObject(i).optString("sha256"));
        Collections.sort(hashes);
        return hashes;
    }
}
