package org.vrmods.hub.smoke;

import android.content.Intent;
import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONObject;
import org.vrmods.hub.build.PackagePort;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Cheap device checks before the 8 GB game (design 4.3): the disposable package org.vrmods.hub.fixture shaped like
 * RDR (base + split_data0 + split_game0, keys A stock / B foreign / C Hub; tests/build-install-fixtures.ps1
 * -GameFixtures) goes through the Hub's real PackagePort (multi-APK session, PackageInstaller uninstall,
 * INHERIT_EXISTING base-only update, package-op.json) and the InstrumentationShell save round trip.
 * Requires the Hub built with tools/build.ps1 -FixtureQueryForTests (package visibility of the fixture).
 * Never touches a real game. Host setup steps (install-multiple of the stock/foreign set, force-stop,
 * final uninstall) are done by tests/run-device-smoke.ps1 -GameMode fixture-*.
 *
 * Modes: fixture-shell, fixture-firstinstall, fixture-keyupdate, fixture-migrate, fixture-uninstall-keep-probe,
 *        fixture-resume-start, fixture-resume-check, fixture-game-cleanup.
 */
public final class GameFixtureSmoke extends GameSmokeBase {
    static final String PKG = "org.vrmods.hub.fixture";
    static final List<String> SPLITS = Collections.unmodifiableList(Arrays.asList("data0", "game0"));
    static final String PKG_DATA = "/sdcard/Android/data/org.vrmods.hub.fixture/files/rdrvr";
    static final String HUB_SAVES = "/sdcard/Android/data/org.vrmods.hub/files/rdr-saves";
    static final String DOCS_SAVES = "/sdcard/Documents/VRModsHub/rdr1-saves";
    static final String RUN_MARKER = "fixture.marker";
    private JSONObject fixtures;
    private PackagePort port;
    private boolean promptsOff;

    @Override protected String defaultMode() { return "fixture-shell"; }
    @Override protected String scope() { return "Disposable org.vrmods.hub.fixture game-shaped sets only; real games are never touched"; }

    @Override protected void run() throws Exception {
        try (InputStream in = getContext().getAssets().open("game-fixtures/fixtures.json")) {
            fixtures = new JSONObject(new String(SmokeSupport.readAll(in, 1024 * 1024), StandardCharsets.UTF_8));
        }
        check(PKG.equals(fixtures.optString("packageName")), "Game fixture description loaded (" + PKG + ")");
        if ("fixture-shell".equals(mode)) { shellContract(); return; }
        if ("fixture-game-cleanup".equals(mode)) { cleanup(); return; }
        promptsOff = !boolArg("prompts", false);
        if (promptsOff) { setPromptsOff(); adoptInstallIdentity(); }
        launchHub();
        port = GameSeams.packagePort(engine);
        check(!GameSeams.activeFile(hub()).exists(), "No real RDR job is active (fixture runs never take the lock)");
        switch (mode) {
            case "fixture-firstinstall": firstInstall(); break;
            case "fixture-keyupdate": keyUpdate(); break;
            case "fixture-migrate": migrate(); break;
            case "fixture-uninstall-keep-probe": uninstallKeepProbe(); break;
            case "fixture-resume-start": resumeStart(); break;
            case "fixture-resume-check": resumeCheck(); break;
            default: throw new AssertionError("Unknown mode " + mode);
        }
    }

