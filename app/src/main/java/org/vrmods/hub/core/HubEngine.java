package org.vrmods.hub.core;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.os.SystemClock;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.vrmods.hub.build.PackagePort;
import org.vrmods.hub.game.GameJobs;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Owns asynchronous update state independently of the Activity. */
public final class HubEngine {
    public interface Listener { void onChanged(JSONObject fullState); }
    /** Test seam (docs/GAME-BUILD-PACK.md 9.4): every GitHub API, asset and pack connection is opened here. */
    public interface Transport { HttpURLConnection open(URL url) throws IOException; }
    static final Transport DEFAULT_TRANSPORT = url -> (HttpURLConnection)url.openConnection();
    /** Package-private; set only by instrumentation through reflection. The default is the production connect behaviour. */
    static volatile Transport transport = DEFAULT_TRANSPORT;
    /** PackageInstaller.SessionParams.USER_ACTION_REQUIRED (1). Applied to every non-self session on API 31+; self-update always uses NOT_REQUIRED. */
    static volatile int userActionRequirement = 1;
    /** Catalog id of the synthetic Hub self-update entry (catalog top-level "hub"). */
    public static final String SELF_ID = "hub";
    public static final String ACTION_GAME_JOB_RESUME = "org.vrmods.hub.action.GAME_JOB_RESUME";
    static final String ACTION_GAME_OP_RESULT = "org.vrmods.hub.GAME_OP_RESULT";
    private static final long SELF_PENDING_MAX_AGE = 60L * 60 * 1000;
    private static final long MIB = 1024L * 1024;
    private static final long MAX_ASSET = 2048L * MIB;
    private static final long MAX_APK = 1024L * MIB;
    private static final long MAX_PERSONAL_APK = 1536L * MIB;
    private static final long MAX_EXPANDED = 4096L * MIB;
    private static HubEngine instance;
    private final Context context;
    private final SharedPreferences prefs;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, JSONObject> mods = new LinkedHashMap<>();
    private final Map<String, Intent> confirmations = new HashMap<>();
    /** Pending system dialogs of game-job install/uninstall requests, by runId. In memory only: a killed process re-requests. */
    private final Map<String, GameConfirmation> gameConfirmations = new LinkedHashMap<>();
    private final AtomicBoolean canceled = new AtomicBoolean();
    private final File downloads;
    private volatile HttpURLConnection activeConnection;
    private volatile Listener listener;
    private volatile boolean busy;
    private volatile boolean transferring;
    private volatile String activeId = "";
    private String error = "";
    private String errorKey = "";
    private JSONArray errorArgs = new JSONArray();
    private long lastChecked;
    /** GitHub API answers kept per repo; one lock so the update check and a game job never ask the API twice. */
    private final Object releaseLock = new Object();
    /** A cached release whose tag still matches the web redirect is reused for this long (assets of a tag can change). */
    private static final long RELEASE_CACHE_MS = 6L * 60 * 60 * 1000;

    public static synchronized HubEngine get(Context context) {
        if (instance == null) instance = new HubEngine(context, null);
        return instance;
    }
    public HubEngine(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.prefs = this.context.getSharedPreferences("updates", Context.MODE_PRIVATE);
        this.downloads = new File(this.context.getFilesDir(), "updates");
        downloads.mkdirs();
        final boolean coldStart;
        synchronized (HubEngine.class) { coldStart = instance == null; if (coldStart) instance = this; }
        cleanSelfUpdate();
        try (InputStream in = this.context.getAssets().open("catalog.json")) {
            JSONObject catalog = new JSONObject(readText(in, 1024 * 1024));
            JSONArray entries = catalog.getJSONArray("mods");
            for (int i = 0; i < entries.length(); i++) {
                JSONObject mod = new JSONObject(entries.getJSONObject(i).toString());
                if (SELF_ID.equals(mod.optString("id"))) throw new HubException("core.error.catalog");
                register(mod, coldStart);
            }
            JSONObject hub = catalog.optJSONObject("hub");
            // The self entry is used only by the build whose package it names (fixture builds keep it off).
            if (hub != null && this.context.getPackageName().equals(hub.optString("packageName"))) register(selfEntry(hub), coldStart);
            lastChecked = prefs.getLong("lastChecked", 0);
        } catch (Exception e) { globalError(e); }
        emit();
    }
    private void register(JSONObject mod, boolean coldStart) throws Exception {
        String id = mod.getString("id");
        if (!id.matches("[a-z0-9_-]{1,50}") || mods.containsKey(id)) throw new HubException("core.error.catalog");
        // A killed staging copy is not resumable; retain verified APKs and HTTP partials.
        if (coldStart) new File(downloads, id + ".prepared").delete();
        mod.put("status", "unknown"); message(mod, "core.checkPrompt");
        mod.put("progress", 0).put("canDownload", false).put("canInstall", false).put("canConfirm", false);
        String release = prefs.getString("release." + id, "");
        if (!release.isEmpty()) {
            try { applyRelease(mod, new JSONObject(release)); put(mod, "releaseCached", true); } catch (Exception ignored) { }
        }
        mods.put(id, mod);
        scanInstalled(mod);
        recoverReady(mod);
        recoverPartial(mod);
        try { put(mod, "history", new JSONArray(prefs.getString("history." + id, "[]"))); }
        catch (Exception ignored) { put(mod, "history", new JSONArray()); }
    }
    /** Catalog "hub" object → a synthetic apk-policy entry with self=true (docs/GAME-BUILD-PACK.md section 7). */
    private static JSONObject selfEntry(JSONObject hub) throws Exception {
        String pin = hub.optString("signerSha256");
        if (!UpdatePolicy.validDigest(pin) || !"apk".equals(hub.optString("updatePolicy")) || !"stable".equals(hub.optString("channel"))
                || !UpdatePolicy.validRepo(hub.optString("repo")) || !"VR-Mods-Hub-*.apk".equals(hub.optString("assetPattern")))
            throw new HubException("core.error.catalog");
        return new JSONObject().put("id", SELF_ID).put("self", true).put("title", "VR Mods Hub")
                .put("packageName", hub.getString("packageName")).put("repo", hub.getString("repo"))
                .put("repoStatus", hub.optString("repoStatus", "confirmed")).put("assetPattern", hub.getString("assetPattern"))
                .put("updatePolicy", "apk").put("channel", "stable").put("versionSource", "package").put("signerSha256", pin.toLowerCase(java.util.Locale.ROOT));
    }
    private static boolean isSelf(JSONObject mod) { return mod != null && mod.optBoolean("self") && SELF_ID.equals(mod.optString("id")); }
    /** Policies whose updates come from the authenticated personal / game-build feed rather than an official APK. */
    private static boolean personalPolicy(JSONObject mod) {
        String policy = mod.optString("updatePolicy");
        return "source-only".equals(policy) || "game-build".equals(policy);
    }
    public void setListener(Listener listener) { this.listener = listener; emit(); }
    public void close() { listener = null; } // Activity detaches; foreground work remains owned by the application.

    public synchronized JSONObject snapshot() {
        JSONObject result = new JSONObject();
        JSONArray list = new JSONArray();
        try {
            for (JSONObject mod : mods.values()) {
                JSONObject copy = new JSONObject(mod.toString());
                copy.put("canDiscard", !busy && (mod.optBoolean("canInstall") || mod.optBoolean("canConfirm") || mod.optBoolean("canResume")));
                // The Hub self-update is a banner, not a game card.
                if (isSelf(mod)) { copy.put("gameJobActive", GameJobs.blocksSelfUpdate(context)); result.put("hub", copy); }
                else list.put(copy);
            }
            JSONArray pendingGame = new JSONArray();
            for (Map.Entry<String, GameConfirmation> entry : gameConfirmations.entrySet())
                pendingGame.put(new JSONObject().put("runId", entry.getKey()).put("kind", entry.getValue().kind).put("packageName", entry.getValue().packageName));
            result.put("gameConfirmations", pendingGame);
            result.put("mods", list).put("busy", busy).put("activeId", activeId).put("lastChecked", lastChecked)
                    .put("error", error).put("errorKey", errorKey).put("errorArgs", new JSONArray(errorArgs.toString())).put("canCancel", transferring)
                    .put("githubRetryAt", githubRetryAt() > System.currentTimeMillis() ? githubRetryAt() : 0);
        } catch (JSONException ignored) { }
        return result;
    }
    private void emit() {
        JSONObject state = snapshot();
        main.post(() -> { Listener current = listener; if (current != null) current.onChanged(state); });
    }
    private synchronized void state(String id, String status, String key, Object... args) {
        JSONObject mod = mods.get(id);
        if (mod == null) return;
        put(mod, "status", status); message(mod, key, args);
        recordHistory(mod);
        emit();
    }
    private synchronized void recordHistory(JSONObject mod) {
        try {
            JSONArray old = mod.optJSONArray("history"), recent = new JSONArray();
            if (old != null) for (int i = Math.max(0, old.length() - 31); i < old.length(); i++) recent.put(old.getJSONObject(i));
            recent.put(new JSONObject().put("at", System.currentTimeMillis()).put("status", mod.optString("status"))
                    .put("messageKey", mod.optString("messageKey")).put("messageArgs", mod.optJSONArray("messageArgs"))
                    .put("installedVersion", mod.optString("installedVersion")).put("installedCode", mod.optLong("installedCode"))
                    .put("candidateVersion", mod.optString("candidateVersion")).put("candidateCode", mod.optLong("candidateCode")));
            put(mod, "history", recent);
            prefs.edit().putString("history." + mod.optString("id"), recent.toString()).apply();
        } catch (JSONException ignored) { }
    }
    private static void message(JSONObject mod, String key, Object... args) {
        put(mod, "message", CoreMessages.text(key, args));
        put(mod, "messageKey", key); put(mod, "messageArgs", new JSONArray(Arrays.asList(args)));
        put(mod, "errorKey", key.startsWith("core.error.") ? key : "");
    }
    private void stateError(String id, Exception error) {
        HubException localizable = HubException.from(error);
        state(id, "error", localizable.key, localizable.arguments);
    }
    private synchronized void globalError(Exception failure) {
        HubException localizable = HubException.from(failure);
        error = localizable.getMessage(); errorKey = localizable.key;
        errorArgs = new JSONArray(Arrays.asList(localizable.arguments));
    }
    private static void put(JSONObject object, String key, Object value) {
        try { object.put(key, value); } catch (JSONException ignored) { }
    }
    private synchronized JSONObject mod(String id) throws IOException {
        JSONObject mod = mods.get(id);
        if (mod == null) throw new HubException("core.error.modMissing");
        return mod;
    }

