package org.vrmods.hub.boost;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputFilter;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import org.json.JSONArray;
import org.json.JSONObject;
import org.vrmods.hub.LocaleText;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Native setup dialogs and a single worker own all BoostController access. */
public final class BoostUi implements AutoCloseable {
    private final Activity activity;
    private final BoostController controller;
    private final Consumer<JSONObject> state;
    private final Consumer<String> message;
    private final SharedPreferences profiles;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicBoolean working = new AtomicBoolean();
    private volatile boolean closed;
    private JSONObject lastState = new JSONObject();
    private AlertDialog dialog;
    private int pairingPort, connectPort;

    public BoostUi(Activity activity, BoostController controller, Consumer<JSONObject> state, Consumer<String> message) {
        this.activity = activity; this.controller = controller; this.state = state; this.message = message;
        profiles = activity.getSharedPreferences("boost_game_profiles", Activity.MODE_PRIVATE);
    }

    /** True means this helper recognized the action, including rejected busy actions. */
    public boolean handle(String action, String argument) {
        if (closed) return false;
        switch (action == null ? "" : action) {
            case "boostConnect": case "boost.connect": execute(controller::connect, null); return true;
            case "boostStatus": case "boost.status": execute(controller::status, null); return true;
            case "boostRestore": case "boost.restore": execute(controller::restore, null); return true;
            case "boostApply": case "boost.profile": execute(() -> controller.apply(argument), null); return true;
            case "boost.wizard": ui(() -> openWizard(null)); return true;
            case "boost.pair": ui(this::pairDialog); return true;
            case "boost.wirelessConnect": ui(this::connectDialog); return true;
            case "boost.discover": execute(controller::discoverWireless, this::discoveryDialog); return true;
            case "boost.settings": ui(this::openSettings); return true;
            case "boost.stopGame": execute(controller::stopGameProfile, null); return true;
            case "boost.migrateRdr": ui(this::migrationDialog); return true;
            case "boost.gameProfile":
                String[] fields = argument == null ? new String[0] : argument.split("\\|", -1);
                if (fields.length == 2 && validId(fields[0])) ui(() -> profileDialog(fields[0], fields[1]));
                return true;
            default: return false;
        }
    }

    public boolean busy() { return working.get(); }

    /** The guided connect window (no ports, no PC). {@code after} runs on the Activity thread once the shell is connected. */
    public void openWizard(Runnable after) {
        if (!readyForDialog()) return;
        new SetupWizard(activity, controller, this::t, this::openSettings, () -> {
            if (!alive()) return;
            // the follow-up (a boosted RDR start) runs its own worker action; a status refresh first would make it 'busy'
            if (after != null) after.run(); else execute(controller::status, null);
        }).show();
    }

    public String profile(String id) {
        if (!validId(id)) return "default";
        if ("rdr1".equals(id)) return "rdr"; // RDR always starts boosted
        if ("gta4-quest".equals(id)) return "gta4"; // so does GTA IV
        String value = profiles.getString(id, "default");
        return "balanced".equals(value) || "high".equals(value) || "rdr".equals(value) ? value : "default";
    }

    /** Launch is called on the Activity thread only after the selected profile is prepared. */
    public void launchProfile(String id, String packageName, Runnable launch) {
        if (!validId(id)) return;
        if (GameProfileManager.isRdr(packageName)) { launchRdr(packageName, launch, true); return; }
        if (GameProfileManager.isGta4(packageName)) { launchGta4(packageName, launch, true); return; }
        execute(() -> controller.prepareGame(packageName, profile(id)), result -> {
            if (result.optBoolean("ok")) launch.run();
            else message.accept(result.optString("message", t("boost.gameStartFailed", "The game profile could not start. Reconnect and restore before trying again.")));
        });
    }