    // ---- ShellBackend contract (section 10) ------------------------------------------------------------------
    private void shellContract() throws Exception {
        check("instrumentation".equals(shell.name()), "ShellBackend.name() == instrumentation");
        check(shell.available(), "Probe succeeds as uid 2000 without any prompt");
        check(shell.run("id -u").output.trim().equals("2000"), "Commands run as uid 2000 (shell)");
        check(shell.run("true").exitCode == 0 && shell.run("false").exitCode == 1, "Exit codes recovered through __VRMODS_RC");
        check(shell.run("exit 7").exitCode == 7, "Non-zero exit code preserved");
        check("hello\n".equals(shell.run("echo hello").output), "Marker line removed from output");
        InstrumentationShell.Result missing = shell.run("ls /nonexistent-vrmods-path");
        check(missing.exitCode != 0 && missing.output.toLowerCase(java.util.Locale.ROOT).contains("no such file"), "stderr is merged into the output");
        boolean tooLarge = false;
        try { shell.run("yes 0123456789abcdef | head -c 70000"); } catch (java.io.IOException expected) { tooLarge = true; }
        check(tooLarge, "Output over 64 KiB is an IOException, not a truncation");
        boolean tooSlow = false;
        long started = SystemClock.elapsedRealtime();
        try { shell.run("sleep 12"); } catch (java.io.IOException expected) { tooSlow = true; }
        check(tooSlow && SystemClock.elapsedRealtime() - started < 11_500, "Commands over 10 s fail with IOException");
        String runId = GameSeams.newRunId();
        String root = HUB_SAVES + "/" + runId;
        File own = new File(new File(hub().getExternalFilesDir(null), "rdr-saves"), runId);
        try {
            check(own.mkdirs(), "Hub external rdr-saves/<runId> created by the Hub");
            byte[] payload = new byte[4096 + 17];
            new java.security.SecureRandom().nextBytes(payload);
            try (FileOutputStream out = new FileOutputStream(new File(own, "SRC__PROFILE.SAV"))) { out.write(payload); }
            check(shell.run("mkdir -p '" + root + "/copy'").exitCode == 0, "mkdir -p in an allowed root");
            check(shell.run("cp -p '" + root + "/SRC__PROFILE.SAV' '" + root + "/copy/SRC__PROFILE.SAV'").exitCode == 0, "cp -p of one file");
            InstrumentationShell.Result sum = shell.run("sha256sum '" + root + "/copy/SRC__PROFILE.SAV'");
            check(sum.exitCode == 0 && sum.output.startsWith(SmokeSupport.sha256(payload)), "sha256sum of the copy equals the source bytes");
            InstrumentationShell.Result stat = shell.run("stat -c '%n|%s|%Y' '" + root + "/copy/SRC__PROFILE.SAV'");
            check(stat.exitCode == 0 && stat.output.contains("|" + payload.length + "|"), "stat -c '%n|%s|%Y' gives name|size|mtime");
            check(shell.run("ls -la '" + root + "/copy'").output.contains("SRC__PROFILE.SAV"), "ls -la lists the copy");
            File readBack = new File(own, "copy/SRC__PROFILE.SAV");
            check(readBack.isFile() && SmokeSupport.sha256(readBack).equals(SmokeSupport.sha256(payload)), "Shell-written file is readable by the Hub app");
        } finally {
            InstrumentationShell.Result removed = shell.run("rm -rf '" + root + "'");
            check(removed.exitCode == 0 && !own.exists(), "rm -rf of the Hub's own rdr-saves/<runId>");
        }
    }

    // ---- flow (a) on the fixture -----------------------------------------------------------------------------
    private void firstInstall() throws Exception {
        JSONObject before = facts();
        check(signerOf("A").equals(onlySigner(before)) && SPLITS.equals(splitNames(before)) && before.getJSONObject("buildJson").length() == 0,
                "Stock fixture set installed by the host (key A, data0 + game0, no build.json)");
        launchFixture("seedSaves");
        String oldMarker = marker();
        String runId = newRun();
        List<PackagePort.Apk> apks = stage("hub-v1", runId, false);
        uninstall(runId);
        JSONObject op = install(runId, apks, false);
        check(op.optInt("status") == 0, "Multi-APK session (base + 2 splits) installed: " + op.optString("message"));
        JSONObject after = facts();
        verifySet(after, "hub-v1", "C");
        launchFixture(null);
        check(!oldMarker.equals(marker()), "Private data was removed by the uninstall (expected for flow a)");
        observe("after", after);
        finishRun(runId);
    }

    // ---- flow (b) on the fixture -----------------------------------------------------------------------------
    private void keyUpdate() throws Exception {
        JSONObject before = facts();
        check(signerOf("C").equals(onlySigner(before)), "Hub-key fixture installed (key C)");
        launchFixture(null);
        String marker = marker();
        String runId = newRun();
        List<PackagePort.Apk> apks = stage("hub-v2", runId, true);
        check(apks.size() == 1 && "base".equals(apks.get(0).split), "Key update stages the base only");
        JSONObject op = install(runId, apks, true);
        check(op.optInt("status") == 0, "INHERIT_EXISTING base-only session installed: " + op.optString("message"));
        JSONObject after = facts();
        verifySet(after, "hub-v2", "C");
        check(after.optLong("firstInstallTime") == before.optLong("firstInstallTime"), "firstInstallTime unchanged");
        check(after.optLong("lastUpdateTime") > before.optLong("lastUpdateTime"), "lastUpdateTime advanced");
        check(splitHashes(after).equals(splitHashes(before)), "Split APKs inherited byte-identically");
        launchFixture(null);
        check(marker.equals(marker()), "Private data kept by the same-key update");
        finishRun(runId);
    }

