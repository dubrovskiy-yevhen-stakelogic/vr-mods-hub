package org.vrmods.hub.background;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import org.json.JSONArray;
import org.json.JSONObject;
import org.vrmods.hub.LocaleText;
import org.vrmods.hub.core.PersonalFeed;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/** Persistent, opt-out metadata checks. This never downloads or installs an APK. */
public final class BackgroundChecks {
    public static final int JOB_ID = 0x564d4801;
    public static final long INTERVAL_MS = 6L * 60 * 60 * 1000;
    public static final long FLEX_MS = 60L * 60 * 1000;
    private static final String PREFS = "background_checks";
    private static final String CHANNEL = "mod_update_available";
    private static final int NOTICE_ID = 103;

    private BackgroundChecks() { }

    public static boolean enabled(Context context) {
        return preferences(context).getBoolean("enabled", true);
    }

    /** Returns false if the preference could not be saved or Android rejected scheduling. */
    public static boolean configure(Context context, boolean enabled) {
        if (!preferences(context).edit().putBoolean("enabled", enabled).commit()) return false;
        return schedule(context);
    }

    /** Safe to call on each launch: an existing identical schedule is not postponed. */
    public static boolean schedule(Context context) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler == null) return false;
        if (!enabled(context)) {
            scheduler.cancel(JOB_ID);
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager != null) manager.cancel(NOTICE_ID);
            return true;
        }
        try {
            JobInfo existing = scheduler.getPendingJob(JOB_ID);
            ComponentName service = new ComponentName(context, UpdateCheckJob.class);
            if (existing != null && existing.isPeriodic() && existing.isPersisted()
                && service.equals(existing.getService())
                && existing.getIntervalMillis() == INTERVAL_MS
                && existing.getFlexMillis() == FLEX_MS
                && existing.getNetworkType() == JobInfo.NETWORK_TYPE_ANY) return true;
            JobInfo job = new JobInfo.Builder(JOB_ID, service)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(INTERVAL_MS, FLEX_MS)
                .setPersisted(true)
                .setBackoffCriteria(30L * 60 * 1000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build();
            return scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS;
        } catch (RuntimeException rejected) {
            return false;
        }
    }

    /** Returns true only when a new notification was actually submitted to Android. */
    static boolean notifyUpdates(Context context, JSONObject snapshot) {
        if (!enabled(context)) return false;
        JSONArray listed = snapshot.optJSONArray("mods");
        if (listed == null) return false;
        // The Hub self-update entry is kept out of the game list but is notified like an official APK update.
        JSONArray mods = new JSONArray();
        for (int index = 0; index < listed.length(); index++) mods.put(listed.opt(index));
        if (snapshot.optJSONObject("hub") != null) mods.put(snapshot.optJSONObject("hub"));
        SharedPreferences prefs = preferences(context);
        List<JSONObject> updates = new ArrayList<>();
        List<String> tokens = new ArrayList<>();
        boolean hasNew = false;
        for (int index = 0; index < mods.length(); index++) {
            JSONObject mod = mods.optJSONObject(index);
            if (mod == null) continue;
            boolean personal=PersonalFeed.isNotifiable(mod);
            if (!personal && !isActionable(mod.optBoolean("installed"), mod.optBoolean("canDownload"),
                mod.optString("status"), mod.optString("updatePolicy", "apk"), mod.optString("channel"),
                mod.optBoolean("releaseCached", true))) continue;
            String id = mod.optString("id");
            if (!id.matches("[a-z0-9_-]{1,50}")) continue;
            String token = personal ? mod.optString("personalReleaseToken") : releaseToken(id, mod.optString("latestVersion"), mod.optString("assetDigest"), mod.optString("assetUrl"));
            if (token == null) continue;
            updates.add(mod);
            tokens.add(token);
            if (!token.equals(prefs.getString("notified." + id, ""))) hasNew = true;
        }
        if (updates.isEmpty()) {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager != null) manager.cancel(NOTICE_ID);
            return false;
        }
        if (!hasNew) return false;
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) return false;
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null || !manager.areNotificationsEnabled()) return false;
        try {
            NotificationChannel channel = new NotificationChannel(CHANNEL,
                LocaleText.text(context, "background.channelTitle", "New mod versions"), NotificationManager.IMPORTANCE_DEFAULT);
            channel.setDescription(LocaleText.text(context, "background.channelDescription", "New official APK releases for installed mods"));
            manager.createNotificationChannel(channel);
            NotificationChannel actual = manager.getNotificationChannel(CHANNEL);
            if (actual == null || actual.getImportance() == NotificationManager.IMPORTANCE_NONE) return false;
            Intent open = new Intent().setClassName(context, "org.vrmods.hub.MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("openTab", "updates");
            PendingIntent pending = PendingIntent.getActivity(context, NOTICE_ID, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.InboxStyle detail = new Notification.InboxStyle();
            for (int index = 0; index < updates.size() && index < 6; index++) {
                JSONObject mod = updates.get(index);
                detail.addLine(clip(mod.optString("title"), 70) + " · " + clip(mod.optBoolean("personalAvailable")?mod.optString("personalReleaseVersion"):mod.optString("latestVersion"), 32));
            }
            Notification notification = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(updates.size() == 1
                    ? LocaleText.text(context, "background.titleOne", "A mod update is available")
                    : LocaleText.text(context, "background.titleMany", "Mod updates are available"))
                .setContentText(LocaleText.text(context, "background.body", "Updates: {count}. Open Hub to install.")
                    .replace("{count}", String.valueOf(updates.size())))
                .setStyle(detail).setContentIntent(pending).setAutoCancel(true)
                .setCategory(Notification.CATEGORY_RECOMMENDATION).build();
            // Recheck after constructing the notification in case a settings action
            // disabled background checks while a worker was finishing.
            if (!enabled(context)) return false;
            manager.notify(NOTICE_ID, notification);
            SharedPreferences.Editor editor = prefs.edit();
            for (int index = 0; index < updates.size(); index++) {
                editor.putString("notified." + updates.get(index).optString("id"), tokens.get(index));
            }
            editor.apply();
            return true;
        } catch (RuntimeException permissionOrPlatformError) {
            return false;
        }
    }

    static boolean isActionable(boolean installed, boolean downloadable, String status, String policy, String channel, boolean cached) {
        return installed && downloadable && "update".equals(status) && "apk".equals(policy)
            && !"development".equals(channel) && !cached;
    }

    static String releaseToken(String id, String version, String digest, String assetUrl) {
        if (version.isEmpty() || assetUrl.isEmpty()) return null;
        // Digest catches a replaced APK under the same tag; URL distinguishes
        // assets when an upstream release does not provide a SHA-256 digest.
        String value = id + "\n" + version + "\n" + (digest.isEmpty() ? "url:" + assetUrl : "digest:" + digest);
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(64);
            for (byte b : bytes) result.append(String.format(java.util.Locale.ROOT, "%02x", b & 0xff));
            return result.toString();
        } catch (java.security.GeneralSecurityException unavailable) {
            return null;
        }
    }

    private static String clip(String value, int limit) {
        return value.length() <= limit ? value : value.substring(0, limit - 1) + "…";
    }

    private static SharedPreferences preferences(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