    /** RDR: never without the boost. No connection yet: the setup window, then the boosted start. */
    private void launchRdr(String packageName, Runnable launch, boolean mayConnect) {
        execute(() -> controller.prepareRdrBoost(packageName), result -> {
            if (result.optBoolean("ok")) { launch.run(); return; }
            if (mayConnect && result.optBoolean("needsConnection")) {
                message.accept(t("boost.rdrNeedsConnection", "RDR VR starts only with the GPU boost. Connect this headset once, then the game starts by itself."));
                openWizard(() -> launchRdr(packageName, launch, false));
                return;
            }
            message.accept(result.optString("message", t("boost.gameStartFailed", "The game profile could not start. Reconnect and restore before trying again.")));
        });
    }

    /** GTA IV: the same rule as RDR. The boost waits in the background while the game asks for its disc. */
    private void launchGta4(String packageName, Runnable launch, boolean mayConnect) {
        execute(() -> controller.prepareGta4Boost(packageName), result -> {
            if (result.optBoolean("ok")) { launch.run(); return; }
            if (mayConnect && result.optBoolean("needsConnection")) {
                message.accept(t("boost.gta4NeedsConnection", "GTA IV VR starts only with the GPU boost. Connect this headset once, then the game starts by itself."));
                openWizard(() -> launchGta4(packageName, launch, false));
                return;
            }
            message.accept(result.optString("message", t("boost.gameStartFailed", "The game profile could not start. Reconnect and restore before trying again.")));
        });
    }

    private interface Operation { JSONObject run(); }
    private void execute(Operation operation, Consumer<JSONObject> after) {
        if (closed) return;
        if (!working.compareAndSet(false, true)) { ui(() -> message.accept(t("boost.uiBusy", "Wait for the current performance action to finish."))); return; }
        ui(this::publish);
        worker.execute(() -> {
            JSONObject result;
            try { result = operation.run(); }
            catch (RuntimeException exception) {
                result = new JSONObject();
                try { result.put("ok", false).put("message", t("boost.error", "Could not change CPU/GPU settings.")); } catch (Exception ignored) { }
            }
            JSONObject completed = result;
            main.post(() -> {
                working.set(false);
                if (!alive()) return;
                lastState = completed;
                if (completed.optInt("wirelessConnectPort", 0) > 0) connectPort = completed.optInt("wirelessConnectPort");
                publish();
                if (after != null) after.accept(completed);
            });
        });
    }

    private void publish() {
        if (!alive()) return;
        try {
            JSONObject copy = new JSONObject(lastState.toString());
            copy.put("busy", working.get());
            state.accept(copy);
        } catch (Exception ignored) { }
    }

