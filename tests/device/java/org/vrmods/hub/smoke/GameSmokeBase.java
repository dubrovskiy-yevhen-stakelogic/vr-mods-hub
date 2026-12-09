package org.vrmods.hub.smoke;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.InstallSourceInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONObject;
import org.vrmods.hub.core.HubEngine;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Shared lifecycle for the game-build instrumentations. Each run writes
 * /sdcard/Android/data/org.vrmods.hub/files/smoke/&lt;mode&gt;.json (pulled by tests/run-device-smoke.ps1).
 * Shell permission identity (INSTALL_PACKAGES, DELETE_PACKAGES) is adopted only when a mode asks for it and
 * is always dropped in finally. Seams are restored in finally as well.
 */
abstract class GameSmokeBase extends Instrumentation {
    static final String INSTALL_PACKAGES = "android.permission.INSTALL_PACKAGES";
    static final String DELETE_PACKAGES = "android.permission.DELETE_PACKAGES";
    protected final JSONObject report = new JSONObject();
    protected final JSONArray checks = new JSONArray();
    protected Bundle args;
    protected String mode;
    protected File smokeDir;
    protected UiAutomation automation;
    protected InstrumentationShell shell;
    protected HubEngine engine;
    protected FakeGithubTransport transport;
    private boolean adopted;
    private Object previousTransport;
    private boolean transportInstalled;
    private Integer previousUserAction;
    private Object[] shellInstalled;
    protected volatile Activity activity;

    @Override public void callActivityOnCreate(Activity created, Bundle state) {
        super.callActivityOnCreate(created, state);
        if ("org.vrmods.hub.MainActivity".equals(created.getClass().getName())) activity = created;
    }
    @Override public void onCreate(Bundle arguments) { super.onCreate(arguments); args = arguments == null ? new Bundle() : arguments; start(); }

