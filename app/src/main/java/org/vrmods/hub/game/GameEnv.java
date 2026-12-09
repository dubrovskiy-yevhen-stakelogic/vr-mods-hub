package org.vrmods.hub.game;

import android.content.Context;
import android.content.pm.InstallSourceInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import android.os.StatFs;
import android.os.storage.StorageManager;
import org.json.JSONArray;
import org.json.JSONObject;
import org.vrmods.hub.build.GameJob;
import org.vrmods.hub.build.InstalledSet;
import org.vrmods.hub.build.Journal;
import org.vrmods.hub.build.Json;
import org.vrmods.hub.build.PackagePort;
import org.vrmods.hub.build.RecipePack;
import org.vrmods.hub.build.ShellBackend;
import org.vrmods.hub.core.HubEngine;
import org.vrmods.hub.core.HubException;
import org.vrmods.hub.core.PersonalFeed;
import org.vrmods.hub.personal.ModAuthority;
import org.vrmods.hub.personal.SigningKeyVault;
import org.vrmods.hub.personal.SigningKeys;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Android implementation of {@link GameJob.Env} (docs/GAME-BUILD-PACK.md 9.1 file layout). */
public final class GameEnv implements GameJob.Env {
    public static final String MOD_ID = "rdr1";
    private final Context context;
    private final SigningKeyVault vault;
    private volatile JSONObject catalogMod;

    public GameEnv(Context context) {
        this.context = context.getApplicationContext();
        this.vault = new SigningKeyVault(this.context);
    }

    public Context context() { return context; }
    public File jobsDir() { return new File(context.getFilesDir(), "rdr-jobs"); }
    public File activeFile() { return new File(jobsDir(), GameJob.ACTIVE_FILE); }
    private File ext() {
        File ext = context.getExternalFilesDir(null);
        return ext != null ? ext : context.getFilesDir(); // prefers the shell-readable external dir
    }

    @Override public long now() { return System.currentTimeMillis(); }
    @Override public File runDir(String runId) { return new File(jobsDir(), runId); }
    @Override public File setDir(String runId) { return new File(new File(ext(), "rdr-set"), runId); }
    @Override public File savesDir(String runId) { return new File(new File(ext(), "rdr-saves"), runId); }
    @Override public File stockManifestFile(String packageName, long versionCode) {
        return new File(new File(new File(context.getFilesDir(), "rdr-stock"), packageName + "-" + versionCode), "AndroidManifest.xml");
    }
    @Override public long allocatableBytes() throws IOException {
        File dir = ext();
        try {
            StorageManager storage = context.getSystemService(StorageManager.class);
            UUID volume = storage.getUuidForPath(dir);
            return storage.getAllocatableBytes(volume);
        } catch (Exception fallback) {
            return new StatFs(dir.getAbsolutePath()).getAvailableBytes();
        }
    }
    @Override public boolean selfUpdatePending() { return HubEngine.selfUpdatePending(context); }
    @Override public long hubVersionCode() { return HubEngine.ownVersionCode(context); }
    @Override public String hubPackageName() { return context.getPackageName(); }

