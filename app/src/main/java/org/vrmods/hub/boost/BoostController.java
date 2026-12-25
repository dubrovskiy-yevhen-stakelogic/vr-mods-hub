package org.vrmods.hub.boost;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.PowerManager;
import org.json.JSONException;
import org.json.JSONObject;
import org.vrmods.hub.LocaleText;
import java.io.File;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.security.KeyPair;
import java.util.Locale;

/**
 * Optional, explicit shell-authorized performance controls for the local Quest.
 * Run all methods on a worker thread. The properties are SYSTEM-WIDE, not per app.
 * close() only closes the transport. Restore must be explicitly requested before
 * closing if the user wants to undo a manual profile. Explicit per-game profiles
 * use the bounded shell watcher; no boot auto-start is installed.
 */
public final class BoostController implements AutoCloseable {
    private static final String CPU = "debug.oculus.cpuLevel";
    private static final String GPU = "debug.oculus.gpuLevel";
    private static final String NOTE = "Levels apply to the whole headset until you restore them or restart. "
        + "Higher performance increases heat and battery use. These are settings, not measured clock speeds or FPS.";
    private final Context context;
    private final SharedPreferences saved;
    private final SharedPreferences connection;
    private final LocalAdbClient adb = new LocalAdbClient();
    private final GameProfileManager games;
    private boolean authorized;
    private String transport = "none";
    private String message;
    private String messageCode = "boost.setupRequired";
    private JSONObject messageParams = new JSONObject();
    private String messageDetailCode = "";
    private JSONObject messageDetailParams = new JSONObject();
    private JSONObject lastGameState = new JSONObject();

    /** The most recently created controller (the Activity's), for the game-job shell accessor below. */
    private static volatile BoostController active;

    public BoostController(Context context) {
        active = this;
        this.context = context.getApplicationContext();
        saved = this.context.getSharedPreferences("boost_restore", Context.MODE_PRIVATE);
        connection = this.context.getSharedPreferences("boost_connection", Context.MODE_PRIVATE);
        games = new GameProfileManager(this.context);
        setMessage("boost.setupRequired", "Connect local ADB debugging to control CPU and GPU.");
    }

    public synchronized JSONObject connect() {
        int lastPort = connection.getInt("connect_port", 0);
        if (lastPort > 0) {
            JSONObject wireless = connectWireless(lastPort);
            if (wireless.optBoolean("ok")) return wireless;
        }
        if (connection.getBoolean("paired", false)) {
            try {
                org.json.JSONArray ports = WirelessDiscovery.discover(context).optJSONArray("connectPorts");
                for (int i = 0; ports != null && i < Math.min(3, ports.length()); i++) {
                    if (connectWireless(ports.getInt(i)).optBoolean("ok")) return result(true, readSnapshot());
                }
            } catch (Exception ignored) { }
        }
        authorized = false;
        try {
            KeyPair key = AdbCrypto.loadOrCreate(new File(context.getNoBackupFilesDir(), "adb"));
            adb.connect(key);
            transport = "legacy";
            if (!"2000".equals(adb.shell("id -u").trim())) {
                throw problem("boost.shellDenied", "ADB did not provide the required shell access (uid 2000).");
            }
            authorized = true;
            Snapshot snapshot = readSnapshot();
            discardPreviousBoot(snapshot.bootId);
            setMessage("boost.connected", "Local debugging connected. Shell access confirmed.");
            return result(true, snapshot);
        } catch (Exception exception) {
            adb.close();
            authorized = false;
            return failure(exception);
        }
    }

    // ---- Game-job shell accessor (docs/GAME-BUILD-PACK.md section 10). Boost behaviour is unchanged. ----------------

    /** The controller created last (by MainActivity), or a new one for a background job. */
    public static synchronized BoostController shared(Context context) {
        BoostController current = active;
        return current != null ? current : new BoostController(context);
    }

    /**
     * True when an authorized uid-2000 connection is open. With {@code reconnectWireless}, an encrypted wireless
     * connection to the last confirmed port is tried first; that path never shows a trust prompt. Worker threads only.
     */
    public synchronized boolean gameShellReady(boolean reconnectWireless) {
        if (authorized && adb.isConnected()) return true;
        int port = connection.getInt("connect_port", 0);
        if (reconnectWireless && port > 0) return connectWireless(port).optBoolean("ok") && authorized && adb.isConnected();
        return false;
    }

