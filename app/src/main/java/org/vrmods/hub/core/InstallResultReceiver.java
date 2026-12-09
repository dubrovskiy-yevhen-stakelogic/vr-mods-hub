package org.vrmods.hub.core;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class InstallResultReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (HubEngine.ACTION_GAME_OP_RESULT.equals(action)) {
            // Game-job install/uninstall: package-op.json is written first, then the job is resumed (docs/GAME-BUILD-PACK.md 9.4).
            String runId = HubEngine.get(context).gameOpResult(intent);
            if (runId == null) return;
            try {
                context.startForegroundService(new Intent(HubEngine.ACTION_GAME_JOB_RESUME)
                        .setClassName(context, "org.vrmods.hub.game.GameJobService").putExtra("runId", runId));
            } catch (RuntimeException notAllowedOrMissing) {
                // The job also polls package-op.json every second while it waits, and on resume.
            }
            return;
        }
        if (!"org.vrmods.hub.INSTALL_RESULT".equals(action)) return;
        String id = intent.getStringExtra("hubModId");
        if (id != null) HubEngine.get(context).installResult(id, intent);
    }
}