    // ---- flow (c1) on the fixture, saves through InstrumentationShell ----------------------------------------
    private void migrate() throws Exception {
        JSONObject before = facts();
        check(signerOf("B").equals(onlySigner(before)) && before.getJSONObject("buildJson").length() > 0, "Foreign-mod fixture installed by the host (key B, build.json)");
        launchFixture("seedSaves");
        String runId = newRun();
        String exportDir = PKG_DATA + "/save-export", backup = HUB_SAVES + "/" + runId, docs = DOCS_SAVES + "/fixture-" + runId;
        List<String> names = listFiles(exportDir);
        check(!names.isEmpty(), "Fixture exported saves to rdrvr/save-export");
        List<String> exported = new ArrayList<>();
        try {
            for (String target : new String[]{backup + "/save-export", docs + "/save-export"}) {
                check(shell.run("mkdir -p '" + target + "'").exitCode == 0, "mkdir -p " + target);
                for (String name : names) {
                    check(shell.run("cp -p '" + exportDir + "/" + name + "' '" + target + "/" + name + "'").exitCode == 0, "cp -p " + name);
                }
            }
            check(shell.run("cp -p '" + PKG_DATA + "/vr.cfg' '" + backup + "/vr.cfg'").exitCode == 0, "Config backed up");
            for (String name : names) exported.add(fileHash(exportDir + "/" + name));
            Collections.sort(exported);
            List<String> backed = new ArrayList<>(), docsCopy = new ArrayList<>();
            for (String name : names) { backed.add(fileHash(backup + "/save-export/" + name)); docsCopy.add(fileHash(docs + "/save-export/" + name)); }
            Collections.sort(backed); Collections.sort(docsCopy);
            check(exported.equals(backed) && exported.equals(docsCopy), "Both save copies match the export hashes");
            observe("exportHashes", new JSONArray(exported));
            List<PackagePort.Apk> apks = stage("hub-v1", runId, false);
            uninstall(runId);
            check(shell.run("ls '" + exportDir + "'").exitCode != 0, "Uninstall removed the package's Android/data (why the backup exists)");
            JSONObject op = install(runId, apks, false);
            check(op.optInt("status") == 0, "Hub-key set installed after the foreign uninstall: " + op.optString("message"));
            verifySet(facts(), "hub-v1", "C");
            String importDir = PKG_DATA + "/save-import";
            check(shell.run("mkdir -p '" + importDir + "'").exitCode == 0, "save-import created by shell after reinstall");
            for (String name : names) check(shell.run("cp -p '" + backup + "/save-export/" + name + "' '" + importDir + "/" + name + "'").exitCode == 0, "restore " + name);
            check(shell.run("cp -p '" + backup + "/vr.cfg' '" + PKG_DATA + "/vr.cfg'").exitCode == 0, "Config restored");
            List<String> restored = new ArrayList<>();
            for (String name : names) restored.add(fileHash(importDir + "/" + name));
            Collections.sort(restored);
            check(exported.equals(restored), "save-import hashes equal the export");
            observe("importHashes", new JSONArray(restored));
            shell.run("rm -f '" + PKG_DATA + "/import-check.txt'");
            launchFixture("verifyImport");
            String checkText = "";
            long deadline = SystemClock.elapsedRealtime() + 15_000;
            while (SystemClock.elapsedRealtime() < deadline && !checkText.contains("count ")) {
                SystemClock.sleep(300);
                checkText = shell.run("cat '" + PKG_DATA + "/import-check.txt' 2>/dev/null; true").output;
            }
            observe("appImportCheck", checkText);
            check(SmokeSupport.hashesOf(checkText).equals(exported), "The reinstalled app itself can read every shell-restored save");
        } finally {
            shell.run("rm -rf '" + backup + "'");
            shell.runUnbounded("rm -rf '" + docs + "'", 20_000); // fixture-only Documents copy; real runs never delete <docs>
        }
        finishRun(runId);
    }

    // ---- pm uninstall -k then a different signer (expected to fail) --------------------------
    private void uninstallKeepProbe() throws Exception {
        JSONObject before = facts();
        check(signerOf("C").equals(onlySigner(before)), "Hub-key fixture installed (key C)");
        String runId = newRun();
        InstrumentationShell.Result keep = shell.runUnbounded("pm uninstall -k " + PKG, 60_000);
        observe("uninstallKeep", keep.output.trim());
        observe("pmPathAfterKeep", new JSONArray(pmPath(PKG)));
        JSONObject foreign = install(runId, stage("foreign-v1", runId, false), false);
        observe("differentSignerAfterKeep", foreign);
        observe("differentSignerAfterKeepInstalled", foreign.optInt("status") == 0);
        String restoreRun = newRun();
        JSONObject same = install(restoreRun, stage("hub-v1", restoreRun, false), false);
        observe("sameSignerAfterKeep", same);
        check(true, "Probe recorded (status " + foreign.optInt("status") + " for key B, " + same.optInt("status") + " for key C)");
        finishRun(runId);
        finishRun(restoreRun);
    }