    public void refresh() {
        synchronized (this) { if (busy) return; busy = true; error = ""; errorKey = ""; errorArgs = new JSONArray(); }
        emit();
        worker.execute(() -> {
            boolean anySuccess = false;
            try {
                List<String> ids;
                synchronized (this) { ids = new ArrayList<>(mods.keySet()); }
                // The Hub itself first: its update must not wait behind (or fail after) the games' requests.
                if (ids.remove(SELF_ID)) ids.add(0, SELF_ID);
                for (String id : ids) {
                    JSONObject mod = mod(id);
                    synchronized (this) { scanInstalled(mod); }
                    if (isDevelopment(mod)) continue;
                    boolean personalFeed = personalPolicy(mod);
                    boolean self = isSelf(mod);
                    String repo = mod.optString("repo");
                    if (!UpdatePolicy.validRepo(repo)) { state(id, "unavailable", "core.sourceUnavailable"); continue; }
                    // Do not erase a verified package waiting for installation or an OS confirmation.
                    if (mod.optBoolean("canInstall") || mod.optBoolean("canConfirm") || mod.optString("status").equals("installing")) continue;
                    state(id, "checking", "core.checking");
                    try {
                        JSONObject release = latestRelease(repo);
                        synchronized (this) { applyRelease(mod, release); put(mod, "releaseCached", false); put(mod, "status", "unknown"); scanInstalled(mod); recoverPartial(mod); recordHistory(mod); }
                        prefs.edit().putString("release." + id, release.toString()).apply();
                        anySuccess = true;
                    } catch (Exception e) {
                        if (personalFeed && e instanceof HubException && "core.error.releaseMissing".equals(((HubException)e).key)) {
                            synchronized (this) { PersonalFeed.notPublished(mod); put(mod, "releaseCached", false); put(mod, "status", "unknown"); scanInstalled(mod); recordHistory(mod); }
                            prefs.edit().remove("release." + id).apply(); anySuccess = true;
                        } else if (self && e instanceof HubException && "core.error.releaseMissing".equals(((HubException)e).key)) {
                            // The self-update repo may not exist yet (repoStatus "unconfirmed"): a 404 means "no update", not an error.
                            synchronized (this) {
                                mod.remove("assetUrl"); mod.remove("assetName"); mod.remove("assetDigest"); mod.remove("assetSize"); mod.remove("latestVersion");
                                put(mod, "releaseCached", false); put(mod, "canDownload", false);
                                put(mod, "status", "unavailable"); message(mod, "core.sourceUnavailable"); recordHistory(mod);
                            }
                            prefs.edit().remove("release." + id).apply(); anySuccess = true;
                        } else if (e instanceof HubException && "core.error.releaseMissing".equals(((HubException)e).key)
                                && mod.optBoolean("installed")) {
                            // The release is gone (or not out yet): a remembered one must not be offered over the installed game.
                            synchronized (this) {
                                mod.remove("assetUrl"); mod.remove("assetName"); mod.remove("assetDigest"); mod.remove("assetSize"); mod.remove("latestVersion");
                                put(mod, "releaseCached", false); put(mod, "canResume", false); put(mod, "status", "unknown"); scanInstalled(mod); recordHistory(mod);
                            }
                            prefs.edit().remove("release." + id).apply(); anySuccess = true;
                        } else {
                            synchronized (this) { put(mod, "releaseCached", true); if (personalFeed) put(mod, "personalFeedStatus", "error"); }
                            if (assetDataWrong(e)) releaseStale(repo);
                            stateError(id, e);
                        }
                    }
                    emit();
                }
                if (anySuccess) {
                    lastChecked = System.currentTimeMillis();
                    prefs.edit().putLong("lastChecked", lastChecked).apply();
                }
            } catch (Exception e) { globalError(e); }
            finally { busy = false; emit(); }
            GameJobs.get(context).resumeAfterRateLimit();
        });
    }

    private static boolean isDevelopment(JSONObject mod) {
        return "development".equals(mod.optString("channel")) || "development".equals(mod.optString("updatePolicy"));
    }
    private synchronized void scanInstalled(JSONObject mod) {
        String packageName = mod.optString("packageName");
        PackageInfo installed = getInstalled(packageName);
        JSONArray alternatives = mod.optJSONArray("packageNames");
        if (installed == null && alternatives != null) for (int i = 0; i < alternatives.length(); i++) {
            String alternative = alternatives.optString(i);
            installed = getInstalled(alternative);
            if (installed != null) { packageName = alternative; break; }
        }
        put(mod, "installed", installed != null);
        put(mod, "installedPackageName", installed == null ? "" : packageName);
        String appVersion = installed == null ? "" : installed.versionName == null ? "?" : installed.versionName;
        boolean needsMetadata = "mod-metadata-required".equals(mod.optString("versionSource"));
        JSONObject revision = installed != null ? ModRevisionReader.read(installed) : null;
        put(mod, "installedVersion", revision != null ? revision.optString("modVersion") : needsMetadata ? "" : appVersion);
        put(mod, "appVersion", appVersion);
        put(mod, "modVersionKnown", installed != null && (!needsMetadata || revision != null));
        if (revision != null) put(mod, "modRevision", revision); else mod.remove("modRevision");
        put(mod, "installedCode", installed == null ? 0 : code(installed));
        put(mod, "canLaunch", installed != null && context.getPackageManager().getLaunchIntentForPackage(packageName) != null);
        String status = mod.optString("status");
        if (mod.optBoolean("canInstall") || mod.optBoolean("canConfirm") || "installing".equals(status)
                || "checking".equals(status) || "downloading".equals(status) || "verifying".equals(status)) return;
        put(mod, "canDownload", false);
        if (isDevelopment(mod)) {
            put(mod, "status", "development"); message(mod, "core.development"); return;
        }
        if (!"apk".equals(mod.optString("updatePolicy", "apk"))) {
            PersonalFeed.compare(mod);
            put(mod, "status", mod.optBoolean("personalAvailable") ? "personal_available" : "source_only");
            message(mod, mod.optBoolean("personalAvailable") ? "core.personalAvailable" : "not_published".equals(mod.optString("personalFeedStatus")) ? "core.personalNotPublished" : "core.sourceOnly");
            return;
        }
        if (!mod.has("assetUrl")) {
            if (isSelf(mod) && ("unavailable".equals(status) || "error".equals(status))) return; // the sidebar keeps showing why the Hub check failed
            put(mod, "status", "unknown"); message(mod, installed == null ? "core.notInstalled" : "core.installedCheck"); return;
        }
        if (installed == null && !UpdatePolicy.validDigest(mod.optString("signerSha256"))) {
            put(mod, "status", "needs_base");
            message(mod, "core.needsBase"); return;
        }
        if (installed != null && UpdatePolicy.validDigest(mod.optString("signerSha256"))) {
            try {
                if (!signers(installed, true).contains(mod.optString("signerSha256").toLowerCase(java.util.Locale.ROOT))) {
                    put(mod, "status", "signature_mismatch");
                    message(mod, "core.signatureMismatch"); return;
                }
            } catch (Exception e) { put(mod, "status", "error"); message(mod, "core.error.installedSignature"); return; }
        }
        put(mod, "canDownload", true);
        if (installed == null) {
            put(mod, "status", "available"); message(mod, "core.available"); return;
        }
        if (isSelf(mod)) {
            // The asset name fixes the versionCode (X*10000 + Y*100 + Z); the downloaded APK must match it exactly.
            long latest = UpdatePolicy.selfVersionCode(mod.optString("selfAssetVersion"));
            if (latest > code(installed)) { put(mod, "status", "update"); message(mod, "core.updateBuild", latest); }
            else { put(mod, "canDownload", false); put(mod, "status", latest == code(installed) ? "current" : "ahead"); message(mod, latest == code(installed) ? "core.current" : "core.ahead"); }
            return;
        }
        Integer comparison = UpdatePolicy.compareVersions(mod.optString("latestVersion"), installed.versionName);
        boolean knownCode = mod.optLong("latestVerifiedVersionCode", -1) >= 0
                && UpdatePolicy.verifiedReleaseMatches(mod.optString("latestVersion"), mod.optString("assetDigest"),
                    mod.optString("latestVerifiedTag"), mod.optString("latestVerifiedAssetDigest"));
        if (knownCode) {
            long verifiedCode = mod.optLong("latestVerifiedVersionCode");
            if (verifiedCode > code(installed)) {
                put(mod, "status", "update"); message(mod, "core.updateBuild", verifiedCode); return;
            }
            if (verifiedCode < code(installed)) {
                put(mod, "status", "ahead"); message(mod, "core.ahead"); put(mod, "canDownload", false); return;
            }
            if (mod.optString("latestVerifiedVersionName").equals(installed.versionName)) {
                put(mod, "status", "current"); message(mod, "core.current"); return;
            }
        }
        // Release tags are not authoritative Android versionCodes; APK inspection decides installation eligibility.
        if (comparison == null) {
            put(mod, "status", "unknown"); message(mod, "core.versionUnknown");
        } else if (comparison > 0) {
            put(mod, "status", "update"); message(mod, "core.update");
        } else if (comparison == 0) {
            put(mod, "status", "unknown"); message(mod, "core.inspectBuild");
        } else {
            put(mod, "status", "ahead"); message(mod, "core.ahead"); put(mod, "canDownload", false);
        }
    }
    private PackageInfo getInstalled(String packageName) {
        if (packageName == null || packageName.isEmpty()) return null;
        try { return context.getPackageManager().getPackageInfo(packageName, signatureFlags()); }
        catch (PackageManager.NameNotFoundException e) { return null; }
    }
    private static int signatureFlags() { return Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES; }
    private static long code(PackageInfo info) { return Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode; }

