package org.vrmods.hub.game;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import org.vrmods.hub.LocaleText;

/**
 * BOOT_COMPLETED: an unfinished RDR1 job is announced with a notification that opens the Hub ("Finish RDR1 setup").
 * The job is not started from boot (Android 15 does not allow a dataSync foreground service from BOOT_COMPLETED,
 * and an install needs the player anyway).
 */
public final class GameJobBootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        Context app = context.getApplicationContext();
        if (GameJobs.get(app).activeRunId() == null) return;
        GameJobService.post(app, GameJobService.RESULT_ID, LocaleText.text(app, "notification.gameResume", "RDR1 setup is not finished. Open Hub to continue."));
    }
}
