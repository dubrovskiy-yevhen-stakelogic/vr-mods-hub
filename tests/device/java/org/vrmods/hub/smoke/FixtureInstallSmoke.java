package org.vrmods.hub.smoke;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.SparseArray;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import org.json.JSONArray;
import org.json.JSONObject;
import org.vrmods.hub.core.HubEngine;
import java.io.*;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.*;

/** Installs only the disposable org.vrmods.hub.fixture package through Hub's real installer. */
public final class FixtureInstallSmoke extends Instrumentation {
    private static final String ID = "smoke-fixture", PACKAGE = "org.vrmods.hub.fixture", LABEL = "Hub Installer Fixture";
    private final JSONObject report = new JSONObject();
    private final JSONArray checks = new JSONArray();
    private HubEngine engine;
    private JSONObject fixture;
    private Bundle arguments;
    private UiAutomation automation;
    private File directory;
    private String mode;
    private volatile Activity activity;
    @Override public void callActivityOnCreate(Activity created, Bundle state) {
        super.callActivityOnCreate(created, state);
        if ("org.vrmods.hub.MainActivity".equals(created.getClass().getName())) activity = created;
    }
    @Override public void onCreate(Bundle args) { super.onCreate(args); arguments = args == null ? new Bundle() : args; start(); }
    @Override public void onStart() {
        super.onStart(); mode = arguments.getString("mode", "fixture-install"); boolean passed = false;
        try {
            directory = new File(getTargetContext().getExternalFilesDir(null), "smoke"); directory.mkdirs();
            report.put("scope", "Disposable org.vrmods.hub.fixture only; real game packages and CPU/GPU settings are never changed").put("mode", mode);
            automation = getUiAutomation();
            check(getTargetContext().checkSelfPermission("android.permission.INSTALL_PACKAGES") != PackageManager.PERMISSION_GRANTED
                    && getTargetContext().checkSelfPermission("android.permission.DELETE_PACKAGES") != PackageManager.PERMISSION_GRANTED,
                    "Silent installation and deletion privileges remain denied");
            report.put("fixtureVisibilityAccommodation", "For synthetic fixture metadata checks, use build.ps1 -FixtureQueryForTests: only one package query is added to a generated test manifest. Shipping manifest and permissions remain unchanged.");
            AccessibilityServiceInfo accessibility = automation.getServiceInfo();
            accessibility.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
            automation.setServiceInfo(accessibility);
            if (!"fixture-cleanup".equals(mode)) {
                Intent launch = getTargetContext().getPackageManager().getLaunchIntentForPackage("org.vrmods.hub");
                runOnMainSync(() -> getTargetContext().startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
                SystemClock.sleep(500);
            }
            engine = HubEngine.get(getTargetContext());
            awaitIdle();
            injectFixture();
            if ("fixture-cleanup".equals(mode)) cleanup();
            else if ("fixture-recovery".equals(mode)) recovery(false);
            else if ("fixture-recovery-continue".equals(mode)) recovery(true);
            else if ("fixture-personal".equals(mode)) personal();
            else if ("fixture-continue".equals(mode)) { check(versionCode() == 1, "Late-confirmed owned fixture v1 detected without reinstalling"); continueAfterV1(); }
            else install();
            passed = true;
        } catch (Throwable error) {
            try { report.put("failure", error.toString()).put("systemWindows", windowsSummary()); } catch (Throwable ignored) { }
        } finally {
            try {
                report.put("passed", passed).put("checks", checks).put("finishedAt", System.currentTimeMillis());
                if (engine != null) report.put("state", state());
                if (directory != null) try (FileOutputStream out = new FileOutputStream(new File(directory, mode + ".json"))) { out.write(report.toString(2).getBytes(StandardCharsets.UTF_8)); }
            } catch (Exception ignored) { }
            Bundle result = new Bundle(); result.putString("passed", Boolean.toString(passed)); result.putString("checks", Integer.toString(checks.length()));
            if (!passed) result.putString("failure", report.optString("failure"));
            finish(passed ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
        }
    }
    @SuppressWarnings("unchecked") private void injectFixture() throws Exception {
        File seed = copyAsset("fixture-v1.apk", "fixture-seed.apk");
        PackageInfo info = getTargetContext().getPackageManager().getPackageArchiveInfo(seed.getAbsolutePath(), PackageManager.GET_SIGNING_CERTIFICATES);
        String signer = hex(MessageDigest.getInstance("SHA-256").digest(info.signingInfo.getApkContentsSigners()[0].toByteArray()));
        fixture = new JSONObject().put("id", ID).put("title", LABEL).put("packageName", PACKAGE).put("installedPackageName", PACKAGE)
                .put("channel", "stable").put("updatePolicy", "apk").put("signerSha256", signer).put("status", "unknown")
                .put("canInstall", false).put("canConfirm", false).put("canDownload", false).put("messageKey", "core.checkPrompt");
        Field mods = HubEngine.class.getDeclaredField("mods"); mods.setAccessible(true);
        synchronized (engine) { ((Map<String, JSONObject>)mods.get(engine)).put(ID, fixture); }
        Method scan = HubEngine.class.getDeclaredMethod("scanInstalled", JSONObject.class); scan.setAccessible(true); scan.invoke(engine, fixture);
        Method recover = HubEngine.class.getDeclaredMethod("recoverReady", JSONObject.class); recover.setAccessible(true); recover.invoke(engine, fixture);
        report.put("fixtureCatalogInjection", "Instrumentation-only reflection; no production test backdoor").put("signerSha256", signer);
    }
    private void cleanup() throws Exception {
        awaitIdle(); engine.discard(ID);
        check(!getTargetContext().getSharedPreferences("updates", Context.MODE_PRIVATE).contains("session." + ID), "Only owned fixture installer session is abandoned");
        check(!new File(getTargetContext().getFilesDir(), "updates/" + ID + ".apk").exists(), "Owned fixture staged APK removed");
        for (String name : new String[]{"fixture-seed.apk", "fixture-personal-prepared.apk", "updates/" + ID + ".prepared"}) {
            File file = new File(getTargetContext().getFilesDir(), name);
            if (file.exists() && !file.delete()) throw new IOException("Cannot remove owned fixture file " + name);
        }
        getTargetContext().getSharedPreferences("fixture_smoke", Context.MODE_PRIVATE).edit().clear().commit();
        boolean owned = false;
        try {
            PackageInfo installed = getTargetContext().getPackageManager().getPackageInfo(PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES);
            if (installed.signingInfo != null && installed.signingInfo.getApkContentsSigners().length == 1) {
                String signer = hex(MessageDigest.getInstance("SHA-256").digest(installed.signingInfo.getApkContentsSigners()[0].toByteArray()));
                owned = signer.equals(report.getString("signerSha256"));
            }
            check(owned, "Installed fixture certificate matches the owned test build before optional removal");
        } catch (PackageManager.NameNotFoundException absent) { check(true, "No fixture application remains installed"); }
        report.put("uninstallOwnedFixture", owned);
    }
    private void install() throws Exception {
        stage("fixture-v1.apk");
        progress("testing normal unknown-source permission and fixture v1 install");
        runOnMainSync(() -> engine.install(ID));
        if ("permission_required".equals(state().optString("status"))) {
            check(true, "Hub requires normal unknown-source permission before installing");
            enableInstallPermission();
            runOnMainSync(() -> { engine.onPackageChanged(); engine.install(ID); });
        } else check(getTargetContext().getPackageManager().canRequestPackageInstalls(), "Unknown-source permission was already granted by the system/user");
        awaitConfirmation();
        confirm(true);
        check("installed".equals(state().optString("status")), "Fixture v1 installed through Hub PackageInstaller session");
        continueAfterV1();
    }
    private void continueAfterV1() throws Exception {
        launchFixture();
        String marker = marker();
        getTargetContext().getSharedPreferences("fixture_smoke", Context.MODE_PRIVATE).edit().putString("marker", marker).commit();
        check(versionCode() == 1, "Fixture v1 versionCode is installed");
        check(!marker.isEmpty(), "Fixture v1 private data marker created");
        returnToHub();
        stage("fixture-v2.apk");
        runOnMainSync(() -> engine.install(ID)); awaitConfirmation();
        int canceledSession = sessionId();
        progress("canceling the fixture upgrade in the real system installer");
        confirm(false);
        check(state().optBoolean("canInstall"), "Canceled system confirmation retains verified APK for retry");
        check(versionCode() == 1 && marker.equals(marker()), "Canceling upgrade leaves v1 and its data unchanged");
        returnToHub();
        runOnMainSync(() -> engine.install(ID)); awaitConfirmation();
        int current = sessionId();
        Intent stale = new Intent().putExtra("hubSessionId", canceledSession).putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_SUCCESS);
        Method callback = HubEngine.class.getDeclaredMethod("installResult", String.class, Intent.class); callback.setAccessible(true); callback.invoke(engine, ID, stale);
        check(sessionId() == current && state().optBoolean("canConfirm"), "Old session callback cannot overwrite a newer pending update");
        check(new File(getTargetContext().getFilesDir(), "updates/" + ID + ".apk").isFile(), "Stale success callback cannot delete the new staged APK");
        getTargetContext().getSharedPreferences("fixture_smoke", Context.MODE_PRIVATE).edit().putInt("pendingSession", current).commit();
        check(current >= 0, "Pending fixture upgrade prepared for process-recovery test");
    }
    private void recovery(boolean alreadyInstalled) throws Exception {
        String savedMarker = getTargetContext().getSharedPreferences("fixture_smoke", Context.MODE_PRIVATE).getString("marker", "");
        if (alreadyInstalled) {
            check(state().optBoolean("installed") && state().optLong("installedCode") == 2, "Scoped metadata access sees the already-confirmed owned fixture v2");
        } else {
        check(state().optBoolean("canInstall") && "ready".equals(state().optString("status")), "Pending APK recovers to retryable state after Hub process restart");
        returnToHub();
        runOnMainSync(() -> engine.install(ID)); awaitConfirmation();
        progress("confirming fixture v2 update after process restart");
        confirm(true);
        }
        launchFixture();
        check(versionCode() == 2, "Fixture v2 is installed after recovered session");
        check(!savedMarker.isEmpty() && savedMarker.equals(marker()), "Same-key upgrade preserves original private data marker");
        returnToHub();
        stage("fixture-wrong-signer.apk");
        runOnMainSync(() -> engine.install(ID)); awaitIdle();
        check("core.error.untrustedSigner".equals(state().optString("errorKey")), "Different-key fixture is rejected before creating an install session");
        check(versionCode() == 2 && savedMarker.equals(marker()), "Wrong-key attempt preserves v2 and its data");
        stage("fixture-v1.apk");
        runOnMainSync(() -> engine.install(ID)); awaitIdle();
        check("core.error.downgrade".equals(state().optString("errorKey")), "Older fixture version is rejected before installation");
        stage("fixture-v2.apk");
        File staged = new File(getTargetContext().getFilesDir(), "updates/" + ID + ".apk");
        try (RandomAccessFile changed = new RandomAccessFile(staged, "rw")) { changed.seek(100); changed.writeByte(changed.readByte() ^ 0x01); }
        runOnMainSync(() -> engine.install(ID)); awaitIdle();
        check("core.error.downloadChanged".equals(state().optString("errorKey")), "Changed staged APK hash is rejected before installation");
        check(versionCode() == 2 && savedMarker.equals(marker()), "Tamper/downgrade attempts preserve v2 and its data");
        check(state().optJSONArray("history") != null && state().optJSONArray("history").length() > 0, "Installer outcomes are retained in bounded per-mod history");
        engine.discard(ID);
    }
    private void personal() throws Exception {
        String savedMarker = getTargetContext().getSharedPreferences("fixture_smoke", Context.MODE_PRIVATE).getString("marker", "");
        returnToHub();
        synchronized (engine) { fixture.put("updatePolicy", "source-only"); fixture.put("installedPackageName", PACKAGE); }
        File prepared = copyAsset("fixture-personal.apk", "fixture-personal-prepared.apk");
        android.content.pm.PackageInfo baseline = getTargetContext().getPackageManager().getPackageInfo(PACKAGE, 0);
        JSONObject revision = new JSONObject().put("modVersion", "fixture-2.1").put("fixture", true)
                .put("baselineLastUpdateTime", baseline.lastUpdateTime).put("baselineSourceDir", baseline.applicationInfo.sourceDir);
        boolean accepted = engine.stagePreparedUpdate(ID, prepared, revision);
        check(accepted, "Native personal-update staging accepts an owned same-key APK");
        awaitIdle();
        check(state().optBoolean("preparedPersonalUpdate") && state().optBoolean("canInstall"), "Personal update is staged for inherited-split installation");
        runOnMainSync(() -> engine.install(ID)); awaitConfirmation(); confirm(true);
        launchFixture();
        check(versionCode() == 2, "Personal same-versionCode update installed");
        check(savedMarker.equals(marker()), "Inherited update preserves private data marker");
        String packageDump = shell("dumpsys package org.vrmods.hub.fixture");
        check(packageDump.contains("config.hubtest"), "Existing owned config split survives MODE_INHERIT_EXISTING");
        check(packageDump.contains("versionName=2.1"), "Personal base APK changed to versionName 2.1");
        engine.discard(ID);
    }
    private void stage(String assetName) throws Exception {
        awaitIdle();
        engine.discard(ID);
        File apk = copyAsset(assetName, "updates/" + ID + ".apk");
        PackageInfo info = getTargetContext().getPackageManager().getPackageArchiveInfo(apk.getAbsolutePath(), PackageManager.GET_SIGNING_CERTIFICATES);
        JSONObject ready = new JSONObject().put("sha256", sha256(apk)).put("version", info.versionName).put("code", info.getLongVersionCode());
        getTargetContext().getSharedPreferences("updates", Context.MODE_PRIVATE).edit().putString("ready." + ID, ready.toString()).commit();
        synchronized (engine) { fixture.put("updatePolicy", "apk"); fixture.put("status", "ready"); fixture.put("canInstall", true); fixture.put("canConfirm", false); }
    }
    private File copyAsset(String name, String relative) throws Exception {
        File destination = new File(getTargetContext().getFilesDir(), relative); destination.getParentFile().mkdirs();
        try (InputStream in = getContext().getAssets().open(name); FileOutputStream out = new FileOutputStream(destination)) { byte[] buffer = new byte[16384]; int count; while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count); out.getFD().sync(); }
        return destination;
    }
    private void enableInstallPermission() throws Exception {
        runOnMainSync(() -> getTargetContext().startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:org.vrmods.hub")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
        long deadline = SystemClock.elapsedRealtime() + 30000;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (getTargetContext().getPackageManager().canRequestPackageInstalls()) { returnToHub(); check(true, "Unknown-source permission enabled through normal system settings UI"); return; }
            for (AccessibilityNodeInfo root : roots()) if (isSystem(root) && tree(root, 0).contains("VR Mods Hub")) {
                AccessibilityNodeInfo toggle = findToggle(root);
                if (toggle != null && !toggle.isChecked()) click(toggle);
            }
            SystemClock.sleep(500);
        }
        throw new AssertionError("Normal unknown-source settings could not be confirmed; no appops or permission bypass was used");
    }
    private void awaitConfirmation() throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 30000;
        while (SystemClock.elapsedRealtime() < deadline) {
            JSONObject state = state();
            if (state.optBoolean("canConfirm")) return;
            if ("error".equals(state.optString("status"))) throw new AssertionError("Install preparation failed: " + state);
            SystemClock.sleep(100);
        }
        throw new AssertionError("Installer did not request normal user confirmation: " + state());
    }
    private void confirm(boolean accept) throws Exception {
        runOnMainSync(() -> engine.confirmInstall(ID, activity));
        boolean manual = "true".equals(arguments.getString("manual"));
        progress((manual ? "MANUAL: " : "Automated: ") + (accept ? "press Install or Update" : "press Cancel") + " for Hub Installer Fixture only (" + mode + ")");
        long deadline = SystemClock.elapsedRealtime() + (manual ? 180000 : 45000); boolean clicked = false;
        while (SystemClock.elapsedRealtime() < deadline) {
            JSONObject state = state();
            if (accept && "installed".equals(state.optString("status"))) { check(clicked || manual, manual ? "User confirmed fixture installation in system UI" : "System confirmation button was used"); return; }
            if (!accept && "core.installCanceled".equals(state.optString("messageKey"))) { check(clicked || manual, manual ? "User canceled fixture installation in system UI" : "System cancellation button was used"); return; }
            if ("error".equals(state.optString("status")) && !"core.installCanceled".equals(state.optString("messageKey"))) throw new AssertionError("System install failed: " + state);
            if (!manual && !clicked) for (AccessibilityNodeInfo root : installerRoots()) if ("com.android.packageinstaller".contentEquals(root.getPackageName()) && root.isVisibleToUser() && tree(root, 0).contains(LABEL)) {
                AccessibilityNodeInfo button = findButton(root, accept);
                if (button != null && click(button)) { clicked = true; break; }
            }
            SystemClock.sleep(200);
        }
        throw new AssertionError("Fixture system installer confirmation was not accessible; no silent install bypass used");
    }
    private boolean isSystem(AccessibilityNodeInfo root) { String name = String.valueOf(root.getPackageName()); return !name.equals("org.vrmods.hub") && !name.equals(PACKAGE); }
    private List<AccessibilityNodeInfo> installerRoots() {
        List<AccessibilityNodeInfo> result = new ArrayList<>();
        SparseArray<List<AccessibilityWindowInfo>> windows = automation.getWindowsOnAllDisplays();
        for (int i = 0; i < windows.size(); i++) for (AccessibilityWindowInfo window : windows.valueAt(i)) {
            if (!window.isFocused() && !window.isActive()) continue;
            AccessibilityNodeInfo root = window.getRoot(); if (root != null) result.add(root);
        }
        AccessibilityNodeInfo active = automation.getRootInActiveWindow(); if (active != null) result.add(active);
        return result;
    }
    private List<AccessibilityNodeInfo> roots() {
        List<AccessibilityNodeInfo> result = new ArrayList<>();
        SparseArray<List<AccessibilityWindowInfo>> windows = automation.getWindowsOnAllDisplays();
        for (int i = 0; i < windows.size(); i++) for (AccessibilityWindowInfo window : windows.valueAt(i)) { AccessibilityNodeInfo root = window.getRoot(); if (root != null) result.add(root); }
        AccessibilityNodeInfo active = automation.getRootInActiveWindow(); if (active != null) result.add(active);
        return result;
    }
    private AccessibilityNodeInfo findToggle(AccessibilityNodeInfo node) {
        if (node.isCheckable() && node.isEnabled()) return node;
        for (int i = 0; i < node.getChildCount(); i++) { AccessibilityNodeInfo child = node.getChild(i); if (child != null) { AccessibilityNodeInfo found = findToggle(child); if (found != null) return found; } }
        return null;
    }
    private AccessibilityNodeInfo findButton(AccessibilityNodeInfo node, boolean positive) {
        String id = String.valueOf(node.getViewIdResourceName()), text = String.valueOf(node.getText()).toLowerCase(Locale.ROOT);
        if (node.isEnabled() && (positive ? id.equals("android:id/button1") || id.endsWith("/ok_button") || text.equals("install") || text.equals("update") : id.equals("android:id/button2") || id.endsWith("/cancel_button") || text.equals("cancel"))) return node;
        for (int i = 0; i < node.getChildCount(); i++) { AccessibilityNodeInfo child = node.getChild(i); if (child != null) { AccessibilityNodeInfo found = findButton(child, positive); if (found != null) return found; } }
        return null;
    }
    private boolean click(AccessibilityNodeInfo node) { for (int i = 0; node != null && i < 4; i++, node = node.getParent()) if (node.isClickable()) return node.performAction(AccessibilityNodeInfo.ACTION_CLICK); return false; }
    private String tree(AccessibilityNodeInfo node, int depth) {
        if (depth > 24) return "";
        StringBuilder out = new StringBuilder();
        if (node.getText() != null) out.append(node.getText()).append('\n');
        for (int i = 0; i < node.getChildCount() && out.length() < 16000; i++) { AccessibilityNodeInfo child = node.getChild(i); if (child != null) out.append(tree(child, depth + 1)); }
        return out.toString();
    }
    private JSONArray windowsSummary() {
        JSONArray list = new JSONArray(); if (automation == null) return list;
        for (AccessibilityNodeInfo root : roots()) { String text = tree(root, 0); try { JSONObject item = new JSONObject().put("package", String.valueOf(root.getPackageName())); if (text.contains(LABEL) || text.contains("VR Mods Hub")) item.put("text", text); list.put(item); } catch (Exception ignored) { } }
        return list;
    }
    private void returnToHub() {
        runOnMainSync(() -> getTargetContext().startActivity(getTargetContext().getPackageManager().getLaunchIntentForPackage("org.vrmods.hub").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
        SystemClock.sleep(500); engine.onPackageChanged();
    }
    private void launchFixture() {
        runOnMainSync(() -> getTargetContext().startActivity(new Intent().setClassName(PACKAGE, PACKAGE + ".FixtureActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
        SystemClock.sleep(700);
    }
    private String marker() throws Exception {
        String xml = shell("run-as org.vrmods.hub.fixture cat shared_prefs/fixture.xml");
        Matcher value = Pattern.compile("<string name=\"marker\">([^<]+)</string>").matcher(xml);
        if (!value.find()) throw new AssertionError("Fixture data marker missing: " + xml);
        return value.group(1);
    }
    private long versionCode() throws Exception {
        Matcher value = Pattern.compile("versionCode=(\\d+)").matcher(shell("dumpsys package org.vrmods.hub.fixture"));
        if (!value.find()) throw new AssertionError("Fixture is not installed"); return Long.parseLong(value.group(1));
    }
    private String shell(String command) throws Exception {
        try (ParcelFileDescriptor descriptor = automation.executeShellCommand(command); InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(descriptor); ByteArrayOutputStream out = new ByteArrayOutputStream()) { byte[] buffer = new byte[8192]; int count; while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count); return new String(out.toByteArray(), StandardCharsets.UTF_8); }
    }
    private int sessionId() { return getTargetContext().getSharedPreferences("updates", Context.MODE_PRIVATE).getInt("session." + ID, -1); }
    private JSONObject state() throws Exception { JSONArray mods = engine.snapshot().getJSONArray("mods"); for (int i = 0; i < mods.length(); i++) if (ID.equals(mods.getJSONObject(i).optString("id"))) return mods.getJSONObject(i); throw new AssertionError("Fixture row missing"); }
    private void awaitIdle() throws Exception { long deadline = SystemClock.elapsedRealtime() + 180000; while (engine.snapshot().optBoolean("busy")) { if (SystemClock.elapsedRealtime() > deadline) throw new AssertionError("Fixture operation timed out"); SystemClock.sleep(100); } }
    private String sha256(File file) throws Exception { MessageDigest digest = MessageDigest.getInstance("SHA-256"); try (InputStream in = new FileInputStream(file)) { byte[] bytes = new byte[8192]; int count; while ((count = in.read(bytes)) != -1) digest.update(bytes, 0, count); } return hex(digest.digest()); }
    private static String hex(byte[] bytes) { StringBuilder result = new StringBuilder(); for (byte b : bytes) result.append(String.format(Locale.ROOT, "%02x", b & 255)); return result.toString(); }
    private void check(boolean value, String description) throws Exception { checks.put(new JSONObject().put("passed", value).put("description", description)); if (!value) throw new AssertionError(description); }
    private void progress(String description) { Bundle status = new Bundle(); status.putString("stage", description); sendStatus(1, status); }
}