    @Override public void onStart() {
        super.onStart();
        mode = args.getString("mode", defaultMode());
        boolean passed = false;
        try {
            smokeDir = new File(hub().getExternalFilesDir(null), "smoke");
            smokeDir.mkdirs();
            new File(smokeDir, mode + ".json").delete();
            report.put("mode", mode).put("startedAt", System.currentTimeMillis()).put("sdk", android.os.Build.VERSION.SDK_INT)
                    .put("model", android.os.Build.MODEL).put("scope", scope());
            automation = getUiAutomation();
            shell = new InstrumentationShell(automation);
            run();
            passed = true;
        } catch (Throwable error) {
            try { report.put("failure", String.valueOf(error)); } catch (Exception ignored) { }
        } finally {
            if (adopted) { try { automation.dropShellPermissionIdentity(); } catch (Throwable ignored) { } }
            GameSeams.restoreShell(shellInstalled);
            if (transportInstalled) GameSeams.restoreTransport(previousTransport);
            if (previousUserAction != null) { try { GameSeams.setUserActionRequirement(previousUserAction); } catch (Throwable ignored) { } }
            try {
                if (transport != null) report.put("fakeGithubRequests", new JSONObject(transport.requests()));
                if (shell != null) report.put("shellCommands", shell.commandCount());
                report.put("passed", passed).put("checks", checks).put("finishedAt", System.currentTimeMillis());
                writeJson(mode + ".json", report);
            } catch (Exception ignored) { }
            if (shell != null) shell.close();
            Bundle result = new Bundle();
            result.putString("passed", Boolean.toString(passed));
            result.putString("checks", Integer.toString(checks.length()));
            if (!passed) result.putString("failure", report.optString("failure"));
            finish(passed ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
        }
    }

    protected abstract String defaultMode();
    protected abstract String scope();
    protected abstract void run() throws Exception;

    // ---- arguments -----------------------------------------------------------------------------------------
    protected String arg(String name, String fallback) { String value = args.getString(name); return value == null || value.isEmpty() ? fallback : value; }
    protected long longArg(String name, long fallback) { String value = args.getString(name); return value == null || value.isEmpty() ? fallback : Long.parseLong(value); }
    protected boolean boolArg(String name, boolean fallback) { String value = args.getString(name); return value == null || value.isEmpty() ? fallback : Boolean.parseBoolean(value); }

    // ---- reporting -----------------------------------------------------------------------------------------
    protected Context hub() { return getTargetContext(); }
    protected void check(boolean value, String description) throws Exception {
        checks.put(new JSONObject().put("passed", value).put("description", description));
        if (!value) throw new AssertionError(description);
    }
    protected void observe(String key, Object value) throws Exception { report.put(key, value == null ? JSONObject.NULL : value); }
    protected void progress(String text) { Bundle status = new Bundle(); status.putString("stage", text); sendStatus(1, status); }
    protected void writeJson(String name, JSONObject json) throws Exception {
        try (FileOutputStream out = new FileOutputStream(new File(smokeDir, name))) { out.write(json.toString(2).getBytes(StandardCharsets.UTF_8)); out.getFD().sync(); }
    }
    /** Writes the report now (passed=provisional) for modes whose process may be replaced before finish(). */
    protected void writeProvisional(String stage) throws Exception {
        JSONObject copy = new JSONObject(report.toString()).put("checks", new JSONArray(checks.toString())).put("passed", true)
                .put("provisional", true).put("stage", stage).put("finishedAt", System.currentTimeMillis());
        writeJson(mode + ".json", copy);
    }

    // ---- seams ---------------------------------------------------------------------------------------------
    /** Shell identity for prompt-free install/uninstall (CTS pattern). Never used by the real-flow variants. */
    protected void adoptInstallIdentity() throws Exception {
        automation.adoptShellPermissionIdentity(INSTALL_PACKAGES, DELETE_PACKAGES);
        adopted = true;
        check(hub().checkSelfPermission(INSTALL_PACKAGES) == PackageManager.PERMISSION_GRANTED, "Adopted shell identity grants INSTALL_PACKAGES for this run only");
    }
    protected void setPromptsOff() throws Exception {
        previousUserAction = GameSeams.setUserActionRequirement(GameSeams.USER_ACTION_UNSPECIFIED);
        observe("userActionRequirement", GameSeams.USER_ACTION_UNSPECIFIED);
    }
    protected void installFakeGithub() throws Exception {
        int port = (int) longArg("fakeGithubPort", 18443);
        try (InputStream pem = getContext().getAssets().open("fake-github-cert.pem")) { transport = new FakeGithubTransport(port, pem); }
        previousTransport = GameSeams.installTransport(transport);
        transportInstalled = true;
        observe("fakeGithub", "https://127.0.0.1:" + port);
    }
    protected boolean installShellOverride(boolean required) throws Exception {
        shellInstalled = GameSeams.installShell(shell);
        observe("shellOverride", shellInstalled == null ? "none" : String.valueOf(shellInstalled[0]));
        if (required && shellInstalled == null) throw new AssertionError("Seam missing: no static ShellBackend override in org.vrmods.hub.game");
        return shellInstalled != null;
    }
    /**
     * One host stand-in command through {@link UiAutomation#executeShellCommand} (uid 2000), output read to EOF. Only the
     * opt-in seams use it (GameSmoke hostUninstall / hostGameStart); the Hub's own commands go through ShellBackend.
     */
    protected String hostCommand(String command) throws Exception {
        if (command.indexOf('\n') >= 0 || command.indexOf('\'') >= 0 || command.indexOf(';') >= 0) throw new AssertionError("host command must be one plain command");
        android.os.ParcelFileDescriptor pfd = automation.executeShellCommand(command);
        try (InputStream in = new android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) != -1) { if (out.size() < 64 * 1024) out.write(buffer, 0, count); }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }
    protected void launchHub() {
        Intent launch = hub().getPackageManager().getLaunchIntentForPackage(GameSeams.HUB);
        runOnMainSync(() -> hub().startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
        SystemClock.sleep(800);
        engine = HubEngine.get(hub());
    }
    protected void awaitIdle(long timeoutMs) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (engine.snapshot().optBoolean("busy")) {
            if (SystemClock.elapsedRealtime() > deadline) throw new AssertionError("Hub stayed busy for " + timeoutMs + " ms");
            SystemClock.sleep(200);
        }
    }