    /** One shell command on the authorized connection (≤ 10 s, ≤ 64 KiB). Never connects or prompts. */
    public synchronized String gameShell(String command) throws IOException {
        if (!authorized || !adb.isConnected()) throw new IOException("game.shellUnavailable");
        return adb.shell(command);
    }

    /** Pairing code is used once, never persisted or logged. Both ports are loopback-only. */
    public synchronized JSONObject pair(int pairingPort, String code) {
        try {
            if (Build.VERSION.SDK_INT < 30) throw problem("boost.wirelessUnsupported", "Wireless pairing requires Android 11 or newer.");
            AdbPairingClient.pair(pairingPort, code, AdbCrypto.loadOrCreate(new File(context.getNoBackupFilesDir(), "adb")));
            connection.edit().putBoolean("paired", true).apply();
            setMessage("boost.paired", "Pairing completed. Connect using the separate port on the Wireless debugging page.");
            return result(true, null);
        } catch (Exception | LinkageError exception) {
            setMessage("boost.pairingFailed", "Pairing failed. Keep the pairing-code dialog open and check its port and six-digit code.");
            return result(false, null);
        }
    }

    public synchronized JSONObject connectWireless(int port) {
        authorized = false;
        try {
            AdbPairingClient.validatePort(port);
            adb.connectTls(AdbCrypto.loadOrCreate(new File(context.getNoBackupFilesDir(), "adb")), port);
            if (!"2000".equals(adb.shell("id -u").trim())) throw problem("boost.shellDenied", "ADB did not provide the required shell access (uid 2000).");
            authorized = true;
            transport = "tls";
            Snapshot snapshot = readSnapshot();
            discardPreviousBoot(snapshot.bootId);
            connection.edit().putInt("connect_port", port).putBoolean("paired", true).apply();
            setMessage("boost.wirelessConnected", "Encrypted local debugging connected. Shell access confirmed.");
            return result(true, snapshot);
        } catch (Exception | LinkageError exception) {
            adb.close();
            authorized = false;
            transport = "none";
            setMessage("boost.wirelessConnectFailed", "Wireless connection failed. Enable wireless debugging and use its connection port, not the pairing port.");
            return result(false, null);
        }
    }

    /** Worker-thread only; takes up to five seconds and returns local ports, never pairing codes. */
    public synchronized JSONObject discoverWireless() {
        try {
            JSONObject found = WirelessDiscovery.discover(context);
            setMessage("boost.wirelessDiscovered", "Local discovery completed. You can also enter the ports shown in Wireless debugging manually.");
            JSONObject result = result(true, null);
            result.put("connectPorts", found.getJSONArray("connectPorts"));
            result.put("pairingPorts", found.getJSONArray("pairingPorts"));
            return result;
        } catch (Exception exception) {
            setMessage("boost.wirelessDiscoveryFailed", "No local wireless service could be discovered. Enter the port from Wireless debugging manually.");
            return result(false, null);
        }
    }

    public synchronized JSONObject status() {
        if (!authorized || !adb.isConnected()) return result(false, null);
        try {
            Snapshot snapshot = readSnapshot();
            discardPreviousBoot(snapshot.bootId);
            return result(true, snapshot);
        } catch (Exception exception) {
            authorized = false;
            adb.close();
            return failure(exception);
        }
    }

