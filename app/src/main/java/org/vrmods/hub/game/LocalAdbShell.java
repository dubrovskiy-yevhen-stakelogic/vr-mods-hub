package org.vrmods.hub.game;

import android.content.Context;
import org.vrmods.hub.boost.BoostController;
import org.vrmods.hub.build.ShellBackend;
import java.io.IOException;

/**
 * Production {@link ShellBackend}: the Hub's own local ADB connection (uid 2000) from the Performance page
 * (LocalAdbClient, 10 s / 64 KiB per command). {@link #available()} never shows a prompt: it uses the open connection,
 * or reconnects the encrypted wireless debugging port that the player confirmed before.
 */
public final class LocalAdbShell implements ShellBackend {
    private static LocalAdbShell instance;
    private final Context context;

    private LocalAdbShell(Context context) { this.context = context.getApplicationContext(); }
    public static synchronized LocalAdbShell get(Context context) {
        if (instance == null) instance = new LocalAdbShell(context);
        return instance;
    }

    @Override public String name() { return "local-adb"; }
    /** Worker threads only (a wireless reconnect can take a few seconds). */
    @Override public boolean available() {
        try { return BoostController.shared(context).gameShellReady(true); } catch (RuntimeException e) { return false; }
    }
    /** The UI's cheap check: an open connection only, no reconnect. */
    public boolean connectedNow() {
        try { return BoostController.shared(context).gameShellReady(false); } catch (RuntimeException e) { return false; }
    }
    @Override public Result run(String command) throws IOException {
        String raw = BoostController.shared(context).gameShell(ShellBackend.wrap(command));
        return ShellBackend.parse(raw);
    }
    @Override public void close() { }
}
