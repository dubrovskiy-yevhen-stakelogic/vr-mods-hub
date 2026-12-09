package org.vrmods.hub.background;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import org.json.JSONObject;
import org.vrmods.hub.core.HubEngine;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Uses the engine without replacing its Activity listener or starting transfers. */
public final class UpdateCheckJob extends JobService {
    private static final long TIMEOUT_MS = 2L * 60 * 1000;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService initialization = Executors.newSingleThreadExecutor();
    private JobParameters active;
    private HubEngine engine;
    private long started;
    private long previousCheck;
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (active == null) return;
            if (!BackgroundChecks.enabled(UpdateCheckJob.this)) { finish(false); return; }
            if (SystemClock.elapsedRealtime() - started >= TIMEOUT_MS) { finish(true); return; }
            JSONObject snapshot = engine.snapshot();
            if (snapshot.optBoolean("busy")) { handler.postDelayed(this, 1000); return; }
            boolean fresh = snapshot.optLong("lastChecked") > previousCheck;
            if (fresh) BackgroundChecks.notifyUpdates(UpdateCheckJob.this, snapshot);
            finish(!fresh);
        }
    };

    @Override public boolean onStartJob(JobParameters parameters) {
        if (!BackgroundChecks.enabled(this)) return false;
        if(org.vrmods.hub.personal.PersonalUpdates.get(this).busy())return false;
        active = parameters;
        started = SystemClock.elapsedRealtime();
        handler.postDelayed(() -> { if (active == parameters) finish(true); }, TIMEOUT_MS);
        // Cold engine construction can inspect downloaded APK files. Keep disk
        // work out of the JobService main-thread callback to avoid an ANR.
        initialization.execute(() -> {
            try {
                HubEngine ready = HubEngine.get(getApplicationContext());
                handler.post(() -> {
                    if (active != parameters) return;
                    engine = ready;
                    JSONObject snapshot = engine.snapshot();
                    previousCheck = snapshot.optLong("lastChecked");
                    if (snapshot.optBoolean("busy")) { finish(true); return; }
                    engine.refresh();
                    handler.postDelayed(poll, 1000);
                });
            } catch (RuntimeException unavailable) {
                handler.post(() -> { if (active == parameters) finish(true); });
            }
        });
        return true;
    }

    private void finish(boolean retry) {
        handler.removeCallbacksAndMessages(null);
        JobParameters parameters = active;
        active = null;
        if (parameters != null) jobFinished(parameters, retry && BackgroundChecks.enabled(this));
    }

    @Override public boolean onStopJob(JobParameters parameters) {
        handler.removeCallbacksAndMessages(null);
        active = null;
        // The shared engine may also be serving the UI. Do not cancel its work.
        // There are no job-owned transfers, timers, listeners or sockets left.
        return BackgroundChecks.enabled(this);
    }

    @Override public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        active = null;
        initialization.shutdown();
        super.onDestroy();
    }
}
