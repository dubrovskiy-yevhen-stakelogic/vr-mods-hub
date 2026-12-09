package org.vrmods.hub.core;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import org.vrmods.hub.LocaleText;

public final class UpdateService extends Service {
    static final String ACTION_DOWNLOAD = "org.vrmods.hub.DOWNLOAD";
    static final String ACTION_INSTALL = "org.vrmods.hub.INSTALL";
    private static final String CHANNEL = "mod_updates";
    private static final int DOWNLOAD_ID = 42;
    @Override public IBinder onBind(Intent intent) { return null; }
    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        channels(this);
        startForeground(DOWNLOAD_ID, notification(this, LocaleText.text(this, "notification.title", "Mod update"), LocaleText.text(this, "notification.preparing", "Preparing the file…"), -1).build());
        if (intent == null) { stopSelf(); return START_NOT_STICKY; }
        String id = intent.getStringExtra("id");
        if (id == null) { stopSelf(); return START_NOT_STICKY; }
        if (ACTION_DOWNLOAD.equals(intent.getAction())) HubEngine.get(this).beginDownload(id);
        else if (ACTION_INSTALL.equals(intent.getAction())) HubEngine.get(this).beginInstall(id);
        else stopSelf();
        return START_NOT_STICKY;
    }
    private static void channels(Context context) {
        NotificationChannel channel = new NotificationChannel(CHANNEL, LocaleText.text(context, "notification.channel", "Mod updates"), NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(LocaleText.text(context, "notification.channelDescription", "APK downloads and system installation confirmation"));
        context.getSystemService(NotificationManager.class).createNotificationChannel(channel);
    }
    private static Notification.Builder notification(Context context, String title, String text, int progress) {
        channels(context);
        Intent launch = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
        Notification.Builder builder = new Notification.Builder(context, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title).setContentText(text).setOnlyAlertOnce(true).setOngoing(true);
        if (launch != null) builder.setContentIntent(PendingIntent.getActivity(context, 42, launch, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        if (progress >= 0) builder.setProgress(100, progress, false); else builder.setProgress(100, 0, true);
        return builder;
    }
    static void progress(Context context, int progress) {
        String text = LocaleText.text(context, "notification.progress", "Downloaded") + " " + progress + "%";
        context.getSystemService(NotificationManager.class).notify(DOWNLOAD_ID, notification(context, LocaleText.text(context, "notification.downloading", "Downloading mod"), text, progress).build());
    }
    static void finish(Context context) { context.stopService(new Intent(context, UpdateService.class)); }
    @Override public void onTimeout(int startId, int foregroundServiceType) {
        HubEngine.get(this).cancel();
        stopSelf();
    }
    @Override public void onDestroy() { stopForeground(STOP_FOREGROUND_REMOVE); super.onDestroy(); }
    static void showConfirmation(Context context, String id, Intent confirm) {
        channels(context);
        // Re-enter Hub so the original base and mod revision are checked again before opening the installer.
        Intent launch = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
        if (launch == null) return;
        launch.putExtra("confirmModId", id).putExtra("openTab", "updates");
        PendingIntent pending = PendingIntent.getActivity(context, id.hashCode(), launch, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(context, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(LocaleText.text(context, "notification.confirmTitle", "Confirm mod installation"))
                .setContentText(LocaleText.text(context, "notification.confirmBody", "Select to open the Quest installer"))
                .setContentIntent(pending).setAutoCancel(true).build();
        context.getSystemService(NotificationManager.class).notify("install", id.hashCode(), notification);
    }
    /** Posted once by PackageReplacedReceiver after the Hub replaced itself. */
    static void showSelfUpdated(Context context, String version) {
        try {
            channels(context);
            Intent launch = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
            Notification.Builder builder = new Notification.Builder(context, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle(LocaleText.text(context, "notification.selfUpdatedTitle", "VR Mods Hub updated"))
                    .setContentText(LocaleText.text(context, "notification.selfUpdatedBody", "Version {version} is installed").replace("{version}", version))
                    .setAutoCancel(true);
            if (launch != null) builder.setContentIntent(PendingIntent.getActivity(context, 43, launch, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
            context.getSystemService(NotificationManager.class).notify("self-update", 1, builder.build());
        } catch (RuntimeException notificationsUnavailable) { }
    }
    static void clearConfirmation(Context context, String id) { context.getSystemService(NotificationManager.class).cancel("install", id.hashCode()); }
}