    // ---- package facts -------------------------------------------------------------------------------------
    protected PackageInfo packageInfo(String packageName) {
        try { return hub().getPackageManager().getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES); }
        catch (PackageManager.NameNotFoundException absent) { return null; }
    }
    protected String installer(String packageName) {
        try { InstallSourceInfo source = hub().getPackageManager().getInstallSourceInfo(packageName); return String.valueOf(source.getInstallingPackageName()); }
        catch (Exception unknown) { return "unknown:" + unknown.getClass().getSimpleName(); }
    }
    /** `pm path` as uid 2000 (sees every package regardless of the Hub's package visibility). */
    protected List<String> pmPath(String packageName) throws Exception {
        InstrumentationShell.Result result = shell.runUnbounded("pm path " + packageName, 20_000);
        List<String> paths = new ArrayList<>();
        for (String line : result.output.split("\n")) if (line.startsWith("package:")) paths.add(line.substring(8).trim());
        Collections.sort(paths);
        return paths;
    }
    protected String dumpsys(String packageName) throws Exception { return shell.runUnbounded("dumpsys package " + packageName, 30_000).output; }
    protected JSONObject apkFacts(PackageInfo info, boolean hashSplits) throws Exception {
        JSONObject facts = new JSONObject();
        if (info == null) return facts.put("installed", false);
        facts.put("installed", true).put("versionCode", info.getLongVersionCode()).put("versionName", String.valueOf(info.versionName))
                .put("firstInstallTime", info.firstInstallTime).put("lastUpdateTime", info.lastUpdateTime)
                .put("signers", new JSONArray(SmokeSupport.signers(info))).put("installer", installer(info.packageName))
                .put("splitNames", new JSONArray(SmokeSupport.sorted(info.splitNames)))
                .put("sourceDir", info.applicationInfo.sourceDir);
        File base = new File(info.applicationInfo.sourceDir);
        facts.put("buildJson", jsonOrEmpty(SmokeSupport.zipText(base, "assets/rdrvr/build.json")));
        facts.put("revisionJson", jsonOrEmpty(SmokeSupport.zipText(base, "assets/vrmods-hub/revision.json")));
        byte[] manifest = SmokeSupport.zipEntry(base, "AndroidManifest.xml", 1024 * 1024);
        facts.put("manifestSha256", manifest == null ? "" : SmokeSupport.sha256(manifest));
        JSONArray splits = new JSONArray();
        String[] splitDirs = info.applicationInfo.splitSourceDirs;
        if (splitDirs != null) for (String path : splitDirs) {
            File file = new File(path);
            JSONObject split = new JSONObject().put("path", path).put("size", file.length());
            if (hashSplits) split.put("sha256", SmokeSupport.sha256(file));
            splits.put(split);
        }
        facts.put("splits", splits);
        if (hashSplits) facts.put("baseSha256", SmokeSupport.sha256(base));
        return facts;
    }
    private static JSONObject jsonOrEmpty(String text) throws Exception {
        if (text == null) return new JSONObject();
        try { return new JSONObject(text); } catch (Exception invalid) { return new JSONObject().put("unparsed", text.length()); }
    }
    protected static String modVersion(JSONObject facts) { return facts.optJSONObject("buildJson") == null ? "" : facts.optJSONObject("buildJson").optString("modVersion"); }
    protected static String onlySigner(JSONObject facts) {
        JSONArray signers = facts.optJSONArray("signers");
        return signers != null && signers.length() == 1 ? signers.optString(0) : "";
    }

    // ---- package-op.json (9.4) -----------------------------------------------------------------------------
    /** Waits for the InstallResultReceiver record of this run; status -1 (pending user action) keeps waiting when allowed. */
    protected JSONObject awaitPackageOp(String runId, String kind, int sessionId, long since, long timeoutMs, boolean allowUserAction) throws Exception {
        File file = GameSeams.packageOpFile(hub(), runId);
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        JSONObject last = null;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (file.isFile()) {
                try {
                    JSONObject op = new JSONObject(SmokeSupport.readText(file, 64 * 1024));
                    boolean ours = kind.equals(op.optString("kind")) && op.optLong("ts") >= since && (sessionId < 0 || op.optInt("sessionId", -2) == sessionId);
                    if (ours) {
                        last = op;
                        if (op.optInt("status", -99) != -1) return op;
                        if (!allowUserAction) throw new AssertionError("Unexpected confirmation prompt (status -1) for " + kind);
                    }
                } catch (org.json.JSONException partial) { /* written atomically; retry */ }
            }
            SystemClock.sleep(500);
        }
        throw new AssertionError("No final package-op.json for " + kind + " within " + timeoutMs + " ms; last=" + last);
    }
    protected File copyAsset(String asset, File destination) throws Exception {
        destination.getParentFile().mkdirs();
        try (InputStream in = getContext().getAssets().open(asset); FileOutputStream out = new FileOutputStream(destination)) {
            byte[] buffer = new byte[65536];
            int count;
            while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
            out.getFD().sync();
        }
        return destination;
    }
}