    // ---- resume after the Hub process dies (host force-stops between the two modes) --------------------------
    private void resumeStart() throws Exception {
        check(signerOf("C").equals(onlySigner(facts())), "Hub-key fixture installed (key C)");
        String runId = newRun();
        List<PackagePort.Apk> apks = stage("hub-v2", runId, true);
        long since = System.currentTimeMillis();
        int session = port.install(runId, PKG, apks, true);
        observe("runId", runId);
        observe("sessionId", session);
        observe("committedAt", since);
        check(session >= 0, "Session committed; the host force-stops org.vrmods.hub next");
    }
    private void resumeCheck() throws Exception {
        String runId = arg("runId", "");
        check(!runId.isEmpty(), "Run id from fixture-resume-start");
        File op = GameSeams.packageOpFile(hub(), runId);
        observe("packageOpPresent", op.isFile());
        observe("packageOp", op.isFile() ? new JSONObject(SmokeSupport.readText(op, 64 * 1024)) : new JSONObject());
        long deadline = SystemClock.elapsedRealtime() + 60_000;
        JSONObject after = facts();
        while (!"0.3.1-hubtest".equals(modVersion(after)) && SystemClock.elapsedRealtime() < deadline) { SystemClock.sleep(1000); after = facts(); }
        check("0.3.1-hubtest".equals(modVersion(after)) && signerOf("C").equals(onlySigner(after)), "Committed session completed although the Hub process was killed");
        finishRun(runId);
    }

    // ---- cleanup ---------------------------------------------------------------------------------------------
    private void cleanup() throws Exception {
        File jobs = GameSeams.jobsDir(hub());
        File[] runs = jobs.listFiles();
        int removed = 0;
        if (runs != null) for (File run : runs) if (new File(run, RUN_MARKER).isFile()) {
            String runId = run.getName();
            delete(GameSeams.setDir(hub(), runId));
            shell.run("rm -rf '" + HUB_SAVES + "/" + runId + "'");
            delete(run);
            removed++;
        }
        shell.runUnbounded("rm -rf " + DOCS_SAVES + "/fixture-*", 20_000);
        observe("removedFixtureRuns", removed);
        JSONObject facts = facts();
        String signer = onlySigner(facts);
        boolean owned = facts.optBoolean("installed") && (signer.equals(signerOf("A")) || signer.equals(signerOf("B")) || signer.equals(signerOf("C")));
        observe("installedSigner", signer);
        observe("uninstallOwnedGameFixture", owned);
        check(true, "Fixture runs cleaned; installed fixture " + (owned ? "is game-fixture owned (host uninstalls it)" : facts.optBoolean("installed") ? "is not a game fixture (left alone)" : "absent"));
    }

