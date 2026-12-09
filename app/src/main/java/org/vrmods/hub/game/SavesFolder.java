package org.vrmods.hub.game;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import org.json.JSONObject;
import org.vrmods.hub.build.PickedSaves;
import org.vrmods.hub.build.SaveBridge;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The saves folder source of flow c1 (docs/GAME-BUILD-PACK.md section 14): the player chooses
 * {@code Documents/RDR1VR/saves} (written by the VR mod) in the system folder picker; the Hub keeps a persisted READ
 * permission for that tree and reads the newest valid set ({@code saves/}, {@code saves/set-2} … {@code set-9}).
 * No storage permission is used. All reads are bounded; file names come from the mod's list and are checked by
 * {@link PickedSaves}. Worker threads only, except {@link #intent} and {@link #launch}.
 */
public final class SavesFolder {
    /** Activity request code (71 and 72 are PersonalUpdateUi's). */
    public static final int REQUEST = 73;
    static final String PREFS = "game_jobs", KEY = "savesTree";
    private static final String AUTHORITY = "com.android.externalstorage.documents";
    private static volatile JSONObject summary = empty();

    private SavesFolder() { }

    // ------------------------------------------------------------------ picker

    /** ACTION_OPEN_DOCUMENT_TREE opening at Documents/RDR1VR/saves (or Documents when the folder is not there yet). */
    public static Intent intent(Context context) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        Uri saves = DocumentsContract.buildDocumentUri(AUTHORITY, "primary:Documents/RDR1VR/saves");
        Uri documents = DocumentsContract.buildDocumentUri(AUTHORITY, "primary:Documents");
        boolean exists;
        try { exists = new File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOCUMENTS), "RDR1VR/saves").isDirectory(); }
        catch (RuntimeException unknown) { exists = true; }
        intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, exists ? saves : documents);
        return intent;
    }

    /** Opens the folder picker; without a picker the player is told to use ADB instead. */
    public static void launch(Activity activity, Consumer<String> message) {
        try { activity.startActivityForResult(intent(activity), REQUEST); }
        catch (Exception unavailable) { message.accept("personal.pickerUnavailable"); } // the dialog keeps the ADB pairing controls
    }

    /**
     * The picker's result: keep the READ permission, release an earlier tree, store the new one, then inspect it on a
     * worker and resume the active job when it waits for the folder or a game start.
     */
    public static void onResult(Context context, Intent data, Consumer<String> message) {
        Uri tree = data == null ? null : data.getData();
        if (tree == null) return;
        Context app = context.getApplicationContext();
        try { app.getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
        catch (SecurityException refused) { message.accept("game.savesFolderInvalid"); return; }
        Uri old = stored(app);
        if (old != null && !old.equals(tree)) release(app, old);
        prefs(app).edit().putString(KEY, tree.toString()).apply();
        GameJobs.get(app).savesFolderChosen();
    }

    /** Drops the persisted permission (job DONE). */
    public static void release(Context context) {
        Context app = context.getApplicationContext();
        Uri tree = stored(app);
        if (tree != null) release(app, tree);
        prefs(app).edit().remove(KEY).apply();
        summary = empty();
    }

    private static void release(Context app, Uri tree) {
        try { app.getContentResolver().releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) { }
    }

    // ------------------------------------------------------------------ state for the UI

    /** The cached summary {@code {chosen, valid, saves, written, error}}; {@link #refresh} updates it. */
    public static JSONObject summary() { return summary; }

    /** Inspects the chosen tree again (worker thread) and caches the summary. */
    public static JSONObject refresh(Context context) {
        JSONObject s = empty();
        try {
            Uri tree = readableTree(context);
            s.put("chosen", tree != null);
            if (tree != null) {
                PickedSaves.Choice c = choose(context, tree);
                if (c == null) s.put("error", "rdr.source.folderEmpty");
                else s.put("valid", true).put("saves", c.list.saves.size()).put("written", c.list.written * 1000L);
            }
        } catch (Exception error) {
            try { s.put("error", "game.savesFolderInvalid"); } catch (Exception ignored) { }
        }
        summary = s;
        return s;
    }

    /** True when a tree is chosen, still readable, and holds a usable set (the last {@link #refresh}). */
    public static boolean valid() { return summary.optBoolean("valid"); }

    private static JSONObject empty() {
        try { return new JSONObject().put("chosen", false).put("valid", false).put("saves", 0).put("written", 0L).put("error", ""); }
        catch (Exception impossible) { return new JSONObject(); }
    }

    // ------------------------------------------------------------------ GameEnv access

    /** True when a tree is stored and its READ permission is still persisted. */
    static boolean chosen(Context context) { return readableTree(context) != null; }

    /** The newest usable list text; "" when the tree has none; null when no tree or no permission. */
    static String readList(Context context) throws IOException {
        Uri tree = readableTree(context);
        if (tree == null) return null;
        try {
            PickedSaves.Choice c = choose(context, tree);
            return c == null ? "" : c.listText;
        } catch (SecurityException | IllegalArgumentException | IllegalStateException lost) {
            return null; // permission gone, or the chosen folder was deleted or moved: the job waits for the picker (fail closed)
        }
    }

    /** Copies the newest usable set into {@code dest} (tmp, rename, sha256 checked); null when no tree, no permission or no set. */
    static PickedSaves.Copy copy(Context context, File dest) throws IOException {
        Uri tree = readableTree(context);
        if (tree == null) return null;
        try {
            Map<String, Folder> folders = sets(context, tree);
            PickedSaves.Choice c = choose(folders);
            if (c == null) return null;
            Folder folder = folders.get(c.set);
            if (!dest.isDirectory() && !dest.mkdirs()) throw new IOException("game.storage");
            ContentResolver resolver = context.getContentResolver();
            List<SaveBridge.FileInfo> files = new ArrayList<>();
            for (PickedSaves.Save s : c.list.saves) {
                String id = folder.ids.get(s.flat);
                if (id == null) throw new IOException("game.savesFolderInvalid");
                File out = new File(dest, s.flat), tmp = new File(dest, s.flat + ".tmp");
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                long n = 0;
                try (InputStream in = resolver.openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, id)); FileOutputStream o = new FileOutputStream(tmp)) {
                    if (in == null) throw new IOException("game.savesFolderInvalid");
                    byte[] buf = new byte[1 << 16]; int r;
                    while ((r = in.read(buf)) > 0) {
                        if ((n += r) > s.size) throw new IOException("game.savesFolderInvalid");
                        md.update(buf, 0, r); o.write(buf, 0, r);
                    }
                    o.getFD().sync();
                }
                if (n != s.size || !hex(md.digest()).equals(s.sha256)) { tmp.delete(); throw new IOException("game.savesFolderInvalid"); }
                Files.move(tmp.toPath(), out.toPath(), StandardCopyOption.REPLACE_EXISTING);
                files.add(new SaveBridge.FileInfo(SaveBridge.EXPORT + "/" + s.flat, s.size, Math.max(0, s.mtime), s.sha256));
            }
            File list = new File(dest, PickedSaves.LIST), listTmp = new File(dest, PickedSaves.LIST + ".tmp");
            Files.write(listTmp.toPath(), c.listText.getBytes(StandardCharsets.UTF_8));
            Files.move(listTmp.toPath(), list.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return new PickedSaves.Copy(files, c.list.written, c.set);
        } catch (SecurityException | IllegalArgumentException | IllegalStateException lost) {
            return null; // permission gone, or the folder was deleted or moved (the provider throws these): wait for the picker
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IOException(impossible);
        }
    }

    // ------------------------------------------------------------------ tree access

    /** One folder of the tree: its files (name → size, name → document id) and its save list text (or null). */
    private static final class Folder {
        final String set; final Map<String, Long> sizes = new HashMap<>(); final Map<String, String> ids = new HashMap<>(); String listText;
        Folder(String set) { this.set = set; }
    }

    private static PickedSaves.Choice choose(Context context, Uri tree) throws IOException { return choose(sets(context, tree)); }

    private static PickedSaves.Choice choose(Map<String, Folder> folders) {
        List<PickedSaves.Candidate> candidates = new ArrayList<>();
        for (Folder f : folders.values()) if (f.listText != null) candidates.add(new PickedSaves.Candidate(f.set, f.listText, f.sizes));
        return PickedSaves.choose(candidates);
    }

    /**
     * The set folders of the chosen tree: its root (or the {@code saves} folder below it when the player chose
     * Documents/RDR1VR, or RDR1VR/saves below Documents) and its {@code set-2} … {@code set-9} children.
     */
    private static Map<String, Folder> sets(Context context, Uri tree) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        String root = DocumentsContract.getTreeDocumentId(tree);
        List<String[]> children = list(resolver, tree, root);
        for (String descend : new String[]{"RDR1VR", "saves"}) {
            if (find(children, PickedSaves.LIST, false) != null) break;
            String[] dir = find(children, descend, true);
            if (dir == null) continue;
            root = dir[0];
            children = list(resolver, tree, root);
        }
        Map<String, Folder> out = new java.util.LinkedHashMap<>();
        out.put("", folder(resolver, tree, "", children));
        for (String set : PickedSaves.SETS) {
            if (set.isEmpty()) continue;
            String[] dir = find(children, set, true);
            if (dir != null) out.put(set, folder(resolver, tree, set, list(resolver, tree, dir[0])));
        }
        return out;
    }

    private static Folder folder(ContentResolver resolver, Uri tree, String set, List<String[]> children) throws IOException {
        Folder f = new Folder(set);
        for (String[] c : children) {
            if (DocumentsContract.Document.MIME_TYPE_DIR.equals(c[2])) continue;
            f.sizes.put(c[1], Long.parseLong(c[3]));
            f.ids.put(c[1], c[0]);
        }
        String listId = f.ids.get(PickedSaves.LIST);
        if (listId != null && f.sizes.get(PickedSaves.LIST) <= PickedSaves.MAX_LIST) {
            try (InputStream in = resolver.openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, listId))) {
                if (in != null) f.listText = new String(readBounded(in, PickedSaves.MAX_LIST), StandardCharsets.UTF_8);
            } catch (IOException tooLarge) { f.listText = null; }
        }
        return f;
    }

    /** Children of a tree document: {id, name, mime, size}. At most 512 rows are read. */
    private static List<String[]> list(ContentResolver resolver, Uri tree, String parentId) {
        List<String[]> out = new ArrayList<>();
        Uri uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId);
        String[] columns = {DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE};
        try (Cursor cursor = resolver.query(uri, columns, null, null, null)) {
            while (cursor != null && cursor.moveToNext() && out.size() < 512) {
                String id = cursor.getString(0), name = cursor.getString(1), mime = cursor.getString(2);
                long size = cursor.isNull(3) ? -1 : cursor.getLong(3);
                if (id == null || name == null) continue;
                out.add(new String[]{id, name, mime == null ? "" : mime, Long.toString(size)});
            }
        }
        return out;
    }

    private static String[] find(List<String[]> children, String name, boolean dir) {
        for (String[] c : children)
            if (c[1].equalsIgnoreCase(name) && dir == DocumentsContract.Document.MIME_TYPE_DIR.equals(c[2])) return c;
        return null;
    }

    /** The stored tree when its READ permission is still persisted, else null. */
    private static Uri readableTree(Context context) {
        Uri tree = stored(context);
        if (tree == null) return null;
        for (UriPermission p : context.getContentResolver().getPersistedUriPermissions())
            if (p.isReadPermission() && tree.equals(p.getUri())) return tree;
        return null;
    }

    private static Uri stored(Context context) {
        String s = prefs(context).getString(KEY, "");
        return s.isEmpty() ? null : Uri.parse(s);
    }

    private static SharedPreferences prefs(Context context) { return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    private static byte[] readBounded(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(); byte[] buf = new byte[8192]; int n;
        while ((n = in.read(buf)) != -1) { if (out.size() + n > max) throw new IOException("too large"); out.write(buf, 0, n); }
        return out.toByteArray();
    }

    private static String hex(byte[] bytes) {
        StringBuilder b = new StringBuilder(bytes.length * 2);
        for (byte x : bytes) b.append(String.format(Locale.ROOT, "%02x", x & 0xff));
        return b.toString();
    }
}
