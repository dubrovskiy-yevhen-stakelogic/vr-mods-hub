package org.vrmods.hub.game;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import android.os.PowerManager;
import org.vrmods.hub.LocaleText;
import org.vrmods.hub.build.GameJob;
import org.vrmods.hub.build.Journal;
import org.vrmods.hub.build.ShellBackend;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs RDR1 game jobs (docs/GAME-BUILD-PACK.md 9) in the foreground with a partial wake lock. Started by the UI, by
 * InstallResultReceiver after a package result, or by the device tests with {@code GAME_JOB_RESUME}. One job thread;
 * a second start for the same run only re-checks it after the first one returns.
 */
public final class GameJobService extends Service {
    /** Test seam: device instrumentation sets an InstrumentationShell here by reflection (static, non-final). */
    static volatile ShellBackend shellOverride;
    static final String CHANNEL = "game_jobs";
    static final int ID = 47, RESULT_ID = 48;
    private static final long WAKE_LIMIT = 6 * 3600_000L;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicInteger queued = new AtomicInteger();

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(ID, notification(this, LocaleText.text(this, "rdr.step.running", "Preparing RDR1 VR…"), 0, 0, true));
        String runId = intent == null ? null : intent.getStringExtra("runId");
        if (runId == null) runId = GameJobs.get(this).activeRunId();
        boolean user = intent != null && intent.getBooleanExtra("user", false);
        if (!Journal.validRunId(runId)) { if (queued.get() == 0) stopSelf(startId); return START_NOT_STICKY; }
        final String run = runId;
        queued.incrementAndGet();
        worker.execute(() -> {
            try { runJob(run, user); }
            finally { if (queued.decrementAndGet() == 0) stopSelf(startId); }
        });
        return START_NOT_STICKY;
    }

    private void runJob(String runId, boolean user) {
        GameJobs jobs = GameJobs.get(this);
        PowerManager.WakeLock lock = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vrmods:rdr-job");
        lock.setReferenceCounted(false);
        lock.acquire(WAKE_LIMIT);
        GameJob.Outcome outcome = null;
        jobs.running(runId, true);
        try { outcome = new GameJob(jobs.env(), runId).run(user); }
        catch (Exception | LinkageError error) { outcome = null; }
        finally {
            try { lock.release(); } catch (RuntimeException ignored) { }
            jobs.running(runId, false);
            result(runId, outcome);
        }
    }

    /** A lasting notification once the job stops: done, failed, or what it waits for. */
    private void result(String runId, GameJob.Outcome outcome) {
        String key, fallback;
        try {
            Journal j = Journal.load(jobsEnvDir(runId));
            if (outcome == GameJob.Outcome.DONE) { key = "rdr.done"; fallback = "RDR1 VR is installed."; }
            else if (outcome == GameJob.Outcome.FAILED || outcome == GameJob.Outcome.CANCELLED) { key = "rdr.stopped"; fallback = "RDR1 setup stopped. Your game was not changed."; }
            else if (j.folderMissing()) { key = "rdr.wait.GAME_FIRST_START_AGAIN"; fallback = "The Hub still cannot find the game's data folder. Your saves are safe. Open Hub to continue."; }
            else if (!j.waiting().isEmpty()) { key = "rdr.wait." + j.waiting(); fallback = "RDR1 setup is waiting. Open Hub to continue."; }
            else { key = "rdr.finishCard"; fallback = "RDR1 setup is not finished. Open Hub to continue."; }
        } catch (Exception unreadable) { key = "rdr.finishCard"; fallback = "RDR1 setup is not finished. Open Hub to continue."; }
        post(this, RESULT_ID, LocaleText.text(this, key, fallback));
    }
    private java.io.File jobsEnvDir(String runId) { return GameJobs.get(this).env().runDir(runId); }

    @Override public void onTimeout(int startId, int fgsType) { stopSelf(); } // the journal resumes later
    @Override public void onDestroy() { stopForeground(STOP_FOREGROUND_REMOVE); super.onDestroy(); }

    // ------------------------------------------------------------------ notifications

    static void progress(Context context, String phase, long done, long total) {
        try {
            String text = LocaleText.text(context, "rdr.phase." + phase.replaceAll(":.*", ""), "Preparing RDR1 VR…");
            int max = total > 0 ? 1000 : 0, value = total > 0 ? (int) Math.min(1000, done * 1000 / total) : 0;
            context.getSystemService(NotificationManager.class).notify(ID, notification(context, text, max, value, true));
        } catch (RuntimeException ignored) { }
    }

    static void post(Context context, int id, String text) {
        try { context.getSystemService(NotificationManager.class).notify(id, notification(context, text, 0, 0, false)); }
        catch (RuntimeException ignored) { }
    }

    static Notification notification(Context context, String text, int max, int value, boolean ongoing) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, LocaleText.text(context, "notification.gameTitle", "RDR1 VR setup"), NotificationManager.IMPORTANCE_LOW));
        Notification.Builder builder = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(ongoing ? android.R.drawable.stat_sys_download : android.R.drawable.stat_sys_download_done)
                .setContentTitle(LocaleText.text(context, "notification.gameTitle", "RDR1 VR setup")).setContentText(text)
                .setOngoing(ongoing).setOnlyAlertOnce(true).setAutoCancel(!ongoing);
        if (ongoing) builder.setProgress(max, value, max == 0);
        Intent launch = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
        if (launch != null) builder.setContentIntent(PendingIntent.getActivity(context, ID, launch, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        return builder.build();
    }
}
