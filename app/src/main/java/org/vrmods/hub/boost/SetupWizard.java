package org.vrmods.hub.boost;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.graphics.Typeface;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputFilter;
import android.text.InputType;
import android.util.TypedValue;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.function.BiFunction;

/**
 * The guided "connect this headset" window: everything happens on the headset, no PC and no cable (the same local wireless
 * debugging Quest Games Optimizer uses). The window checks each step by itself every few seconds and tells the player the
 * one thing to do next: Wi-Fi, developer mode, the Wireless debugging switch, the pairing-code window, the six digits.
 * Ports are found by local discovery; the player never types a port. Pairing is needed once; after a headset restart only
 * the Wireless debugging switch has to be turned on again (the window then connects by itself).
 */
final class SetupWizard {
    enum Step { WIFI, UNLOCK, SWITCH, PAIR_WINDOW, CODE, CONNECTING, DONE }

    private final Activity activity;
    private final BoostController controller;
    private final BiFunction<String, String, String> text;
    private final Runnable onConnected;
    private final Runnable openSettings;
    private final Handler main = new Handler(Looper.getMainLooper());
    private AlertDialog dialog;
    private TextView stepsView, statusView;
    private EditText codeView;
    private volatile boolean open;
    private volatile Step step = Step.SWITCH;
    private volatile int pairingPort;
    private volatile String status = "";
    private volatile boolean pairingNow;
    private Thread poller;
    private long switchSince;
    private int pairMisses;
    private final java.util.Set<Integer> triedPorts = new java.util.HashSet<>();

    SetupWizard(Activity activity, BoostController controller, BiFunction<String, String, String> text, Runnable openSettings, Runnable onConnected) {
        this.activity = activity; this.controller = controller; this.text = text; this.openSettings = openSettings; this.onConnected = onConnected;
    }

    private String t(String key, String fallback) { return text.apply(key, fallback); }