    /** Supported names: balanced (CPU 4 / GPU 3), high (CPU 5 / GPU 5), default. */
    public synchronized JSONObject apply(String profile) {
        if ("default".equals(profile) || "off".equals(profile)) return restore();
        String cpu;
        String gpu;
        if ("balanced".equals(profile)) {
            cpu = "4"; gpu = "3";
        } else if ("high".equals(profile)) {
            cpu = "5"; gpu = "5";
        } else {
            setMessage("boost.unknownProfile", "Unknown performance profile.");
            return result(false, null);
        }
        try {
            requireConnection();
            stopGameWatcher();
            String model = Build.MODEL.toLowerCase(Locale.ROOT);
            if (!(model.contains("quest 2") || model.contains("quest 3") || model.contains("quest pro"))) {
                throw problem("boost.unsupportedDevice", "Profiles are available on Quest 2, Quest Pro, Quest 3 and Quest 3S only.");
            }
            if (thermalStatus() >= PowerManager.THERMAL_STATUS_MODERATE) {
                throw problem("boost.thermal", "The headset is warm. Let it cool before applying a profile.");
            }
            Snapshot before = readSnapshot();
            if ("1".equals(before.game.optString("legacyRdr")))
                throw problem("boost.legacyRdrActive", "The existing RDR booster is running. Use the explicit migration action before enabling a Hub game profile.");
            discardPreviousBoot(before.bootId);
            if (saved.getBoolean("active", false)
                && (!before.cpu.equals(saved.getString("owned_cpu", ""))
                    || !before.gpu.equals(saved.getString("owned_gpu", "")))) {
                throw problem("boost.changedOutside", "Another app changed the settings, or an operation was interrupted. "
                    + "Restore first, then choose a profile again.");
            }
            String originalCpu = saved.getBoolean("active", false)
                ? saved.getString("original_cpu", "") : before.cpu;
            String originalGpu = saved.getBoolean("active", false)
                ? saved.getString("original_gpu", "") : before.gpu;
            // Persist the undo journal BEFORE mutating the device. Both old and new
            // requested values are owned during a possibly interrupted transition.
            boolean recorded = saved.edit().putBoolean("active", true)
                .putString("boot_id", before.bootId)
                .putString("original_cpu", originalCpu).putString("original_gpu", originalGpu)
                .putString("previous_cpu", before.cpu).putString("previous_gpu", before.gpu)
                .putString("owned_cpu", cpu).putString("owned_gpu", gpu)
                .putString("profile", profile).commit();
            if (!recorded) throw problem("boost.saveFailed", "Could not save settings for restoration.");
            String output = adb.shell("if [ \"$(getprop " + CPU + ")\" != '" + before.cpu
                + "' ] || [ \"$(getprop " + GPU + ")\" != '" + before.gpu
                + "' ]; then echo VRH_CONFLICT; exit 42; fi; "
                + "setprop " + CPU + " '" + cpu + "' && setprop " + GPU + " '" + gpu
                + "' && echo VRH_APPLIED");
            Snapshot after = readSnapshot();
            if (!output.contains("VRH_APPLIED") || !cpu.equals(after.cpu) || !gpu.equals(after.gpu)) {
                boolean conflict = output.contains("VRH_CONFLICT");
                JSONObject rollback = restore();
                setMessage(conflict ? "boost.changedDuringApply" : "boost.notConfirmed", conflict
                    ? "Another app changed the settings at the same time."
                    : "Horizon OS did not confirm the requested CPU/GPU levels.");
                messageDetailCode = rollback.optString("messageCode", "");
                JSONObject rollbackParams = rollback.optJSONObject("messageParams");
                messageDetailParams = rollbackParams == null ? new JSONObject() : rollbackParams;
                message += " " + rollback.optString("message", "");
                return result(false, readSnapshot());
            }
            // Prevent a later restoration from treating the older requested value
            // as ours once the new values have been confirmed.
            if (!saved.edit().putString("previous_cpu", cpu).putString("previous_gpu", gpu).commit()) {
                setMessage("boost.journalPending", "Levels were written. The restoration journal retains the transition state.");
            } else {
                setMessage("boost.applied", "CPU {cpu} / GPU {gpu} requested. Restoration is available.");
                message = message.replace("{cpu}", cpu).replace("{gpu}", gpu);
                messageParams.put("cpu", cpu).put("gpu", gpu);
            }
            return result(true, after);
        } catch (Exception exception) {
            // The persistent journal deliberately remains when the transport died:
            // a later reconnect can still restore partially applied settings.
            return failure(exception);
        }
    }