    /**
     * The latest stable release of {@code repo}. GitHub allows 60 API requests per hour per network address, shared by
     * every device behind it, so the API is asked only when the free web redirect github.com/<repo>/releases/latest
     * names a different tag than the cached answer, the cache is older than {@link #RELEASE_CACHE_MS}, or the tag
     * cannot be read. While GitHub limits the API, the cached answer of the same tag is used.
     */
    JSONObject latestRelease(String repo) throws Exception { return latestRelease(repo, false); }
    /** {@code fresh}: a game job about to download asks the API whenever it is not limited (assets of a tag can change). */
    JSONObject latestRelease(String repo, boolean fresh) throws Exception {
        if (!UpdatePolicy.validRepo(repo)) throw new HubException("core.error.unsafeUrl");
        synchronized (releaseLock) {
            JSONObject cached = null;
            String text = prefs.getString("gh.release." + repo, "");
            if (!text.isEmpty()) try { cached = new JSONObject(text); } catch (JSONException ignored) { }
            long now = System.currentTimeMillis(), cachedAt = prefs.getLong("gh.releaseAt." + repo, 0);
            String tag = webLatestTag(repo); // null: unknown; "": the repo has no stable release
            if ("".equals(tag)) { prefs.edit().remove("gh.release." + repo).remove("gh.releaseAt." + repo).apply(); throw new HubException("core.error.releaseMissing"); }
            boolean sameTag = cached != null && tag != null && tag.equals(cached.optString("tag_name"));
            if (!fresh && sameTag && now >= cachedAt && now - cachedAt < RELEASE_CACHE_MS) return cached;
            // a limited API with a cache of the same (or an unknown) tag: the cache is the answer
            boolean usable = cached != null && (tag == null || sameTag);
            if (now < githubRetryAt()) { if (usable) return cached; throw new HubException("core.error.rateLimit"); }
            try {
                JSONObject release = fetchRelease(repo);
                prefs.edit().putString("gh.release." + repo, release.toString()).putLong("gh.releaseAt." + repo, now).apply();
                return release;
            } catch (HubException e) {
                if ("core.error.rateLimit".equals(e.key) && usable) return cached;
                if ("core.error.releaseMissing".equals(e.key)) prefs.edit().remove("gh.release." + repo).remove("gh.releaseAt." + repo).apply();
                throw e;
            }
        }
    }
    /** The cached answer of {@code repo} proved wrong (asset missing, size or hash changed): the next check asks the API. */
    private void releaseStale(String repo) {
        if (UpdatePolicy.validRepo(repo)) prefs.edit().remove("gh.releaseAt." + repo).apply();
    }
    private static boolean assetDataWrong(Exception e) {
        if (!(e instanceof HubException)) return false;
        String key = ((HubException) e).key;
        return "core.error.noCompatibleAsset".equals(key) || "core.error.ambiguousAsset".equals(key) || "core.error.invalidDigest".equals(key)
                || "core.error.sizeChanged".equals(key) || "core.error.checksumMismatch".equals(key) || "core.error.downloadChanged".equals(key)
                || "core.error.assetTooLarge".equals(key) || "core.error.unofficialAsset".equals(key);
    }
    /** Epoch ms until which GitHub limits this network, 0 when it does not. */
    public long githubLimitedUntil() { long at = githubRetryAt(); return at > System.currentTimeMillis() ? at : 0; }
    /** Epoch ms before which the GitHub API is not asked again (0 when not limited). */
    private long githubRetryAt() {
        long at = prefs.getLong("gh.retryAt", 0);
        return at > System.currentTimeMillis() + 66L * 60_000L ? 0 : at; // a clock moved back never blocks for long
    }
    /** The tag of github.com/<repo>/releases/latest (a web redirect, not an API request), "" for none, null if unknown. */
    private String webLatestTag(String repo) {
        HttpURLConnection connection = null;
        try {
            String address = "https://github.com/" + repo + "/releases/latest";
            if (!UpdatePolicy.allowedUrl(address)) return null;
            connection = transport.open(new URL(address));
            connection.setInstanceFollowRedirects(false); connection.setConnectTimeout(15000); connection.setReadTimeout(15000);
            connection.setRequestMethod("HEAD");
            connection.setRequestProperty("User-Agent", "VR-Mods-Hub/0.1 Android");
            int status = connection.getResponseCode();
            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308)
                return UpdatePolicy.latestTagFromLocation(repo, connection.getHeaderField("Location"));
            return null;
        } catch (Exception unknown) {
            return null;
        } finally { if (connection != null) connection.disconnect(); }
    }
    private JSONObject fetchRelease(String repo) throws Exception {
        HttpURLConnection connection = connect("https://api.github.com/repos/" + repo + "/releases/latest");
        try (InputStream in = connection.getInputStream()) {
            JSONObject json = new JSONObject(readText(in, 2 * 1024 * 1024));
            if (json.optBoolean("draft") || json.optBoolean("prerelease")) throw new HubException("core.error.noStableRelease");
            return json;
        } finally { connection.disconnect(); }
    }
    private synchronized void applyRelease(JSONObject mod, JSONObject release) throws Exception {
        put(mod, "latestVersion", release.optString("tag_name"));
        put(mod, "releaseName", release.optString("name"));
        put(mod, "releaseNotes", clip(release.optString("body"), 12000));
        put(mod, "publishedAt", release.optString("published_at"));
        put(mod, "releaseUrl", "https://github.com/" + mod.optString("repo") + "/releases");
        mod.remove("assetUrl"); mod.remove("assetName"); mod.remove("assetDigest"); mod.remove("assetSize");
        if (!"apk".equals(mod.optString("updatePolicy", "apk"))) { PersonalFeed.apply(mod, release); return; }
        String pattern = mod.optString("assetPattern");
        if (pattern.isEmpty()) throw new HubException("core.error.assetNotConfigured");
        JSONArray assets = release.optJSONArray("assets");
        JSONObject selected = null;
        if (assets != null) for (int i = 0; i < assets.length(); i++) {
            JSONObject item = assets.getJSONObject(i);
            if (!UpdatePolicy.matchesAsset(item.optString("name"), pattern)) continue;
            if (selected != null) throw new HubException("core.error.ambiguousAsset");
            selected = item;
        }
        if (selected == null) throw new HubException("core.error.noCompatibleAsset");
        String name = selected.getString("name"), url = selected.getString("browser_download_url");
        String expectedPrefix = "https://github.com/" + mod.optString("repo") + "/releases/download/";
        if (!url.startsWith(expectedPrefix) || !UpdatePolicy.allowedUrl(url)) throw new HubException("core.error.unofficialAsset");
        if (!name.toLowerCase(java.util.Locale.ROOT).endsWith(".apk") && !(UpdatePolicy.archiveAsset(name) && !mod.optString("apkEntryPattern").isEmpty()))
            throw new HubException("core.error.unsupportedFormat");
        long size = selected.optLong("size", -1);
        if (size <= 0 || size > MAX_ASSET) throw new HubException("core.error.assetTooLarge");
        String digest = selected.optString("digest");
        if (digest.startsWith("sha256:")) digest = digest.substring(7); else digest = "";
        if (!digest.isEmpty() && !UpdatePolicy.validDigest(digest)) throw new HubException("core.error.invalidDigest");
        mod.remove("selfAssetVersion");
        if (isSelf(mod)) {
            // Stable "vX.Y.Z" tag with exactly one "VR-Mods-Hub-X.Y.Z.apk"; the GitHub digest is mandatory for self-updates.
            String version = UpdatePolicy.selfReleaseVersion(release.optString("tag_name"), name);
            if (version == null) throw new HubException("core.error.noCompatibleAsset");
            if (digest.isEmpty()) throw new HubException("core.error.invalidDigest");
            if (size > MAX_APK) throw new HubException("core.error.assetTooLarge");
            put(mod, "selfAssetVersion", version);
        }
        put(mod, "assetName", name); put(mod, "assetUrl", url); put(mod, "assetSize", size); put(mod, "assetDigest", digest);
    }

    public void download(String id) {
        try {
            synchronized (this) {
                JSONObject mod = mod(id);
                if (busy || !mod.optBoolean("canDownload")) return;
                busy = true; transferring = true; activeId = id; canceled.set(false);
                put(mod, "canDownload", false); put(mod, "progress", 0);
                put(mod, "canInstall", false); put(mod, "canConfirm", false);
            }
            state(id, "downloading", "core.preparingDownload");
            Intent start = new Intent(context, UpdateService.class).setAction(UpdateService.ACTION_DOWNLOAD).putExtra("id", id);
            context.startForegroundService(start);
        } catch (Exception e) {
            busy = false; transferring = false; activeId = "";
            synchronized (this) { JSONObject mod = mods.get(id); if (mod != null) { put(mod, "status", "unknown"); scanInstalled(mod); recoverPartial(mod); } }
            stateError(id, e);
        }
    }
    void beginDownload(String id) {
        worker.execute(() -> {
            File asset = new File(downloads, id + ".part");
            File apk = new File(downloads, id + ".apk");
            boolean ready = false;
            boolean retainPartial = false;
            try {
                JSONObject mod = mod(id);
                long expected = mod.optLong("assetSize", -1);
                if (expected <= 0 || expected > MAX_ASSET) throw new HubException("core.error.invalidSize");
                long offset = partialBytes(mod);
                long needed = expected - offset + (UpdatePolicy.archiveAsset(mod.optString("assetName")) ? MAX_APK : 0) + 64 * MIB;
                if (new StatFs(downloads.getAbsolutePath()).getAvailableBytes() < needed) throw new HubException("core.error.storage", ((needed + MIB - 1) / MIB));
                prefs.edit().remove("ready." + id).apply();
                if (apk.exists() && !apk.delete()) throw new HubException("core.error.clearDownload");
                long received = downloadAsset(mod, asset, expected, offset);
                checkCanceled();
                if (received != expected) throw new HubException("core.error.incompleteDownload");
                String expectedDigest = mod.optString("assetDigest");
                String actualDigest = sha256(asset);
                if (!expectedDigest.isEmpty() && !expectedDigest.equalsIgnoreCase(actualDigest)) throw new HubException("core.error.checksumMismatch");
                if (UpdatePolicy.archiveAsset(mod.optString("assetName"))) {
                    state(id, "verifying", "core.extracting");
                    extractApk(asset, apk, mod.optString("apkEntryPattern"));
                } else if (!asset.renameTo(apk)) { throw new HubException("core.error.saveApk"); }
                checkCanceled();
                state(id, "verifying", "core.verifying");
                PackageInfo candidate = validateApk(mod, apk);
                if (isSelf(mod) && !candidate.versionName.equals(mod.optString("selfAssetVersion"))) throw new HubException("core.error.invalidApk");
                String apkDigest = sha256(apk);
                checkCanceled();
                JSONObject saved = new JSONObject().put("sha256", apkDigest).put("version", candidate.versionName).put("code", code(candidate));
                if (!prefs.edit().putString("ready." + id, saved.toString()).commit()) throw new HubException("core.error.saveApk");
                synchronized (this) {
                    put(mod, "candidateVersion", candidate.versionName); put(mod, "candidateCode", code(candidate));
                    put(mod, "downloadBytes", received); put(mod, "totalBytes", expected); put(mod, "progress", 100);
                    put(mod, "canInstall", true); put(mod, "canDownload", false);
                    put(mod, "canResume", false); put(mod, "resumeBytes", 0);
                }
                ready = true;
                state(id, "ready", "core.ready");
            } catch (Exception e) {
                boolean interrupted = canceled.get() || (e instanceof IOException && !(e instanceof HubException))
                        || (e instanceof HubException && ("core.error.incompleteDownload".equals(((HubException)e).key) || "core.error.storage".equals(((HubException)e).key)));
                try { retainPartial = interrupted && partialBytes(mod(id)) > 0; } catch (Exception ignored) { }
                synchronized (this) { JSONObject mod = mods.get(id); if (mod != null) { put(mod, "status", "unknown"); put(mod, "canInstall", false); scanInstalled(mod); } }
                synchronized (this) { JSONObject mod = mods.get(id); if (mod != null && assetDataWrong(e)) releaseStale(mod.optString("repo")); }
                if (canceled.get()) state(id, "canceled", "core.canceled"); else stateError(id, e);
            } finally {
                if (!retainPartial || ready) { if (asset.exists()) asset.delete(); prefs.edit().remove("partial." + id).apply(); }
                if (!ready && apk.exists()) apk.delete();
                synchronized (this) { JSONObject mod = mods.get(id); if (mod != null) recoverPartial(mod); }
                activeConnection = null; transferring = false; busy = false; activeId = "";
                UpdateService.finish(context); emit();
            }
        });
    }
    private long downloadAsset(JSONObject mod, File asset, long expected, long offset) throws Exception {
        String id = mod.optString("id");
        if (offset == 0 && asset.exists() && !asset.delete()) throw new HubException("core.error.clearDownload");
        JSONObject identity = new JSONObject().put("url", mod.optString("assetUrl")).put("size", expected).put("digest", mod.optString("assetDigest"));
        if (!prefs.edit().putString("partial." + id, identity.toString()).commit()) throw new HubException("core.error.saveApk");
        checkCanceled();
        if (offset == expected) { progress(id, expected, expected); return expected; }
        HttpURLConnection connection = connect(mod.optString("assetUrl"), offset, expected);
        activeConnection = connection;
        long received = connection.getResponseCode() == 206 ? offset : 0;
        long lastProgress = 0;
        try (InputStream in = connection.getInputStream(); FileOutputStream out = new FileOutputStream(asset, received > 0)) {
            long contentLength = connection.getContentLengthLong();
            if (contentLength > 0 && contentLength != expected - received) throw new HubException("core.error.sizeChanged");
            progress(id, received, expected);
            byte[] buffer = new byte[65536]; int count;
            while ((count = in.read(buffer)) != -1) {
                checkCanceled(); received += count;
                if (received > expected || received > MAX_ASSET) throw new HubException("core.error.sizeExceeded");
                out.write(buffer, 0, count);
                long now = System.currentTimeMillis();
                if (now - lastProgress > 350) { progress(id, received, expected); lastProgress = now; }
            }
            out.getFD().sync();
        } finally { connection.disconnect(); activeConnection = null; }
        return received;
    }
    private long partialBytes(JSONObject mod) {
        String id = mod.optString("id");
        File asset = new File(downloads, id + ".part");
        if (!asset.isFile() || asset.length() <= 0 || asset.length() > mod.optLong("assetSize", 0)) return 0;
        try {
            JSONObject previous = new JSONObject(prefs.getString("partial." + id, "{}"));
            return UpdatePolicy.resumeIdentity(mod.optString("assetUrl"), mod.optLong("assetSize"), mod.optString("assetDigest"),
                    previous.optString("url"), previous.optLong("size"), previous.optString("digest")) ? asset.length() : 0;
        } catch (JSONException invalid) { return 0; }
    }
    private synchronized void recoverPartial(JSONObject mod) {
        long bytes = partialBytes(mod);
        put(mod, "canResume", bytes > 0 && !mod.optBoolean("canInstall")); put(mod, "resumeBytes", bytes);
        if (bytes > 0 && !mod.optBoolean("canInstall")) {
            put(mod, "downloadBytes", bytes); put(mod, "totalBytes", mod.optLong("assetSize"));
            put(mod, "progress", (int)(bytes * 100 / mod.optLong("assetSize")));
        }
    }
    private void progress(String id, long received, long expected) {
        synchronized (this) {
            JSONObject mod = mods.get(id);
            put(mod, "downloadBytes", received); put(mod, "totalBytes", expected);
            put(mod, "progress", (int)(received * 100 / expected));
            message(mod, "core.downloadProgress", received / MIB, (expected + MIB - 1) / MIB);
        }
        UpdateService.progress(context, (int)(received * 100 / expected)); emit();
    }
    private void extractApk(File archive, File target, String pattern) throws Exception {
        SafeArchive.extract(archive, target, pattern, MAX_APK, MAX_EXPANDED, 50000, this::checkCanceled);
    }

    private PackageInfo validateApk(JSONObject mod, File apk) throws Exception { return validateApk(mod, apk, false); }
    private PackageInfo validateApk(JSONObject mod, File apk, boolean personal) throws Exception {
        if (!apk.isFile() || apk.length() <= 0 || apk.length() > (personal ? MAX_PERSONAL_APK : MAX_APK)) throw new HubException("core.error.invalidApk");
        PackageInfo candidate = context.getPackageManager().getPackageArchiveInfo(apk.getAbsolutePath(), signatureFlags());
        String expectedPackage = personal ? mod.optString("installedPackageName", mod.optString("packageName")) : mod.optString("packageName");
        if (candidate == null || !expectedPackage.equals(candidate.packageName)) throw new HubException("core.error.wrongPackage");
        if (candidate.applicationInfo != null && candidate.applicationInfo.minSdkVersion > Build.VERSION.SDK_INT) throw new HubException("core.error.newerSystem");
        PackageInfo installed = getInstalled(candidate.packageName);
        if (personal && (installed == null || !personalPolicy(mod))) throw new HubException("core.error.firstInstall");
        if (isSelf(mod)) {
            // versionName X.Y.Z, versionCode by formula, strictly newer than the running Hub (docs/GAME-BUILD-PACK.md section 6).
            long expected = UpdatePolicy.selfVersionCode(candidate.versionName);
            if (expected <= 0 || code(candidate) != expected) throw new HubException("core.error.invalidApk");
            if (installed == null || code(candidate) <= code(installed)) throw new HubException("core.error.downgrade");
        }
        if (personal && installed.splitNames != null && installed.splitNames.length > 0 && code(installed) != code(candidate)) throw new HubException("core.error.incompatible");
        if (!UpdatePolicy.acceptableVersion(installed == null ? 0 : code(installed), code(candidate), installed != null)) throw new HubException("core.error.downgrade");
        Set<String> candidateSigners = signers(candidate, false);
        if (candidateSigners.isEmpty()) throw new HubException("core.error.missingSignature");
        String pin = personal ? "" : mod.optString("signerSha256").toLowerCase(java.util.Locale.ROOT);
        if (!pin.isEmpty() && (!UpdatePolicy.validDigest(pin) || !candidateSigners.contains(pin))) throw new HubException("core.error.untrustedSigner");
        if (installed == null) {
            if (!UpdatePolicy.validDigest(pin)) throw new HubException("core.error.firstInstall");
        } else {
            Set<String> installedSigners = signers(installed, false);
            boolean same = candidateSigners.equals(installedSigners);
            boolean rotated = candidateSigners.size() == 1 && installedSigners.size() == 1 && signers(candidate, true).containsAll(installedSigners);
            if (!same && !rotated) throw new HubException("core.error.installedSignerMismatch");
        }
        return candidate;
    }
    private static Set<String> signers(PackageInfo info, boolean history) throws Exception {
        Signature[] signatures;
        if (Build.VERSION.SDK_INT >= 28) {
            SigningInfo signing = info.signingInfo;
            if (signing == null) return new HashSet<>();
            signatures = history && !signing.hasMultipleSigners() ? signing.getSigningCertificateHistory() : signing.getApkContentsSigners();
        } else signatures = info.signatures;
        Set<String> result = new HashSet<>();
        if (signatures != null) for (Signature signature : signatures) result.add(hex(MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())));
        return result;
    }

    /** A prepared overlay belongs to the precise installed base captured before patching. */
    private void validatePersonalBaseline(JSONObject mod, JSONObject revision) throws Exception {
        PackageInfo installed = getInstalled(mod.optString("installedPackageName", mod.optString("packageName")));
        if (installed == null || installed.applicationInfo == null || revision == null
                || revision.optLong("baselineLastUpdateTime", -1) != installed.lastUpdateTime
                || revision.optLong("baselineLastUpdateTime", -1) <= 0
                || !revision.optString("baselineSourceDir").equals(installed.applicationInfo.sourceDir)) {
            throw new HubException("personal.baseMismatch");
        }
        JSONObject current = ModRevisionReader.read(installed);
        if (current != null) {
            Integer order = UpdatePolicy.compareVersions(revision.optString("modVersion"), current.optString("modVersion"));
            if ((current.has("sequence") && revision.optLong("sequence", 0) < current.optLong("sequence", 0)) || (order != null && order < 0)) {
                throw new HubException("core.error.downgrade");
            }
        }
    }

    /** Native-only handoff from the authenticated personal-patch pipeline; never exposed as a file-path JS action. */
    public boolean stagePreparedUpdate(String id, File sourceApk, JSONObject revision) {
        try {
            synchronized (this) {
                JSONObject mod = mod(id);
                if (busy) return false;
                if (!personalPolicy(mod)) throw new HubException("core.error.wrongPackage");
                String privateRoot = context.getFilesDir().getCanonicalPath() + File.separator;
                if (sourceApk == null || !sourceApk.getCanonicalPath().startsWith(privateRoot)) throw new HubException("core.error.invalidApk");
                if (revision == null || revision.toString().length() > 16384) throw new HubException("core.error.invalidApk");
                busy = true; activeId = id;
            }
            final JSONObject metadata = new JSONObject(revision.toString());
            state(id, "verifying", "core.verifying");
            worker.execute(() -> {
                File temporary = new File(downloads, id + ".prepared");
                File destination = new File(downloads, id + ".apk");
                try {
                    JSONObject mod = mod(id);
                    synchronized (this) { scanInstalled(mod); }
                    validatePersonalBaseline(mod, metadata);
                    if (!sourceApk.isFile() || sourceApk.length() <= 0 || sourceApk.length() > MAX_PERSONAL_APK) throw new HubException("core.error.invalidApk");
                    if (new StatFs(downloads.getAbsolutePath()).getAvailableBytes() < sourceApk.length() + 32 * MIB) throw new HubException("core.error.storage", (sourceApk.length() + 32 * MIB) / MIB);
                    try (InputStream in = new FileInputStream(sourceApk); FileOutputStream out = new FileOutputStream(temporary)) {
                        byte[] bytes = new byte[65536]; int count; long copied = 0;
                        while ((count = in.read(bytes)) != -1) { copied += count; if (copied > MAX_PERSONAL_APK) throw new HubException("core.error.invalidApk"); out.write(bytes, 0, count); }
                        out.getFD().sync();
                    }
                    PackageInfo candidate = validateApk(mod, temporary, true);
                    String digest = sha256(temporary);
                    validatePersonalBaseline(mod, metadata);
                    int oldSession = prefs.getInt("session." + id, -1);
                    prefs.edit().remove("session." + id).remove("ready." + id).commit();
                    if (oldSession >= 0) { try { context.getPackageManager().getPackageInstaller().abandonSession(oldSession); } catch (Exception ignored) { } }
                    synchronized (this) { confirmations.remove(id); put(mod, "canConfirm", false); }
                    UpdateService.clearConfirmation(context, id);
                    if (destination.exists() && !destination.delete()) throw new HubException("core.error.clearDownload");
                    if (!temporary.renameTo(destination)) throw new HubException("core.error.saveApk");
                    JSONObject saved = new JSONObject().put("sha256", digest).put("version", candidate.versionName).put("code", code(candidate)).put("personal", true).put("revision", metadata);
                    if (!prefs.edit().putString("ready." + id, saved.toString()).commit()) throw new HubException("core.error.saveApk");
                    synchronized (this) {
                        put(mod, "candidateVersion", candidate.versionName); put(mod, "candidateCode", code(candidate));
                        put(mod, "candidateRevision", metadata); put(mod, "preparedPersonalUpdate", true);
                        put(mod, "canInstall", true); put(mod, "canDownload", false); put(mod, "canResume", false);
                    }
                    state(id, "ready", "core.ready");
                } catch (Exception failure) { stateError(id, failure); }
                finally { temporary.delete(); busy = false; activeId = ""; emit(); }
            });
            return true;
        } catch (Exception failure) { stateError(id, failure); return false; }
    }

    public void install(String id) {
        try {
            synchronized (this) {
                JSONObject mod = mod(id);
                if (busy || !mod.optBoolean("canInstall")) return;
                if (!context.getPackageManager().canRequestPackageInstalls()) {
                    state(id, "permission_required", "core.permissionRequired"); return;
                }
                busy = true; activeId = id;
            }
            state(id, "installing", "core.installing");
            context.startForegroundService(new Intent(context, UpdateService.class).setAction(UpdateService.ACTION_INSTALL).putExtra("id", id));
        } catch (Exception e) { busy = false; activeId = ""; stateError(id, e); }
    }
    void beginInstall(String id) {
        worker.execute(() -> {
            int sessionId = -1;
            PackageInstaller installer = context.getPackageManager().getPackageInstaller();
            try {
                JSONObject mod = mod(id);
                File apk = new File(downloads, id + ".apk");
                JSONObject saved = new JSONObject(prefs.getString("ready." + id, "{}"));
                if (!saved.optString("sha256").equals(sha256(apk))) throw new HubException("core.error.downloadChanged");
                boolean personal = saved.optBoolean("personal");
                if (personal) validatePersonalBaseline(mod, saved.optJSONObject("revision"));
                PackageInfo candidate = validateApk(mod, apk, personal);
                boolean self = isSelf(mod);
                // Installing over itself kills this process: never while an RDR job runs or has a package op out
                // (guard 4). A job that idles in a journaled wait resumes after the update (GameJobs.blocksSelfUpdate).
                if (self && GameJobs.blocksSelfUpdate(context)) throw new HubException("game.busyJob");
                PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(personal ? PackageInstaller.SessionParams.MODE_INHERIT_EXISTING : PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                params.setAppPackageName(candidate.packageName); params.setSize(apk.length());
                if (self && Build.VERSION.SDK_INT >= 33) params.setPackageSource(PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE);
                // Silent attempt for the Hub itself only; the system falls back to PENDING_USER_ACTION when not allowed.
                if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(self ? PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED : userActionRequirement);
                int oldSession = prefs.getInt("session." + id, -1);
                prefs.edit().remove("session." + id).commit();
                if (oldSession >= 0) { try { installer.abandonSession(oldSession); } catch (Exception ignored) { } }
                sessionId = installer.createSession(params);
                if (!prefs.edit().putInt("session." + id, sessionId).commit()) throw new HubException("core.error.saveApk");
                try (PackageInstaller.Session session = installer.openSession(sessionId)) {
                    try (InputStream in = new FileInputStream(apk); OutputStream out = session.openWrite("base.apk", 0, apk.length())) {
                        byte[] buffer = new byte[65536]; int count;
                        while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
                        session.fsync(out);
                    }
                    if (personal) validatePersonalBaseline(mod, saved.optJSONObject("revision"));
                    Intent callback = new Intent(context, InstallResultReceiver.class).putExtra("hubModId", id).putExtra("hubSessionId", sessionId).setAction("org.vrmods.hub.INSTALL_RESULT");
                    int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                    PendingIntent pending = PendingIntent.getBroadcast(context, sessionId, callback, flags);
                    if (self) {
                        if (GameJobs.blocksSelfUpdate(context)) throw new HubException("game.busyJob");
                        writeAtomic(selfPendingFile(context), UpdatePolicy.selfPendingJson(System.currentTimeMillis(), code(candidate)));
                    }
                    synchronized (this) { put(mod, "canInstall", false); }
                    session.commit(pending.getIntentSender());
                    sessionId = -1;
                }
            } catch (Exception e) {
                if (isSelfId(id)) selfPendingFile(context).delete();
                if (sessionId >= 0) { try { installer.abandonSession(sessionId); } catch (Exception ignored) { } }
                prefs.edit().remove("ready." + id).remove("session." + id).apply();
                new File(downloads, id + ".apk").delete();
                synchronized (this) { JSONObject mod = mods.get(id); if (mod != null) { put(mod, "canInstall", false); put(mod, "status", "unknown"); scanInstalled(mod); } }
                stateError(id, e);
            } finally { busy = false; activeId = ""; UpdateService.finish(context); emit(); }
        });
    }
    void installResult(String id, Intent intent) {
        int callbackSession = intent.getIntExtra("hubSessionId", -1);
        if (!UpdatePolicy.currentSession(prefs.getInt("session." + id, -1), callbackSession)) return;
        int result = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        try {
            JSONObject mod = mod(id);
            if (result == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm == null) throw new HubException("core.error.noConfirmation");
                synchronized (this) { confirmations.put(id, confirm); put(mod, "canConfirm", true); put(mod, "canInstall", false); }
                UpdateService.showConfirmation(context, id, confirm);
                state(id, "confirmation", "core.confirmation");
            } else {
                synchronized (this) { confirmations.remove(id); put(mod, "canConfirm", false); }
                prefs.edit().remove("session." + id).apply();
                UpdateService.clearConfirmation(context, id);
                if (isSelfId(id) && result != PackageInstaller.STATUS_SUCCESS) selfPendingFile(context).delete();
                if (result == PackageInstaller.STATUS_SUCCESS) {
                    prefs.edit().remove("ready." + id).apply();
                    new File(downloads, id + ".apk").delete();
                    synchronized (this) { put(mod, "canInstall", false); scanInstalled(mod); }
                    state(id, "installed", "core.installed");
                } else {
                    synchronized (this) { put(mod, "canInstall", new File(downloads, id + ".apk").isFile()); }
                    String key = result == PackageInstaller.STATUS_FAILURE_ABORTED ? "core.installCanceled" :
                            result == PackageInstaller.STATUS_FAILURE_CONFLICT ? "core.error.installConflict" :
                            result == PackageInstaller.STATUS_FAILURE_STORAGE ? "core.error.installStorage" :
                            result == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ? "core.error.incompatible" : "core.error.installRejected";
                    state(id, "error", key, result);
                }
            }
        } catch (Exception e) { retryConfirmation(id); stateError(id, e); }
        emit();
    }
    public void confirmInstall(String id) { confirmInstall(id, null); }
    public void confirmInstall(String id, android.app.Activity activity) {
        // A game-job dialog is addressed by its runId (notification) or by the catalog mod that owns the package.
        if (confirmGameOp(id, activity)) return;
        Intent intent;
        synchronized (this) { intent = confirmations.get(id); }
        if (intent == null) {
            String run = gameRunFor(id);
            if (run != null && confirmGameOp(run, activity)) return;
        }
        if (intent == null) { retryConfirmation(id); state(id, "error", "core.error.confirmationClosed"); return; }
        // A pending Hub self-update dialog must not replace the Hub while an RDR job runs or waits for a package result.
        if (isSelfId(id) && GameJobs.blocksSelfUpdate(context)) { state(id, "error", "game.busyJob"); emit(); return; }
        try {
            JSONObject saved = new JSONObject(prefs.getString("ready." + id, "{}"));
            if (saved.optBoolean("personal")) validatePersonalBaseline(mod(id), saved.optJSONObject("revision"));
            Intent confirmation = new Intent(intent);
            if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
                confirmation.setFlags(confirmation.getFlags() & ~Intent.FLAG_ACTIVITY_NEW_TASK);
                activity.startActivity(confirmation);
            } else context.startActivity(confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }
        catch (HubException e) { discard(id); stateError(id, e); }
        catch (Exception e) { retryConfirmation(id); stateError(id, e); }
    }
    private synchronized void retryConfirmation(String id) {
        confirmations.remove(id);
        JSONObject mod = mods.get(id);
        if (mod != null) { put(mod, "canConfirm", false); put(mod, "canInstall", new File(downloads, id + ".apk").isFile()); }
        UpdateService.clearConfirmation(context, id);
    }
    /** Deletes only staged updater files. Installed apps, game data and saves are never touched. */
    public void discard(String id) {
        try {
            synchronized (this) {
                JSONObject mod = mod(id);
                if (busy) return;
                int sessionId = prefs.getInt("session." + id, -1);
                // Clear the expected ID first, so an abandoned session callback cannot affect new work.
                prefs.edit().remove("session." + id).remove("ready." + id).remove("partial." + id).commit();
                if (sessionId >= 0) { try { context.getPackageManager().getPackageInstaller().abandonSession(sessionId); } catch (Exception ignored) { } }
                confirmations.remove(id); UpdateService.clearConfirmation(context, id);
                new File(downloads, id + ".part").delete(); new File(downloads, id + ".apk").delete();
                new File(downloads, id + ".prepared").delete();
                if (isSelf(mod)) selfPendingFile(context).delete();
                put(mod, "canInstall", false); put(mod, "canConfirm", false); put(mod, "canResume", false); put(mod, "resumeBytes", 0);
                put(mod, "status", "unknown"); scanInstalled(mod); recordHistory(mod);
            }
            emit();
        } catch (Exception e) { stateError(id, e); }
    }
    public void launch(String id) {
        try {
            JSONObject mod = mod(id);
            Intent launch = context.getPackageManager().getLaunchIntentForPackage(mod.optString("installedPackageName", mod.optString("packageName")));
            if (launch == null) throw new HubException("core.error.launchUnavailable");
            context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) { stateError(id, e); }
    }
    public void cancel() {
        if (!transferring) return;
        canceled.set(true);
        HttpURLConnection connection = activeConnection;
        if (connection != null) connection.disconnect();
    }
    public void onPackageChanged() {
        synchronized (this) { for (JSONObject mod : mods.values()) {
            if (mod.optBoolean("canInstall")) {
                try {
                    JSONObject saved = new JSONObject(prefs.getString("ready." + mod.optString("id"), "{}"));
                    if (saved.optBoolean("personal")) validatePersonalBaseline(mod, saved.optJSONObject("revision"));
                    if (readyStale(mod, saved)) { discard(mod.optString("id")); continue; }
                } catch (Exception failure) { discard(mod.optString("id")); stateError(mod.optString("id"), failure); continue; }
            }
            if ("permission_required".equals(mod.optString("status")) && context.getPackageManager().canRequestPackageInstalls()) {
                put(mod, "status", "ready"); message(mod, "core.permissionGranted");
            }
            scanInstalled(mod);
        } }
        emit();
    }
    /** True when the installed package can no longer take the saved APK: it is older than the installed build
     *  or the installed build lacks the pinned signer. The ready state would otherwise keep offering it, and
     *  refresh() skips a mod with canInstall, so the stale offer would never be re-evaluated. */
    private boolean readyStale(JSONObject mod, JSONObject saved) throws Exception {
        PackageInfo installed = getInstalled(mod.optString("installedPackageName", mod.optString("packageName")));
        if (installed == null) return false;
        String pin = saved.optBoolean("personal") ? "" : mod.optString("signerSha256").toLowerCase(java.util.Locale.ROOT);
        boolean signerMismatch = UpdatePolicy.validDigest(pin) && !signers(installed, true).contains(pin);
        return !UpdatePolicy.readyInstallable(code(installed), saved.optLong("code", -1), signerMismatch);
    }
    private void recoverReady(JSONObject mod) {
        String id = mod.optString("id");
        File apk = new File(downloads, id + ".apk");
        String saved = prefs.getString("ready." + id, "");
        if (saved.isEmpty() || !apk.isFile()) return;
        try {
            JSONObject metadata = new JSONObject(saved);
            if (metadata.optBoolean("personal")) validatePersonalBaseline(mod, metadata.optJSONObject("revision"));
            if (readyStale(mod, metadata)) { discard(id); return; }
            put(mod, "candidateVersion", metadata.optString("version")); put(mod, "candidateCode", metadata.optLong("code"));
            if (metadata.has("revision")) put(mod, "candidateRevision", metadata.getJSONObject("revision"));
            put(mod, "preparedPersonalUpdate", metadata.optBoolean("personal"));
            put(mod, "canInstall", true); put(mod, "canDownload", false); put(mod, "status", "ready");
            message(mod, "core.readyRecovered");
        } catch (Exception failure) {
            discard(id); stateError(id, failure);
        }
    }
    // ---------------------------------------------------------------------------------------------
    // Game-build package operations (docs/GAME-BUILD-PACK.md 9.4). Called from the game job thread,
    // never from the UI thread. They do not use the engine's busy flag: the cross-worker lock is
    // <files>/rdr-jobs/active, owned by the job.

    private static final class GameConfirmation {
        final Intent intent; final String kind; final String packageName;
        /** elapsedRealtime when the Hub last opened this dialog (0 = never). */
        volatile long openedAt;
        GameConfirmation(Intent intent, String kind, String packageName) { this.intent = intent; this.kind = kind; this.packageName = packageName; }
    }
    /**
     * After the Hub opened a game dialog it is not offered again for this long. The PENDING_USER_ACTION intent stays held until
     * the final status arrives, and a big set (8 GB) installs for tens of seconds after the player confirmed: opening the same
     * session's dialog again then asked the player to confirm an install that was already running, and a second approval that
     * landed while the system unpacked the native libraries failed the install (errorCode -18). A dialog the player closes
     * without confirming aborts the session, so its result arrives at once and Retry follows; this delay only covers a dialog
     * that never showed up.
     */
    static final long GAME_CONFIRM_REOPEN_MS = 120_000;
    private final PackagePort gamePort = new GamePackagePort();
    private volatile HttpURLConnection gameConnection;

    /** The production PackagePort. Results arrive in <files>/rdr-jobs/<runId>/package-op.json. */
    public PackagePort packagePort() { return gamePort; }

    private final class GamePackagePort implements PackagePort {
        @Override public int install(String runId, String packageName, List<Apk> apks, boolean inherit) throws Exception {
            checkGameTarget(runId, packageName);
            if (apks == null || apks.isEmpty() || apks.size() > 32) throw new HubException("game.installFailed");
            Set<String> seen = new HashSet<>();
            long total = 0; File base = null;
            for (Apk apk : apks) {
                if (apk == null || apk.file == null || !apk.file.isFile() || apk.file.length() <= 0) throw new HubException("game.installFailed");
                boolean isBase = "base".equals(apk.split);
                if ((!isBase && !UpdatePolicy.validSplitName(apk.split)) || !seen.add(apk.split)) throw new HubException("game.installFailed");
                if (isBase) base = apk.file;
                total += apk.file.length();
            }
            if (base == null && !inherit) throw new HubException("game.installFailed");
            if (base != null) {
                PackageInfo archive = context.getPackageManager().getPackageArchiveInfo(base.getAbsolutePath(), 0);
                if (archive == null || !packageName.equals(archive.packageName)) throw new HubException("core.error.wrongPackage");
            }
            PackageInstaller installer = context.getPackageManager().getPackageInstaller();
            abandon(runId); // a retry of the same run replaces its uncommitted sessions
            PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(inherit ? PackageInstaller.SessionParams.MODE_INHERIT_EXISTING : PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(packageName); params.setSize(total);
            if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(userActionRequirement);
            int sessionId = installer.createSession(params);
            rememberGameSession(runId, sessionId);
            boolean committed = false;
            try (PackageInstaller.Session session = installer.openSession(sessionId)) {
                byte[] buffer = new byte[1 << 20];
                for (Apk apk : apks) {
                    String name = "base".equals(apk.split) ? "base.apk" : "split_" + apk.split + ".apk";
                    long length = apk.file.length(), copied = 0; int count;
                    try (InputStream in = new FileInputStream(apk.file); OutputStream out = session.openWrite(name, 0, length)) {
                        while ((count = in.read(buffer)) != -1) {
                            if (Thread.currentThread().isInterrupted()) throw new HubException("game.cancelled");
                            copied += count;
                            if (copied > length) throw new HubException("game.installFailed");
                            out.write(buffer, 0, count);
                        }
                        if (copied != length) throw new HubException("game.installFailed");
                        session.fsync(out);
                    }
                }
                PendingIntent pending = PendingIntent.getBroadcast(context, sessionId, gameOpIntent(runId, "install", sessionId, packageName), gameOpFlags());
                session.commit(pending.getIntentSender());
                committed = true;
            } finally {
                if (!committed) {
                    try { installer.abandonSession(sessionId); } catch (Exception ignored) { }
                    forgetGameSession(runId, sessionId);
                }
            }
            return sessionId;
        }
        @Override public void uninstall(String runId, String packageName) throws Exception {
            checkGameTarget(runId, packageName);
            if (getInstalled(packageName) == null) {
                // Idempotent resume: already gone (the package is visible through <queries>), so report success at once.
                writePackageOp(runId, "uninstall", "not-installed", 0, PackageInstaller.STATUS_SUCCESS);
                return;
            }
            PendingIntent pending = PendingIntent.getBroadcast(context, ("uninstall:" + runId).hashCode(), gameOpIntent(runId, "uninstall", 0, packageName), gameOpFlags());
            context.getPackageManager().getPackageInstaller().uninstall(packageName, pending.getIntentSender());
        }
        @Override public void abandon(String runId) { abandonGameSessions(runId, false); }
        @Override public void abandonCommitted(String runId) { abandonGameSessions(runId, true); }
        private void abandonGameSessions(String runId, boolean committedToo) {
            if (!UpdatePolicy.validRunId(runId)) return;
            PackageInstaller installer = context.getPackageManager().getPackageInstaller();
            for (int sessionId : gameSessions(runId)) {
                PackageInstaller.SessionInfo info = null;
                try { info = installer.getSessionInfo(sessionId); } catch (Exception ignored) { }
                if (info == null) { forgetGameSession(runId, sessionId); continue; }
                if (!committedToo && Build.VERSION.SDK_INT >= 29 && info.isCommitted()) continue;
                try { installer.abandonSession(sessionId); } catch (Exception ignored) { }
                forgetGameSession(runId, sessionId);
            }
        }
        @Override public File download(String url, long size, String sha256, File dest, java.util.function.LongConsumer progress) throws Exception {
            return downloadGameFile(url, size, sha256, dest, progress);
        }
        @Override public String latestReleaseJson(String repo) throws Exception {
            return latestRelease(repo, true).toString();
        }
    }
    private void checkGameTarget(String runId, String packageName) throws HubException {
        if (!UpdatePolicy.validRunId(runId) || packageName == null || !packageName.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
                || packageName.length() > 200 || packageName.equals(context.getPackageName())) throw new HubException("game.installFailed");
    }
    private Intent gameOpIntent(String runId, String kind, int sessionId, String packageName) {
        return new Intent(context, InstallResultReceiver.class).setAction(ACTION_GAME_OP_RESULT)
                .setData(Uri.parse("vrmods-op:" + kind + "/" + runId + "/" + sessionId))
                .putExtra("runId", runId).putExtra("kind", kind).putExtra("hubSessionId", sessionId).putExtra("packageName", packageName);
    }
    private static int gameOpFlags() { return PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0); }
    private synchronized List<Integer> gameSessions(String runId) {
        List<Integer> result = new ArrayList<>();
        try { JSONArray ids = new JSONArray(prefs.getString("gameSessions." + runId, "[]")); for (int i = 0; i < ids.length(); i++) result.add(ids.getInt(i)); }
        catch (JSONException ignored) { }
        return result;
    }
    private synchronized void rememberGameSession(String runId, int sessionId) throws HubException {
        List<Integer> ids = gameSessions(runId);
        if (!ids.contains(sessionId)) ids.add(sessionId);
        if (!prefs.edit().putString("gameSessions." + runId, new JSONArray(ids).toString()).commit()) throw new HubException("game.installFailed");
    }
    private synchronized void forgetGameSession(String runId, int sessionId) {
        List<Integer> ids = gameSessions(runId);
        ids.remove(Integer.valueOf(sessionId));
        if (ids.isEmpty()) prefs.edit().remove("gameSessions." + runId).commit();
        else prefs.edit().putString("gameSessions." + runId, new JSONArray(ids).toString()).commit();
    }
    /** Called by InstallResultReceiver for a game-job result. Returns the runId to resume, or null for an invalid callback. */
    String gameOpResult(Intent intent) {
        String runId = intent.getStringExtra("runId"), kind = intent.getStringExtra("kind"), packageName = intent.getStringExtra("packageName");
        if (!UpdatePolicy.validRunId(runId) || !("install".equals(kind) || "uninstall".equals(kind))) return null;
        int sessionId = intent.getIntExtra("hubSessionId", 0);
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm == null) { status = PackageInstaller.STATUS_FAILURE; message = "no-confirmation-intent"; }
            else {
                synchronized (this) {
                    // the same session asking again keeps the time the Hub opened its dialog
                    GameConfirmation old = gameConfirmations.get(runId), fresh = new GameConfirmation(confirm, kind, packageName == null ? "" : packageName);
                    if (old != null && old.kind.equals(fresh.kind)) fresh.openedAt = old.openedAt;
                    gameConfirmations.put(runId, fresh);
                }
                UpdateService.showConfirmation(context, runId, confirm);
            }
        }
        if (status != PackageInstaller.STATUS_PENDING_USER_ACTION) {
            synchronized (this) { gameConfirmations.remove(runId); }
            UpdateService.clearConfirmation(context, runId);
            if ("install".equals(kind)) forgetGameSession(runId, sessionId);
        }
        try { writePackageOp(runId, kind, message, sessionId, status); } catch (IOException ignored) { }
        synchronized (this) { for (JSONObject mod : mods.values()) if (!isSelf(mod)) scanInstalled(mod); }
        emit();
        return runId;
    }
    private void writePackageOp(String runId, String kind, String message, int sessionId, int status) throws IOException {
        File file = new File(new File(new File(context.getFilesDir(), "rdr-jobs"), runId), "package-op.json");
        writeAtomic(file, UpdatePolicy.packageOpJson(kind, message, sessionId, status, System.currentTimeMillis()));
    }
    /** Opens the pending system dialog of a game-job install/uninstall. Returns false when none is pending. */
    public boolean confirmGameOp(String runId, Activity activity) {
        Intent intent; GameConfirmation pending;
        synchronized (this) { pending = runId == null ? null : gameConfirmations.get(runId); intent = pending == null ? null : pending.intent; }
        if (intent == null) return false;
        // opened a moment ago: the player already has it (or confirmed it and the install runs); never a second dialog
        if (!reopenable(pending)) { emit(); return true; }
        pending.openedAt = SystemClock.elapsedRealtime();
        UpdateService.clearConfirmation(context, runId);
        try {
            Intent confirmation = new Intent(intent);
            if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
                confirmation.setFlags(confirmation.getFlags() & ~Intent.FLAG_ACTIVITY_NEW_TASK);
                activity.startActivity(confirmation);
            } else context.startActivity(confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (RuntimeException closed) {
            synchronized (this) { gameConfirmations.remove(runId); }
            UpdateService.clearConfirmation(context, runId);
            emit();
            return false;
        }
    }
    public synchronized boolean gameConfirmationPending(String runId) { return runId != null && gameConfirmations.containsKey(runId); }
    /** True when the pending dialog of this run may be opened (again) by the player: never opened, or opened long ago. */
    public synchronized boolean gameConfirmationOpenable(String runId) { return runId != null && reopenable(gameConfirmations.get(runId)); }
    /** True while the Hub's dialog of this run was opened recently and its result is still out. */
    public synchronized boolean gameConfirmationOpened(String runId) { GameConfirmation c = runId == null ? null : gameConfirmations.get(runId); return c != null && !reopenable(c); }
    private static boolean reopenable(GameConfirmation c) {
        // an uninstall dialog may be opened again at once (a second one only removes the same package); the delay guards installs
        return c != null && ("uninstall".equals(c.kind) || c.openedAt == 0 || SystemClock.elapsedRealtime() - c.openedAt >= GAME_CONFIRM_REOPEN_MS);
    }
    private synchronized String gameRunFor(String modId) {
        JSONObject mod = mods.get(modId);
        if (mod == null) return null;
        Set<String> packages = new HashSet<>();
        packages.add(mod.optString("packageName"));
        JSONArray alternatives = mod.optJSONArray("packageNames");
        if (alternatives != null) for (int i = 0; i < alternatives.length(); i++) packages.add(alternatives.optString(i));
        for (Map.Entry<String, GameConfirmation> entry : gameConfirmations.entrySet())
            if (packages.contains(entry.getValue().packageName)) return entry.getKey();
        return null;
    }
    /** Disconnects a running PackagePort download; the job thread then fails with an IOException. */
    public void cancelGameTransfer() { HttpURLConnection connection = gameConnection; if (connection != null) connection.disconnect(); }
    private File downloadGameFile(String url, long size, String sha256, File dest, java.util.function.LongConsumer progress) throws Exception {
        if (!UpdatePolicy.allowedUrl(url)) throw new HubException("core.error.unsafeUrl");
        if (size <= 0 || size > MAX_ASSET) throw new HubException("core.error.invalidSize");
        if (!UpdatePolicy.validDigest(sha256)) throw new HubException("core.error.invalidDigest");
        String digest = sha256.toLowerCase(java.util.Locale.ROOT);
        File target = dest.getCanonicalFile();
        File external = context.getExternalFilesDir(null);
        String internalRoot = context.getFilesDir().getCanonicalPath() + File.separator;
        if (!target.getPath().startsWith(internalRoot) && (external == null || !target.getPath().startsWith(external.getCanonicalPath() + File.separator)))
            throw new HubException("core.error.saveApk");
        if (target.isFile() && target.length() == size && digest.equals(sha256(target))) return target;
        File part = new File(target.getPath() + ".part"), meta = new File(target.getPath() + ".part.json");
        target.getParentFile().mkdirs();
        long offset = 0;
        try {
            JSONObject previous = new JSONObject(meta.isFile() ? readFileText(meta, 4096) : "{}");
            if (part.isFile() && part.length() <= size && UpdatePolicy.resumeIdentity(url, size, digest, previous.optString("url"), previous.optLong("size"), previous.optString("digest")))
                offset = part.length();
        } catch (Exception ignored) { offset = 0; }
        if (offset == 0) { part.delete(); writeAtomic(meta, new JSONObject().put("url", url).put("size", size).put("digest", digest).toString()); }
        long needed = size - offset + 16 * MIB;
        if (new StatFs(target.getParentFile().getAbsolutePath()).getAvailableBytes() < needed) throw new HubException("core.error.storage", (needed + MIB - 1) / MIB);
        long received = offset;
        if (offset < size) {
            HttpURLConnection connection = connect(url, offset, size);
            gameConnection = connection;
            try {
                if (connection.getResponseCode() != 206) received = 0;
                long contentLength = connection.getContentLengthLong();
                if (contentLength > 0 && contentLength != size - received) throw new HubException("core.error.sizeChanged");
                try (InputStream in = connection.getInputStream(); FileOutputStream out = new FileOutputStream(part, received > 0)) {
                    byte[] buffer = new byte[65536]; int count; long lastProgress = 0;
                    if (progress != null) progress.accept(received);
                    while ((count = in.read(buffer)) != -1) {
                        if (Thread.currentThread().isInterrupted()) throw new HubException("game.cancelled");
                        received += count;
                        if (received > size) throw new HubException("core.error.sizeExceeded");
                        out.write(buffer, 0, count);
                        long now = System.currentTimeMillis();
                        if (progress != null && now - lastProgress > 350) { progress.accept(received); lastProgress = now; }
                    }
                    out.getFD().sync();
                }
            } finally { connection.disconnect(); gameConnection = null; }
        }
        if (progress != null) progress.accept(received);
        if (received != size || part.length() != size) throw new HubException("core.error.incompleteDownload");
        if (!digest.equals(sha256(part))) { part.delete(); meta.delete(); throw new HubException("core.error.checksumMismatch"); }
        if (target.exists() && !target.delete()) throw new HubException("core.error.clearDownload");
        if (!part.renameTo(target)) throw new HubException("core.error.saveApk");
        meta.delete();
        return target;
    }

    // ---------------------------------------------------------------------------------------------
    // Hub self-update bookkeeping (docs/GAME-BUILD-PACK.md sections 6, 9.1 and 9.3 guard 4).

    private static boolean isSelfId(String id) { return SELF_ID.equals(id); }
    public static long ownVersionCode(Context context) {
        try { return code(context.getPackageManager().getPackageInfo(context.getPackageName(), 0)); }
        catch (PackageManager.NameNotFoundException e) { return 0; }
    }
    public static String ownVersionName(Context context) {
        try { String name = context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName; return name == null ? "" : name; }
        catch (PackageManager.NameNotFoundException e) { return ""; }
    }
    /** True while an RDR job is not terminal (<files>/rdr-jobs/active exists). Self-update commits are refused then. */
    public static boolean gameJobActive(Context context) { return new File(new File(context.getFilesDir(), "rdr-jobs"), "active").exists(); }
    public static File selfPendingFile(Context context) { return new File(new File(context.getFilesDir(), "self-update"), "pending.json"); }
    /**
     * True while a self-update commit is younger than 1 h, or while its install session still exists (for example a
     * system dialog left open for longer); no game job may start or continue then (guard 4).
     */
    public static boolean selfUpdatePending(Context context) {
        long[] pending = readSelfPending(selfPendingFile(context));
        long age = pending == null ? -1 : System.currentTimeMillis() - pending[0];
        if (pending != null && age < SELF_PENDING_MAX_AGE && age > -SELF_PENDING_MAX_AGE) return true;
        int session = context.getSharedPreferences("updates", Context.MODE_PRIVATE).getInt("session." + SELF_ID, -1);
        if (session < 0) return false;
        try { return context.getPackageManager().getPackageInstaller().getSessionInfo(session) != null; }
        catch (RuntimeException unknown) { return false; }
    }
    private static long[] readSelfPending(File file) {
        if (!file.isFile()) return null;
        try { JSONObject json = new JSONObject(readFileText(file, 4096)); return new long[]{json.getLong("ts"), json.getLong("versionCode")}; }
        catch (Exception invalid) { return new long[]{0, 0}; }
    }
    /** Removes a finished or obsolete self-update: pending.json and a staged APK that is not newer than the running Hub. */
    private synchronized void cleanSelfUpdate() {
        long own = ownVersionCode(context);
        File pendingFile = selfPendingFile(context);
        long[] pending = readSelfPending(pendingFile);
        if (pending != null && (pending[1] <= 0 || own >= pending[1])) pendingFile.delete();
        try {
            JSONObject saved = new JSONObject(prefs.getString("ready." + SELF_ID, "{}"));
            if (saved.has("code") && saved.optLong("code") <= own) {
                prefs.edit().remove("ready." + SELF_ID).remove("session." + SELF_ID).commit();
                new File(downloads, SELF_ID + ".apk").delete();
            }
        } catch (JSONException ignored) { }
    }
    /**
     * MY_PACKAGE_REPLACED handling. Returns the new versionName when this replacement completed the Hub's own
     * pending self-update (own versionCode == pending versionCode), otherwise null. Always cleans up.
     */
    public static String onSelfReplaced(Context context) {
        long[] pending = readSelfPending(selfPendingFile(context));
        boolean completed = pending != null && pending[1] > 0 && pending[1] == ownVersionCode(context);
        HubEngine engine = get(context); // the constructor already runs cleanSelfUpdate on a cold start
        engine.cleanSelfUpdate();
        engine.onPackageChanged();
        return completed ? ownVersionName(context) : null;
    }
    private static void writeAtomic(File file, String text) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new HubException("core.error.saveApk");
        File temporary = new File(parent, file.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temporary)) { out.write(text.getBytes(StandardCharsets.UTF_8)); out.getFD().sync(); }
        if (!temporary.renameTo(file)) {
            file.delete();
            if (!temporary.renameTo(file)) { temporary.delete(); throw new HubException("core.error.saveApk"); }
        }
    }
    private static String readFileText(File file, int limit) throws IOException {
        try (InputStream in = new FileInputStream(file)) { return readText(in, limit); }
    }

    private void checkCanceled() throws IOException { if (canceled.get()) throw new HubException("core.canceled"); }
    private HttpURLConnection connect(String address) throws IOException { return connect(address, 0, -1); }
    private HttpURLConnection connect(String address, long offset, long expectedSize) throws IOException {
        String current = address;
        for (int redirect = 0; redirect <= 5; redirect++) {
            if (!UpdatePolicy.allowedUrl(current)) throw new HubException("core.error.unsafeUrl");
            HttpURLConnection connection = transport.open(new URL(current));
            connection.setInstanceFollowRedirects(false); connection.setConnectTimeout(20000); connection.setReadTimeout(30000);
            connection.setRequestProperty("User-Agent", "VR-Mods-Hub/0.1 Android");
            connection.setRequestProperty("Accept", current.startsWith("https://api.github.com/") ? "application/vnd.github+json" : "application/octet-stream");
            connection.setRequestProperty("Accept-Encoding", "identity");
            if (offset > 0) connection.setRequestProperty("Range", "bytes=" + offset + "-");
            int status;
            try { status = connection.getResponseCode(); }
            catch (IOException e) { connection.disconnect(); throw e; }
            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                String next = connection.getHeaderField("Location"); connection.disconnect();
                if (next == null) throw new HubException("core.error.missingRedirect");
                current = new URL(new URL(current), next).toString(); continue;
            }
            if (status == 206 && offset > 0) {
                if (!UpdatePolicy.validContentRange(connection.getHeaderField("Content-Range"), offset, expectedSize)) {
                    connection.disconnect(); throw new HubException("core.error.sizeChanged");
                }
                return connection;
            }
            if (status != 200) {
                if ((status == 403 || status == 429) && current.startsWith("https://api.github.com/")) {
                    long retryAt = UpdatePolicy.rateLimitRetryAt(connection.getHeaderField("x-ratelimit-remaining"),
                            connection.getHeaderField("x-ratelimit-reset"), connection.getHeaderField("retry-after"), System.currentTimeMillis());
                    prefs.edit().putLong("gh.retryAt", retryAt).apply();
                }
                connection.disconnect();
                if (status == 403 || status == 429) throw new HubException("core.error.rateLimit");
                if (status == 404) throw new HubException("core.error.releaseMissing");
                throw new HubException("core.error.http", status);
            }
            return connection;
        }
        throw new HubException("core.error.redirects");
    }
    private static String readText(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(); byte[] bytes = new byte[8192]; int count;
        while ((count = in.read(bytes)) != -1) { if (out.size() + count > limit) throw new HubException("core.error.responseTooLarge"); out.write(bytes, 0, count); }
        return out.toString(StandardCharsets.UTF_8.name());
    }
    private static String sha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) { byte[] bytes = new byte[65536]; int count; while ((count = in.read(bytes)) != -1) digest.update(bytes, 0, count); }
        return hex(digest.digest());
    }
    private static String hex(byte[] bytes) { StringBuilder out = new StringBuilder(bytes.length * 2); for (byte value : bytes) out.append(String.format(java.util.Locale.ROOT, "%02x", value & 255)); return out.toString(); }
    private static String clip(String text, int max) { return text.length() <= max ? text : text.substring(0, max); }
}