    // ---- helpers ---------------------------------------------------------------------------------------------
    private String signerOf(String key) throws Exception { return fixtures.getJSONObject("signers").getString(key); }
    private JSONObject facts() throws Exception {
        List<String> paths = pmPath(PKG);
        JSONObject facts = apkFacts(packageInfo(PKG), true);
        if (!paths.isEmpty() && !facts.optBoolean("installed"))
            throw new AssertionError("Hub cannot see " + PKG + ": install the Hub built with tools/build.ps1 -FixtureQueryForTests");
        return facts.put("pmPath", new JSONArray(paths));
    }
    private String newRun() throws Exception {
        String runId = GameSeams.newRunId();
        File dir = GameSeams.runDir(hub(), runId);
        check(dir.mkdirs(), "Run directory rdr-jobs/" + runId);
        try (FileOutputStream out = new FileOutputStream(new File(dir, RUN_MARKER))) { out.write(mode.getBytes(StandardCharsets.US_ASCII)); }
        observe("runId", runId);
        return runId;
    }
    private void finishRun(String runId) {
        delete(GameSeams.setDir(hub(), runId));
        // rdr-jobs/<runId> stays until fixture-game-cleanup so package-op.json can be inspected
    }
    private List<PackagePort.Apk> stage(String set, String runId, boolean baseOnly) throws Exception {
        JSONArray apks = fixtures.getJSONObject("sets").getJSONObject(set).getJSONArray("apks");
        List<PackagePort.Apk> result = new ArrayList<>();
        File dir = GameSeams.setDir(hub(), runId);
        for (int i = 0; i < apks.length(); i++) {
            JSONObject apk = apks.getJSONObject(i);
            if (baseOnly && !"base".equals(apk.getString("split"))) continue;
            File file = copyAsset("game-fixtures/" + set + "/" + apk.getString("file"), new File(dir, apk.getString("file")));
            check(SmokeSupport.sha256(file).equals(apk.getString("sha256")), "Staged " + set + "/" + apk.getString("file") + " matches fixtures.json");
            result.add(new PackagePort.Apk(apk.getString("split"), file));
        }
        return result;
    }
    private void uninstall(String runId) throws Exception {
        long since = System.currentTimeMillis();
        port.uninstall(runId, PKG);
        JSONObject op = awaitPackageOp(runId, "uninstall", -1, since, 120_000, !promptsOff);
        check(op.optInt("status") == 0, "PackagePort.uninstall confirmed through package-op.json: " + op.optString("message"));
        check(pmPath(PKG).isEmpty(), "Fixture package absent after uninstall");
    }
    private JSONObject install(String runId, List<PackagePort.Apk> apks, boolean inherit) throws Exception {
        long since = System.currentTimeMillis();
        int session = port.install(runId, PKG, apks, inherit);
        observe("lastSessionId", session);
        return awaitPackageOp(runId, "install", session, since, 180_000, !promptsOff);
    }
    private void verifySet(JSONObject after, String set, String key) throws Exception {
        JSONObject expected = fixtures.getJSONObject("sets").getJSONObject(set);
        check(after.optBoolean("installed"), set + " installed");
        check(signerOf(key).equals(onlySigner(after)), set + " signer is key " + key);
        check(SPLITS.equals(splitNames(after)), set + " split set is data0 + game0");
        check(GameSeams.HUB.equals(after.optString("installer")), "Installer of record is org.vrmods.hub");
        check(expected.getString("modVersion").equals(modVersion(after)), "build.json modVersion " + expected.getString("modVersion"));
        JSONArray apks = expected.getJSONArray("apks");
        for (int i = 0; i < apks.length(); i++) {
            JSONObject apk = apks.getJSONObject(i);
            if ("base".equals(apk.getString("split"))) check(apk.getString("sha256").equals(after.optString("baseSha256")), "Installed base.apk is byte-identical to the staged one");
            else check(splitHashes(after).contains(apk.getString("sha256")), "Installed split_" + apk.getString("split") + " is byte-identical");
        }
    }
    private void launchFixture(String flag) {
        Intent intent = new Intent().setClassName(PKG, PKG + ".FixtureActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        if (flag != null) intent.putExtra(flag, true);
        runOnMainSync(() -> hub().startActivity(intent));
        SystemClock.sleep(1200);
    }
    private String marker() throws Exception {
        String xml = shell.runUnbounded("run-as " + PKG + " cat shared_prefs/fixture.xml", 20_000).output;
        Matcher value = Pattern.compile("<string name=\"marker\">([^<]+)</string>").matcher(xml);
        if (!value.find()) throw new AssertionError("Fixture data marker missing");
        return value.group(1);
    }
    private List<String> listFiles(String dir) throws Exception {
        InstrumentationShell.Result result = shell.run("ls '" + dir + "'");
        List<String> names = new ArrayList<>();
        if (result.exitCode != 0) return names;
        for (String line : result.output.split("\n")) if (line.trim().matches("[A-Za-z0-9._-]+")) names.add(line.trim());
        Collections.sort(names);
        return names;
    }
    private String fileHash(String path) throws Exception {
        InstrumentationShell.Result result = shell.run("sha256sum '" + path + "'");
        if (result.exitCode != 0 || result.output.length() < 64) throw new AssertionError("sha256sum failed for " + path);
        return result.output.substring(0, 64);
    }
    private static List<String> splitNames(JSONObject facts) {
        List<String> list = new ArrayList<>();
        JSONArray names = facts.optJSONArray("splitNames");
        for (int i = 0; names != null && i < names.length(); i++) list.add(names.optString(i));
        return list;
    }
    private static List<String> splitHashes(JSONObject facts) {
        List<String> hashes = new ArrayList<>();
        JSONArray splits = facts.optJSONArray("splits");
        for (int i = 0; splits != null && i < splits.length(); i++) hashes.add(splits.optJSONObject(i).optString("sha256"));
        Collections.sort(hashes);
        return hashes;
    }
    private static void delete(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) delete(child);
        file.delete();
    }
}