    /** Restores only values still owned by this app, preserving another tool's changes. */
    public synchronized JSONObject restore() {
        try {
            requireConnection();
            stopGameWatcher();
            Snapshot before = readSnapshot();
            discardPreviousBoot(before.bootId);
            if (!saved.getBoolean("active", false)) {
                setMessage("boost.nothingToRestore", "There is no saved profile. Current settings were left unchanged.");
                return result(true, before);
            }
            String oldCpu = checkedLevel(saved.getString("original_cpu", ""));
            String oldGpu = checkedLevel(saved.getString("original_gpu", ""));
            boolean restoreCpu = owns("cpu", before.cpu);
            boolean restoreGpu = owns("gpu", before.gpu);
            StringBuilder command = new StringBuilder();
            if (restoreCpu) appendConditionalRestore(command, CPU, before.cpu, oldCpu);
            if (restoreGpu) appendConditionalRestore(command, GPU, before.gpu, oldGpu);
            command.append("echo VRH_RESTORE_DONE");
            String output = adb.shell(command.toString());
            Snapshot after = readSnapshot();
            if (!output.contains("VRH_RESTORE_DONE")
                || (restoreCpu && !after.cpu.equals(oldCpu) && after.cpu.equals(before.cpu))
                || (restoreGpu && !after.gpu.equals(oldGpu) && after.gpu.equals(before.gpu))) {
                throw problem("boost.restoreNotConfirmed", "Horizon OS did not confirm restoration. Reconnect and try again.");
            }
            if (!saved.edit().clear().commit()) throw problem("boost.restoreSaveFailed", "Could not finish the restoration journal.");
            boolean foreign = (!restoreCpu && !before.cpu.equals(oldCpu))
                || (!restoreGpu && !before.gpu.equals(oldGpu))
                || (restoreCpu && !after.cpu.equals(oldCpu))
                || (restoreGpu && !after.gpu.equals(oldGpu));
            setMessage(foreign ? "boost.restoredWithExternal" : "boost.restored", foreign
                ? "Our settings were restored. Changes made by another app were preserved."
                : "Previous CPU/GPU settings restored.");
            return result(true, after);
        } catch (Exception exception) {
            return failure(exception);
        }
    }

    /** Call on the boost worker BEFORE launching the selected installed game normally. */
    public synchronized JSONObject prepareGame(String packageName, String profile) {
        if (profile == null || "default".equals(profile) || "off".equals(profile)) {
            if (!authorized || !adb.isConnected()) {
                setMessage("boost.gameDefault", "The game will use its normal performance settings.");
                return result(true, null);
            }
            return stopGameProfile();
        }
        try {
            // A saved game profile is an explicit request to use already granted
            // shell access. Reconnect after Activity/process recreation without
            // changing debugging settings or requiring another manual Connect.
            if (!authorized || !adb.isConnected()) {
                JSONObject reconnected = connect();
                if (!reconnected.optBoolean("ok")) return reconnected;
            }
            requireConnection();
            if (thermalStatus() >= PowerManager.THERMAL_STATUS_MODERATE)
                throw problem("boost.thermal", "The headset is warm. Let it cool before applying a profile.");
            String model = Build.MODEL.toLowerCase(Locale.ROOT);
            if (!(model.contains("quest 2") || model.contains("quest 3") || model.contains("quest pro")))
                throw problem("boost.unsupportedDevice", "Profiles are available on Quest 2, Quest Pro, Quest 3 and Quest 3S only.");
            if ("rdr".equals(profile) && !model.contains("quest 3"))
                throw problem("boost.rdrQuest3Only", "The RDR request profile is available on Quest 3 and Quest 3S only.");
            if ("gta4".equals(profile) && !model.contains("quest 3"))
                throw problem("boost.gta4Quest3Only", "GTA IV VR runs on Quest 3 and Quest 3S only.");
            String started = games.prepare(adb, packageName, profile);
            if (started.contains("VRH_LEGACY_RDR")) throw problem("boost.legacyRdrActive", "The existing RDR booster is running. Use the explicit migration action before enabling a Hub game profile.");
            if (!started.contains("VRH_STARTED")) throw problem("boost.gameStartFailed", "The game profile could not start. Reconnect and restore before trying again.");
            setMessage("boost.gamePrepared", "Game profile is ready. It restores previous settings when the game exits or pauses.");
            return result(true, readSnapshot());
        } catch (Exception exception) { return failure(exception); }
    }

    public synchronized JSONObject stopGameProfile() {
        try {
            requireConnection();
            stopGameWatcher();
            setMessage("boost.gameStopped", "Game profile stopped and its settings restored.");
            return result(true, readSnapshot());
        } catch (Exception exception) { return failure(exception); }
    }

    /**
     * RDR always starts boosted from the Hub (the VR mod cannot hold its frame rate at the stock clocks): connect, stop the
     * old standalone RDR helper when it runs (its own stop path restores its levels), start the RDR profile. A result
     * without a connection carries {@code needsConnection} so the caller opens the setup window first.
     */
    public synchronized JSONObject prepareRdrBoost(String packageName) {
        if (!authorized || !adb.isConnected()) {
            JSONObject reconnected = connect();
            if (!reconnected.optBoolean("ok")) {
                try { reconnected.put("needsConnection", true); } catch (Exception ignored) { }
                return reconnected;
            }
        }
        JSONObject legacy = migrateRdrBooster();
        if (!legacy.optBoolean("ok")) return legacy;
        return prepareGame(packageName, "rdr");
    }