    private void pairDialog() {
        if (!readyForDialog()) return;
        LinearLayout layout = form();
        EditText port = number(layout, t("boost.uiPairPort", "Pairing port"), pairingPort);
        EditText code = number(layout, t("boost.uiPairCode", "Six-digit pairing code"), 0);
        code.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        code.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        final AlertDialog own = new AlertDialog.Builder(activity).setTitle(t("boost.uiPairTitle", "Pair wireless debugging"))
            .setMessage(t("boost.uiPairHelp", "Keep the system pairing-code dialog open. Enter its port and code here. The connection port is different."))
            .setView(layout).setNegativeButton(t("boost.uiCancel", "Cancel"), null)
            .setPositiveButton(t("boost.uiPair", "Pair"), null).create();
        dialog = own;
        own.setOnShowListener(ignored -> {
            if (!alive() || dialog != own || !own.isShowing()) return;
            own.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                if (!alive() || dialog != own || !own.isShowing()) return;
                int selected = port(port);
                String digits = code.getText().toString().trim();
                if (selected == 0) return;
                if (!digits.matches("[0-9]{6}")) { code.setError(t("boost.uiCodeInvalid", "Enter exactly six digits")); return; }
                pairingPort = selected;
                code.setText("");
                own.dismiss();
                execute(() -> controller.pair(selected, digits), result -> {
                    if (result.optBoolean("ok")) connectDialog();
                    else message.accept(result.optString("message", t("boost.pairingFailed", "Pairing failed. Keep the pairing-code dialog open and check its port and six-digit code.")));
                });
            });
        });
        own.show();
    }

    private void connectDialog() {
        if (!readyForDialog()) return;
        LinearLayout layout = form();
        EditText port = number(layout, t("boost.uiConnectPort", "Connection port"), connectPort);
        final AlertDialog own = new AlertDialog.Builder(activity).setTitle(t("boost.uiConnectTitle", "Connect wireless debugging"))
            .setMessage(t("boost.uiConnectHelp", "Use the port on the main Wireless debugging page, not the pairing-code dialog."))
            .setView(layout).setNegativeButton(t("boost.uiCancel", "Cancel"), null)
            .setPositiveButton(t("boost.uiConnect", "Connect"), null).create();
        dialog = own;
        own.setOnShowListener(ignored -> {
            if (!alive() || dialog != own || !own.isShowing()) return;
            own.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                if (!alive() || dialog != own || !own.isShowing()) return;
                int selected = port(port);
                if (selected == 0) return;
                connectPort = selected;
                own.dismiss();
                execute(() -> controller.connectWireless(selected), null);
            });
        });
        own.show();
    }

    private void discoveryDialog(JSONObject result) {
        ArrayList<String> labels = new ArrayList<>();
        ArrayList<Integer> ports = new ArrayList<>();
        ArrayList<Boolean> pairing = new ArrayList<>();
        for (String field : new String[]{"connectPorts", "pairingPorts"}) {
            JSONArray values = result.optJSONArray(field);
            boolean isPairing = "pairingPorts".equals(field);
            for (int index = 0; values != null && index < values.length(); index++) {
                int port = values.optInt(index);
                if (port < 1024 || port > 65535) continue;
                labels.add((isPairing ? t("boost.uiPairPort", "Pairing port") : t("boost.uiConnectPort", "Connection port")) + ": " + port);
                ports.add(port); pairing.add(isPairing);
            }
        }
        if (labels.isEmpty()) {
            message.accept(t("boost.uiDiscoveryEmpty", "No local ports found. Enable Wireless debugging, or enter its port manually."));
            return;
        }
        dismissDialog();
        dialog = new AlertDialog.Builder(activity).setTitle(t("boost.uiDiscoveryTitle", "Local debugging ports"))
            .setItems(labels.toArray(new String[0]), (d, selected) -> {
                if (pairing.get(selected)) { pairingPort = ports.get(selected); pairDialog(); }
                else { connectPort = ports.get(selected); connectDialog(); }
            }).setNegativeButton(t("boost.uiCancel", "Cancel"), null).show();
    }

    private void profileDialog(String id, String packageName) {
        if (!readyForDialog()) return;
        String[] values = GameProfileManager.isRdr(packageName) ? new String[]{"default","balanced","high","rdr"} : new String[]{"default","balanced","high"};
        ArrayList<String> labels = new ArrayList<>();
        labels.add(t("boost.uiProfileDefault", "Use game settings"));
        labels.add(t("boost.uiProfileBalanced", "Balanced — CPU 4 / GPU 3"));
        labels.add(t("boost.uiProfileHigh", "Performance — CPU 5 / GPU 5"));
        if (values.length == 4) labels.add(t("boost.uiProfileRdr", "RDR requests — CPU up to 8 / GPU up to 7"));
        int selected = 0;
        for (int i = 0; i < values.length; i++) if (values[i].equals(profile(id))) selected = i;
        int[] choice = {selected};
        dialog = new AlertDialog.Builder(activity).setTitle(t("boost.uiProfileTitle", "Profile for this game"))
            .setSingleChoiceItems(labels.toArray(new String[0]), selected, (d, which) -> choice[0] = which)
            .setNegativeButton(t("boost.uiCancel", "Cancel"), null)
            .setPositiveButton(t("boost.uiSave", "Save"), (d, which) -> {
                profiles.edit().putString(id, values[choice[0]]).apply();
                publish();
                message.accept(t("boost.uiProfileSaved", "Profile saved. It is applied when you launch this game from Hub."));
            }).show();
    }

    private void migrationDialog() {
        if (!readyForDialog()) return;
        dialog = new AlertDialog.Builder(activity).setTitle(t("boost.uiMigrateTitle", "Use Hub for RDR boost"))
            .setMessage(t("boost.uiMigrateHelp", "Stop the known legacy RDR helper and let it restore its settings? The file stays on the headset. Then select the RDR profile and launch the game from Hub."))
            .setNegativeButton(t("boost.uiCancel", "Cancel"), null)
            .setPositiveButton(t("boost.uiMigrate", "Stop legacy helper"), (d, which) -> execute(controller::migrateRdrBooster, null)).show();
    }

    private void openSettings() {
        if (!readyForDialog()) return;
        // Horizon OS relays the implicit Settings actions to the Quest panel (General). The App info page of the Android
        // Settings app itself opens explicitly, and its OPEN button starts the full Android settings list (About headset >
        // Build number, System > Developer options > Wireless debugging) - the path Quest Games Optimizer uses too.
        android.net.Uri self = android.net.Uri.parse("package:com.android.settings");
        // once developer options are unlocked, their page opens directly (scrolled to Wireless debugging)
        if (Settings.Global.getInt(activity.getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1) {
            try {
                activity.startActivity(beside(new Intent().setComponent(new ComponentName("com.android.settings", "com.android.settings.Settings$DevelopmentSettingsDashboardActivity"))
                        .putExtra(":settings:fragment_args_key", "toggle_adb_wireless")));
                return;
            } catch (RuntimeException fallBack) { }
        }
        try {
            activity.startActivity(beside(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, self)
                    .setComponent(new ComponentName("com.android.settings", "com.android.settings.applications.InstalledAppDetails"))));
        } catch (RuntimeException exception) {
            try { activity.startActivity(beside(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, self))); }
            catch (RuntimeException missing) { message.accept(t("boost.uiSettingsMissing", "Android settings could not be opened on this headset.")); }
        }
    }

    /**
     * Settings in their own window next to the Hub: in the Hub's task they replaced the Hub panel, the player had to close
     * them to come back, and closing them closed the pairing-code window (the pairing then fails).
     */
    private static Intent beside(Intent intent) {
        return intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK | Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT);
    }

    private LinearLayout form() {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (24 * activity.getResources().getDisplayMetrics().density);
        layout.setPadding(padding, 0, padding, 0);
        return layout;
    }
    private EditText number(LinearLayout layout, String hint, int value) {
        EditText input = new EditText(activity);
        input.setHint(hint); input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setSingleLine(true); input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(5)});
        if (value > 0) input.setText(Integer.toString(value));
        layout.addView(input);
        return input;
    }
    private int port(EditText input) {
        try {
            int value = Integer.parseInt(input.getText().toString().trim());
            AdbPairingClient.validatePort(value); return value;
        } catch (IllegalArgumentException exception) { input.setError(t("boost.uiPortInvalid", "Enter a port from 1024 to 65535")); return 0; }
    }
    private boolean readyForDialog() {
        if (!alive()) return false;
        if (working.get()) { message.accept(t("boost.uiBusy", "Wait for the current performance action to finish.")); return false; }
        dismissDialog(); return true;
    }
    private boolean validId(String id) { return id != null && id.matches("[a-z0-9-]{1,64}"); }
    private String t(String key, String fallback) { return LocaleText.text(activity, key, fallback); }
    private boolean alive() { return !closed && !activity.isFinishing() && !activity.isDestroyed(); }
    private void ui(Runnable action) { main.post(() -> { if (alive()) action.run(); }); }
    private void dismissDialog() { if (dialog != null) { dialog.dismiss(); dialog = null; } }

    @Override public void close() {
        if (closed) return;
        closed = true;
        dismissDialog();
        worker.execute(controller::close);
        worker.shutdown();
    }
}
