package org.vrmods.hub.core;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import org.vrmods.hub.background.BackgroundChecks;

/** MY_PACKAGE_REPLACED: finishes a Hub self-update (docs/RDR1 design 1.3). Not exported; only the system sends it. */
public final class PackageReplacedReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) return;
        Context app = context.getApplicationContext();
        PendingResult result = goAsync();
        new Thread(() -> {
            try {
                String version = HubEngine.onSelfReplaced(app);
                if (version != null) UpdateService.showSelfUpdated(app, version);
                // The periodic job is persisted, but re-arming it is cheap and covers a cleared schedule.
                BackgroundChecks.schedule(app);
            } catch (RuntimeException ignored) {
            } finally { result.finish(); }
        }, "hub-replaced").start();
    }
}