    /** GTA IV always starts boosted from the Hub, with the same connection rule as RDR. */
    public synchronized JSONObject prepareGta4Boost(String packageName) {
        if (!authorized || !adb.isConnected()) {
            JSONObject reconnected = connect();
            if (!reconnected.optBoolean("ok")) {
                try { reconnected.put("needsConnection", true); } catch (Exception ignored) { }
                return reconnected;
            }
        }
        return prepareGame(packageName, "gta4");
    }

    /** Explicit user action only: stops the known legacy RDR script through its own stop command. */
    public synchronized JSONObject migrateRdrBooster() {
        try {
            requireConnection();
            stopGameWatcher();
            String output = games.migrateRdr(adb);
            if (!(output.contains("VRH_MIGRATED") || output.contains("VRH_NO_LEGACY_RDR")))
                throw problem("boost.rdrMigrationFailed", "The old RDR helper could not be stopped safely. No Hub profile was started.");
            setMessage("boost.rdrMigrated", "The legacy RDR helper is stopped. Select the RDR game profile and launch the game from Hub.");
            return result(true, readSnapshot());
        } catch (Exception exception) { return failure(exception); }
    }

    private void stopGameWatcher() throws IOException {
        if (!games.stop(adb).contains("VRH_STOPPED")) throw problem("boost.gameRestoreFailed", "The game profile has not confirmed restoration. Reconnect and restore again.");
    }

    private void requireConnection() throws IOException {
        if (!authorized || !adb.isConnected()) {
            throw problem("boost.setupRequired", "Connect local ADB debugging to control CPU and GPU.");
        }
    }

    private boolean owns(String part, String value) {
        return value.equals(saved.getString("owned_" + part, ""))
            || value.equals(saved.getString("previous_" + part, ""));
    }

    private void appendConditionalRestore(StringBuilder command, String property, String current, String old) {
        command.append("if [ \"$(getprop ").append(property).append(")\" = '")
            .append(current).append("' ]; then setprop ").append(property).append(" '")
            .append(old).append("'; fi; ");
    }

    private Snapshot readSnapshot() throws IOException {
        String output = adb.shell("printf 'boot='; cat /proc/sys/kernel/random/boot_id; "
            + "printf 'cpu='; getprop " + CPU + "; printf 'gpu='; getprop " + GPU
            + "; if [ -f " + GameProfileManager.SCRIPT + " ]; then sh " + GameProfileManager.SCRIPT + " status; "
            + "else p=$(cat /data/local/tmp/rdrvr_boost.pid 2>/dev/null); case \"$p\" in ''|*[!0-9]*) ;; *) "
            + "case \"$(tr '\\000' ' ' 2>/dev/null < /proc/$p/cmdline)\" in *'/data/local/tmp/rdrvr_boost.sh run'*) echo legacyRdr=1;; esac;; esac; fi");
        String boot = null;
        String cpu = null;
        String gpu = null;
        JSONObject game = new JSONObject();
        for (String line : output.split("\n", -1)) {
            if (line.startsWith("boot=")) boot = line.substring(5).trim();
            if (line.startsWith("cpu=")) cpu = line.substring(4).trim();
            if (line.startsWith("gpu=")) gpu = line.substring(4).trim();
            for (String field : new String[]{"state", "package", "profile", "running", "journal", "legacyRdr"}) {
                if (line.startsWith(field + "=")) try { game.put(field, line.substring(field.length() + 1).trim()); } catch (JSONException impossible) { }
            }
        }
        if (boot == null || !boot.matches("[0-9a-fA-F-]{36}") || cpu == null || gpu == null) {
            throw problem("boost.snapshotFailed", "Could not read the Quest performance settings.");
        }
        lastGameState = game;
        return new Snapshot(boot, checkedLevel(cpu), checkedLevel(gpu), game);
    }

    private String checkedLevel(String level) throws IOException {
        if (level == null || !level.matches("[0-9]{0,2}")) {
            throw problem("boost.invalidLevel", "Unknown CPU/GPU setting format. No further changes were made.");
        }
        return level;
    }

    private void discardPreviousBoot(String bootId) throws IOException {
        if (saved.getBoolean("active", false) && !bootId.equals(saved.getString("boot_id", ""))) {
            if (!saved.edit().clear().commit()) throw problem("boost.bootStateFailed", "Could not update the saved state after restarting.");
        }
    }