    /** The bundled catalog's rdr1 entry (read once). */
    public JSONObject catalogMod() throws IOException {
        JSONObject cached = catalogMod;
        if (cached != null) return cached;
        try (InputStream in = context.getAssets().open("catalog.json")) {
            JSONArray mods = new JSONObject(new String(read(in, 1 << 20), StandardCharsets.UTF_8)).getJSONArray("mods");
            for (int i = 0; i < mods.length(); i++) if (MOD_ID.equals(mods.getJSONObject(i).optString("id"))) { catalogMod = mods.getJSONObject(i); return catalogMod; }
        } catch (Exception e) { throw new IOException("core.error.catalog", e); }
        throw new IOException("core.error.catalog");
    }
    @Override public List<Map<String, Object>> catalogTargets() {
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            JSONArray targets = catalogMod().getJSONObject("gameBuild").getJSONArray("targets");
            for (int i = 0; i < targets.length(); i++) out.add(Json.asObject(Json.parse(targets.getJSONObject(i).toString())));
        } catch (Exception ignored) { }
        return out;
    }
    @Override public List<String> refusedPackages() {
        List<String> out = new ArrayList<>();
        try {
            JSONArray refused = catalogMod().getJSONObject("gameBuild").optJSONArray("refused");
            for (int i = 0; refused != null && i < refused.length(); i++) out.add(refused.getJSONObject(i).getString("packageName"));
        } catch (Exception ignored) { }
        return out;
    }

    @Override public GameJob.Installed probe(String packageName) throws IOException {
        GameJob.Installed result = new GameJob.Installed();
        InstalledSet.Input in = result.input;
        in.packageName = packageName;
        if (Build.VERSION.SDK_INT < 28) throw new IOException("game.unsupportedInstall"); // signing info and long versionCode
        PackageInfo info;
        try { info = context.getPackageManager().getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES); }
        catch (PackageManager.NameNotFoundException absent) { in.installed = false; return result; }
        in.installed = true;
        in.versionCode = info.getLongVersionCode();
        in.signerSha256 = signers(info);
        List<String> splits = new ArrayList<>();
        String[] names = info.splitNames, dirs = info.applicationInfo.splitSourceDirs;
        File base = new File(info.applicationInfo.sourceDir);
        result.apks.put("base", base);
        if (names != null) for (int i = 0; i < names.length; i++) {
            splits.add(names[i]);
            if (dirs != null && i < dirs.length) result.apks.put(names[i], new File(dirs[i]));
        }
        in.splitNames = splits;
        if (base.isFile()) InstalledSet.readBase(base, in);
        in.signerHeld = in.signerSha256.size() == 1 && vault.contains(in.signerSha256.get(0));
        try {
            String installer;
            if (Build.VERSION.SDK_INT >= 30) {
                InstallSourceInfo source = context.getPackageManager().getInstallSourceInfo(packageName);
                installer = source.getInstallingPackageName();
            } else installer = context.getPackageManager().getInstallerPackageName(packageName);
            result.installer = installer == null ? "" : installer;
        } catch (Exception unknown) { result.installer = ""; }
        return result;
    }

    static List<String> signers(PackageInfo info) {
        List<String> out = new ArrayList<>();
        try {
            Signature[] signatures = info.signingInfo == null ? null : info.signingInfo.getApkContentsSigners();
            if (signatures != null) for (Signature s : signatures) out.add(SigningKeys.hex(MessageDigest.getInstance("SHA-256").digest(s.toByteArray())));
        } catch (Exception ignored) { }
        Collections.sort(out);
        return out;
    }

    @Override public GameJob.Key ensureHubKey() throws Exception {
        HubKeys keys = new HubKeys(context);
        SigningKeys.KeyMaterial material = keys.ensure();
        keys.ensureExported(); // the PC kit can use the export; a failure is game.storage
        return new GameJob.Key(material.privateKey, material.certificates);
    }
    @Override public GameJob.Key loadKey(String sha256) throws Exception {
        SigningKeys.KeyMaterial material = vault.load(sha256);
        return new GameJob.Key(material.privateKey, material.certificates);
    }

    /** The feed's asset for (package, variant): the same selection the Updates page shows (PersonalFeed, section 6). */
    @Override public GameJob.Release findRelease(String packageName, String engineVariant) throws Exception {
        JSONObject mod = new JSONObject(catalogMod().toString());
        mod.put("installedPackageName", packageName).put("installedEngineVariant", engineVariant).put("installed", true);
        String json = HubEngine.get(context).packagePort().latestReleaseJson(mod.getString("repo"));
        JSONObject release = new JSONObject(json);
        if (release.optBoolean("draft") || release.optBoolean("prerelease")) throw new HubException("core.error.noStableRelease");
        PersonalFeed.apply(mod, release);
        JSONArray candidates = mod.optJSONArray("personalCandidates");
        if (candidates == null || candidates.length() != 1) throw new HubException("core.error.noCompatibleAsset");
        JSONObject c = candidates.getJSONObject(0);
        return new GameJob.Release(c.getString("name"), c.getString("url"), c.getLong("size"), c.getString("sha256"), c.getString("version"));
    }
    @Override public RecipePack.Trust trust() {
        try (InputStream in = context.getAssets().open(ModAuthority.ASSET)) { return ModAuthority.load(in); }
        catch (IOException e) { return keyId -> null; }
    }
    @Override public PackagePort port() { return HubEngine.get(context).packagePort(); }
    @Override public ShellBackend shell() {
        ShellBackend override = GameJobService.shellOverride;
        return override != null ? override : LocalAdbShell.get(context);
    }
    @Override public void checkArchive(File base, String packageName, long versionCode) throws IOException {
        PackageInfo archive = context.getPackageManager().getPackageArchiveInfo(base.getAbsolutePath(), 0);
        if (archive == null || !packageName.equals(archive.packageName) || archive.getLongVersionCode() != versionCode)
            throw new IOException("game.signingFailed");
    }
    @Override public boolean cancelRequested(String runId) { return GameJobs.get(context).cancelRequested(runId); }
    /** The dialog intent of a game op lives only in HubEngine's memory; after a restart it is gone. */
    @Override public boolean confirmationPending(String runId) { return HubEngine.get(context).gameConfirmationPending(runId); }
    /** The installed game's app uid (the owner its own files/rdrvr folder must have), or -1 when it is not installed. */
    @Override public int gameUid(String packageName) {
        try { return context.getPackageManager().getApplicationInfo(packageName, 0).uid; }
        catch (PackageManager.NameNotFoundException absent) { return -1; }
    }
    @Override public void progress(Journal journal, String phase, long done, long total) { GameJobs.get(context).progress(journal.runId(), phase, done, total); }
    @Override public void sleep(long ms) throws InterruptedException { Thread.sleep(ms); }
    @Override public String errorKey(Throwable error) {
        if (error instanceof HubException) return ((HubException) error).key;
        if (error instanceof java.net.UnknownHostException) return "core.error.offline";
        if (error instanceof java.net.SocketTimeoutException) return "core.error.timeout";
        if (error instanceof javax.net.ssl.SSLException) return "core.error.tls";
        return null;
    }

    // ---- flow c1 folder source (section 14) ----

    /** MediaStore relative path of the Hub's own save copies (the shell writes the same folder in the shell source). */
    static final String DOCS_COPY_PATH = android.os.Environment.DIRECTORY_DOCUMENTS + "/VRModsHub/rdr1-saves/";

    @Override public boolean savesFolderChosen() { return SavesFolder.chosen(context); }
    @Override public org.vrmods.hub.build.PickedSaves.Copy copyPickedSaves(String runId, File dest) throws IOException { return SavesFolder.copy(context, dest); }
    @Override public String readPickedSaveList(String runId) throws IOException { return SavesFolder.readList(context); }
    @Override public void releaseSavesFolder() { SavesFolder.release(context); }

    /**
     * Writes {@code Documents/VRModsHub/rdr1-saves/<docsDir>/<rel>} through MediaStore (no storage permission, the same
     * pattern as {@link HubKeys#ensureExported}). An own file of the same name is overwritten; a renamed file
     * (MediaStore adds " (1)" on a clash with another app's file) is removed again and counts as a failure
     * ({@code game.savesChanged}: the job then uses a new folder name).
     */
    @Override public void writeDocsCopy(String docsDir, Map<String, File> relToFile) throws IOException {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !org.vrmods.hub.build.ShellQuote.safeName(docsDir)) throw new IOException("game.storage");
        android.content.ContentResolver resolver = context.getContentResolver();
        android.net.Uri collection = android.provider.MediaStore.Files.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY);
        for (Map.Entry<String, File> e : relToFile.entrySet()) {
            String[] place = docsPlace(docsDir, e.getKey());
            android.net.Uri target = findOwnDocsFile(resolver, collection, place[0], place[1]);
            boolean created = false;
            try {
                if (target == null) {
                    android.content.ContentValues values = new android.content.ContentValues();
                    values.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, place[1]);
                    values.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream");
                    values.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, place[0]);
                    values.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1);
                    target = resolver.insert(collection, values);
                    if (target == null) throw new IOException("game.storage");
                    created = true;
                }
                try (java.io.OutputStream out = resolver.openOutputStream(target, "wt"); InputStream in = new java.io.FileInputStream(e.getValue())) {
                    if (out == null) throw new IOException("game.storage");
                    byte[] buf = new byte[1 << 16]; int r;
                    while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
                }
                if (created) {
                    android.content.ContentValues done = new android.content.ContentValues();
                    done.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0);
                    resolver.update(target, done, null, null);
                }
                if (!place[1].equals(displayName(resolver, target))) throw new IOException("game.savesChanged");
                created = false;
            } catch (SecurityException denied) {
                throw new IOException("game.storage", denied);
            } finally {
                if (created && target != null) { try { resolver.delete(target, null, null); } catch (Exception ignored) { } }
            }
        }
    }

    /** SHA-256 of the Hub's own Documents copy files (MediaStore rows this app owns); a missing file is absent. */
    @Override public Map<String, String> docsCopyHashes(String docsDir, List<String> rels) throws IOException {
        Map<String, String> out = new java.util.HashMap<>();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !org.vrmods.hub.build.ShellQuote.safeName(docsDir)) return out;
        android.content.ContentResolver resolver = context.getContentResolver();
        android.net.Uri collection = android.provider.MediaStore.Files.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY);
        for (String rel : rels) {
            String[] place;
            try { place = docsPlace(docsDir, rel); } catch (IOException bad) { continue; }
            android.net.Uri uri = findOwnDocsFile(resolver, collection, place[0], place[1]);
            if (uri == null) continue;
            try (InputStream in = resolver.openInputStream(uri)) {
                if (in == null) continue;
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] buf = new byte[1 << 16]; int r;
                while ((r = in.read(buf)) > 0) md.update(buf, 0, r);
                out.put(rel, SigningKeys.hex(md.digest()));
            } catch (Exception unreadable) { /* absent */ }
        }
        return out;
    }

    /** {relativePath, displayName} of a copy file; rel is {@code save-export/<name>} (safe parts only). */
    private static String[] docsPlace(String docsDir, String rel) throws IOException {
        int slash = rel.lastIndexOf('/');
        String dir = slash < 0 ? "" : rel.substring(0, slash), name = rel.substring(slash + 1);
        if (!org.vrmods.hub.build.ShellQuote.safeName(name)) throw new IOException("game.storage");
        for (String part : dir.isEmpty() ? new String[0] : dir.split("/")) if (!org.vrmods.hub.build.ShellQuote.safeName(part)) throw new IOException("game.storage");
        return new String[]{DOCS_COPY_PATH + docsDir + "/" + (dir.isEmpty() ? "" : dir + "/"), name};
    }

    private static android.net.Uri findOwnDocsFile(android.content.ContentResolver resolver, android.net.Uri collection, String relativePath, String name) {
        String[] projection = {android.provider.MediaStore.MediaColumns._ID};
        String selection = android.provider.MediaStore.MediaColumns.RELATIVE_PATH + "=? AND " + android.provider.MediaStore.MediaColumns.DISPLAY_NAME + "=?";
        try (android.database.Cursor cursor = resolver.query(collection, projection, selection, new String[]{relativePath, name}, null)) {
            if (cursor != null && cursor.moveToFirst()) return android.content.ContentUris.withAppendedId(collection, cursor.getLong(0));
        } catch (Exception ignored) { }
        return null;
    }

    private static String displayName(android.content.ContentResolver resolver, android.net.Uri uri) {
        try (android.database.Cursor cursor = resolver.query(uri, new String[]{android.provider.MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) return cursor.getString(0);
        } catch (Exception ignored) { }
        return null;
    }

    static byte[] read(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(); byte[] buffer = new byte[8192]; int n;
        while ((n = in.read(buffer)) != -1) { if (out.size() + n > max) throw new IOException("too large"); out.write(buffer, 0, n); }
        return out.toByteArray();
    }
    static boolean sdkAtLeast(int level) { return Build.VERSION.SDK_INT >= level; }
}