    void show() {
        float density = activity.getResources().getDisplayMetrics().density;
        int pad = (int) (24 * density);
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(pad, pad / 2, pad, 0);
        TextView why = new TextView(activity);
        why.setText(t("wiz.why", "Moving the saves and the GPU boost need a debugging connection to this headset. It is set up here once, in about a minute."));
        why.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        layout.addView(why);
        stepsView = new TextView(activity);
        stepsView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        stepsView.setTypeface(Typeface.DEFAULT_BOLD);
        stepsView.setPadding(0, pad / 2, 0, pad / 3);
        layout.addView(stepsView);
        codeView = new EditText(activity);
        codeView.setHint(t("wiz.codeHint", "6 digits from the pairing window"));
        codeView.setInputType(InputType.TYPE_CLASS_NUMBER);
        codeView.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        codeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        codeView.setVisibility(View.GONE);
        layout.addView(codeView);
        statusView = new TextView(activity);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        layout.addView(statusView);
        dialog = new AlertDialog.Builder(activity).setTitle(t("wiz.title", "Connect this headset"))
                .setView(layout)
                .setNegativeButton(t("wiz.close", "Close"), null)
                .setNeutralButton(t("wiz.openSettings", "Open settings"), null)
                .setPositiveButton(t("wiz.connect", "Connect"), null)
                .create();
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnShowListener(ignored -> {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> openSettings.run());
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> submitCode());
            render();
        });
        dialog.setOnDismissListener(ignored -> { open = false; if (poller != null) poller.interrupt(); });
        open = true;
        dialog.show();
        poller = new Thread(this::poll, "hub-setup-wizard");
        poller.setDaemon(true);
        poller.start();
    }

    private void render() {
        if (!open || dialog == null) return;
        String body;
        switch (step) {
            case WIFI: body = t("wiz.step.wifi", "Connect the headset to Wi-Fi. Wireless debugging works only on Wi-Fi."); break;
            case UNLOCK: body = t("wiz.step.unlock", "1. Press OPEN SETTINGS: the App info of \"Settings\" opens.\n2. Press OPEN there: the Android settings list opens.\n3. Scroll to the very bottom, open \"About headset\".\n4. Tap \"Build number\" 7 times until \"You are now a developer\".\nThen come back to this window: it continues by itself."); break;
            case SWITCH: body = t("wiz.step.switch2", "1. Press OPEN SETTINGS: \"Developer options\" open.\n2. Scroll down to the \"Debugging\" section and tap the words \"Wireless debugging\" (not the switch).\n3. Turn on \"Use wireless debugging\" and press \"Always allow on this network\".\nThen come back to this window: it continues by itself."); break;
            case PAIR_WINDOW: body = t("wiz.step.pairWindow2", "Wireless debugging is on. Now:\n1. Press OPEN SETTINGS: \"Developer options\" open.\n2. Scroll down to the \"Debugging\" section (\"USB debugging\", then \"Wireless debugging\").\n3. Tap the words \"Wireless debugging\" (not the switch): its own page opens.\n4. On that page press \"Pair device with pairing code\" and keep the window with the 6 digits open."); break;
            case CODE: body = t("wiz.step.code", "The pairing window is found. Type the 6 digits shown in it and press CONNECT."); break;
            case CONNECTING: body = t("wiz.step.connecting", "Connecting... If the headset asks \"Allow debugging?\", press Allow."); break;
            default: body = t("wiz.step.done", "Connected. After a headset restart only the \"Wireless debugging\" switch has to be turned on again; the Hub then connects by itself."); break;
        }
        stepsView.setText(body);
        statusView.setText(status);
        boolean code = step == Step.CODE;
        codeView.setVisibility(code ? View.VISIBLE : View.GONE);
        Button connect = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        Button settings = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
        if (connect != null) { connect.setVisibility(code ? View.VISIBLE : View.GONE); connect.setEnabled(!pairingNow); }
        if (settings != null) settings.setVisibility(step == Step.UNLOCK || step == Step.SWITCH || step == Step.PAIR_WINDOW || step == Step.CODE ? View.VISIBLE : View.GONE);
        if (code && codeView.getText().length() == 0) codeView.requestFocus();
    }

    private void post(Step next, String newStatus) {
        step = next; if (newStatus != null) status = newStatus;
        main.post(this::render);
    }

    private void submitCode() {
        String digits = codeView.getText().toString().trim();
        if (!digits.matches("[0-9]{6}")) { codeView.setError(t("wiz.codeSix", "Enter exactly 6 digits")); return; }
        int port = pairingPort;
        if (port <= 0 || pairingNow) return;
        pairingNow = true;
        codeView.setText("");
        post(Step.CONNECTING, "");
        new Thread(() -> {
            try {
                boolean paired = controller.pair(port, digits).optBoolean("ok");
                if (!paired) { post(Step.CODE, t("wiz.wrongCode", "The code did not fit. It changes every time the pairing window opens: type the code shown now.")); return; }
                if (!connectAny(6)) post(Step.SWITCH, t("wiz.connectFailed", "Paired, but the connection did not open yet. Keep Wireless debugging on; the Hub keeps trying."));
            } finally { pairingNow = false; main.post(this::render); }
        }, "hub-setup-pair").start();
    }

    /** Discovers the connection port and connects; up to {@code rounds} discoveries. */
    private boolean connectAny(int rounds) {
        for (int round = 0; round < rounds && open; round++) {
            JSONArray ports = discover().optJSONArray("connectPorts");
            for (int i = 0; ports != null && i < ports.length(); i++) {
                if (controller.connectWireless(ports.optInt(i)).optBoolean("ok")) { finish(); return true; }
            }
            sleep(1500);
        }
        return false;
    }

    private JSONObject discover() {
        try { return WirelessDiscovery.discover(activity, 4000); } catch (Exception e) { return new JSONObject(); }
    }

    private void finish() {
        post(Step.DONE, "");
        main.postDelayed(() -> { if (dialog != null && dialog.isShowing()) dialog.dismiss(); onConnected.run(); }, 2500);
    }

    private void poll() {
        while (open) {
            try {
                if (pairingNow) { sleep(1000); continue; }
                if (controller.gameShellReady(false)) { finish(); return; }
                ContentResolver resolver = activity.getContentResolver();
                if (!onWifi()) { post(Step.WIFI, ""); sleep(3000); continue; }
                // Android developer options (Build number x7), not Meta's developer mode: Wireless debugging lives there
                boolean developer = Settings.Global.getInt(resolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1;
                if (!developer) { post(Step.UNLOCK, ""); sleep(2000); continue; }
                JSONObject found = discover();
                JSONArray connect = found.optJSONArray("connectPorts"), pair = found.optJSONArray("pairingPorts");
                boolean switchOn = Settings.Global.getInt(resolver, "adb_wifi_enabled", 0) == 1 || (connect != null && connect.length() > 0);
                if (!switchOn) {
                    if (switchSince == 0) switchSince = android.os.SystemClock.elapsedRealtime();
                    post(Step.SWITCH, "");
                    sleep(2000); continue;
                }
                switchSince = 0;
                android.util.Log.i("HubSetup", "discovered " + found);
                // the pairing window first: its code field must appear at once and stay while the player types
                if (pair != null && pair.length() > 0) {
                    pairMisses = 0;
                    pairingPort = pair.optInt(pair.length() - 1);
                    if (step != Step.CODE) post(Step.CODE, "");
                    sleep(1500); continue;
                }
                if (step == Step.CODE && ++pairMisses < 4) { sleep(1500); continue; } // one missed discovery is not a closed window
                pairMisses = 0;
                // paired before (a headset restart moves the port): each connection port is tried once, never in a loop
                for (int i = 0; connect != null && i < connect.length(); i++) {
                    int port = connect.optInt(i);
                    if (!open || pairingNow || !triedPorts.add(port)) continue;
                    if (controller.connectWireless(port).optBoolean("ok")) { finish(); return; }
                }
                if (step == Step.CODE) post(Step.PAIR_WINDOW, t("wiz.pairClosed", "The pairing window was closed. Open it again: \"Pair device with pairing code\"."));
                else post(Step.PAIR_WINDOW, null);
                sleep(1500);
            } catch (RuntimeException unexpected) { sleep(3000); }
        }
    }

    private boolean onWifi() {
        try {
            ConnectivityManager manager = activity.getSystemService(ConnectivityManager.class);
            if (manager == null) return true;
            for (Network network : manager.getAllNetworks()) {
                NetworkCapabilities caps = manager.getNetworkCapabilities(network);
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return true;
            }
            return false;
        } catch (RuntimeException unknown) { return true; }
    }

    private static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
}