    private int thermalStatus() {
        if (Build.VERSION.SDK_INT < 29) return -1;
        PowerManager manager = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        return manager == null ? -1 : manager.getCurrentThermalStatus();
    }

    private JSONObject failure(Exception exception) {
        if (!adb.isConnected()) authorized = false;
        if (exception instanceof ConnectException) {
            setMessage("boost.connectUnavailable", "Local ADB on port 5555 is unavailable. Set up debugging first.");
        } else if (exception instanceof SocketTimeoutException) {
            setMessage("boost.timeout", "ADB did not respond. Accept the debugging prompt in the headset and reconnect.");
        } else if (exception instanceof BoostException) {
            messageCode = ((BoostException) exception).code;
            message = exception.getMessage();
            messageParams = new JSONObject();
            messageDetailCode = "";
            messageDetailParams = new JSONObject();
        } else {
            setMessage("boost.error", "Could not change CPU/GPU settings.");
            if (exception.getMessage() != null) message += " " + exception.getMessage();
        }
        return result(false, null);
    }

    private JSONObject result(boolean ok, Snapshot snapshot) {
        JSONObject result = new JSONObject();
        try {
            result.put("ok", ok);
            result.put("connected", authorized && adb.isConnected());
            result.put("authorized", authorized && adb.isConnected());
            result.put("state", authorized && adb.isConnected() ? "connected" : connection.getBoolean("paired", false) ? "paired" : "setup_required");
            result.put("message", message);
            result.put("messageCode", messageCode);
            result.put("messageParams", messageParams);
            result.put("messageDetailCode", messageDetailCode);
            result.put("messageDetailParams", messageDetailParams);
            result.put("notice", LocaleText.text(context, "boost.notice", NOTE));
            result.put("scope", "headset");
            result.put("model", Build.MODEL);
            result.put("thermalStatus", thermalStatus());
            result.put("canRestore", saved.getBoolean("active", false) || "1".equals(lastGameState.optString("journal")) || "1".equals(lastGameState.optString("running")));
            result.put("profile", saved.getString("profile", "default"));
            result.put("cpuLevel", snapshot == null ? JSONObject.NULL : snapshot.cpu);
            result.put("gpuLevel", snapshot == null ? JSONObject.NULL : snapshot.gpu);
            result.put("valuesVerified", snapshot != null);
            result.put("requiresLegacyAdbSetup", false);
            result.put("supportsWirelessPairing", Build.VERSION.SDK_INT >= 30);
            result.put("wirelessSettingsAvailable", developerSettingsAvailable());
            result.put("wirelessSettingsVerified", false);
            result.put("transport", authorized && adb.isConnected() ? transport : "none");
            result.put("wirelessPaired", connection.getBoolean("paired", false));
            result.put("wirelessConnectPort", connection.getInt("connect_port", 0));
            result.put("game", snapshot == null ? lastGameState : snapshot.game);
            result.put("gameStateVerified", snapshot != null);
            result.put("supportsGameProfiles", true);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        return result;
    }

    /** A detected exported developer page is not proof it exposes wireless debugging. */
    private boolean developerSettingsAvailable() {
        try {
            android.content.pm.ActivityInfo info = context.getPackageManager().getActivityInfo(
                new android.content.ComponentName("com.android.settings", "com.android.settings.Settings$DevelopmentSettingsDashboardActivity"), 0);
            return info.exported && info.enabled;
        } catch (android.content.pm.PackageManager.NameNotFoundException ignored) { return false; }
    }

    @Override public synchronized void close() {
        adb.close();
        authorized = false;
    }

    private void setMessage(String key, String fallback) {
        messageCode = key;
        message = LocaleText.text(context, key, fallback);
        messageParams = new JSONObject();
        messageDetailCode = "";
        messageDetailParams = new JSONObject();
    }

    private BoostException problem(String key, String fallback) {
        return new BoostException(key, LocaleText.text(context, key, fallback));
    }

    private static final class BoostException extends IOException {
        final String code;
        BoostException(String code, String message) { super(message); this.code = code; }
    }

    private static final class Snapshot {
        final String bootId;
        final String cpu;
        final String gpu;
        final JSONObject game;
        Snapshot(String bootId, String cpu, String gpu, JSONObject game) {
            this.bootId = bootId; this.cpu = cpu; this.gpu = gpu; this.game = game;
        }
    }
}
