package org.vrmods.hub.game;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import javax.security.auth.x500.X500Principal;
import org.vrmods.hub.personal.SigningKeyVault;
import org.vrmods.hub.personal.SigningKeys;

/**
 * The Hub personal signing key: one per headset, reused for every game.
 * RSA-3072, self-signed, 30 years, stored encrypted in {@link SigningKeyVault}. A PKCS12 copy (alias {@code rdrvr},
 * the RDR1 VR kit's public constant password) is exported to {@code Documents/VRModsHub/keys/hub-key-<sha8>.p12}
 * so the player can back it up and use it with the PC kit ({@code --keystore}). Never logs key material or passwords.
 */
public final class HubKeys {
    public static final String SUBJECT = "CN=VR Mods Hub personal key";
    public static final int KEY_BITS = 3072;
    public static final int VALIDITY_YEARS = 30;
    /** Alias in the exported PKCS12: the kit's alias, so the kit can sign with it unchanged. */
    public static final String EXPORT_ALIAS = SigningKeys.KIT_KEY_ALIAS;
    /** MediaStore relative path of the export folder (API 29+). */
    public static final String EXPORT_RELATIVE_PATH = Environment.DIRECTORY_DOCUMENTS + "/VRModsHub/keys/";
    private static final String EXPORT_MIME = "application/x-pkcs12";
    private static final Object LOCK = new Object();

    private final Context context;
    private final SigningKeyVault vault;

    public HubKeys(Context context) {
        this.context = context.getApplicationContext();
        this.vault = new SigningKeyVault(this.context);
    }

    /** Certificate SHA-256 of the Hub key, or null when none exists yet. */
    public String signer() { return vault.hubKeySigner(); }

    /** True when {@code signerSha256} (any case) is the Hub key. */
    public boolean isHubKey(String signerSha256) {
        String own = signer();
        return own != null && signerSha256 != null && own.equalsIgnoreCase(signerSha256);
    }

    /** Loads the Hub key; throws {@code personal.keyRequired} when there is none. */
    public SigningKeys.KeyMaterial load() throws Exception {
        String own = signer();
        if (own == null) throw new IOException("personal.keyRequired");
        return vault.load(own);
    }

    /**
     * Returns the Hub key, generating and storing it when this headset has none (KEY_READY). Never replaces an
     * existing Hub key: if the stored key cannot be opened, the error propagates (the player can re-import the
     * Documents export, see {@link #adoptIfHubKey}). Slow on first use (RSA-3072); call off the main thread.
     */
    public SigningKeys.KeyMaterial ensure() throws Exception {
        synchronized (LOCK) {
            if (signer() != null) return load();
            SigningKeys.KeyMaterial material = SigningKeys.generateRsa(SUBJECT, KEY_BITS, VALIDITY_YEARS);
            vault.store(material);
            vault.setHubKeySigner(material.fingerprint());
            return material;
        }
    }

    /**
     * After a key import: when this headset has no Hub key yet and the imported key is a Hub key (our subject), make
     * it the Hub key again, so a restored Documents export keeps its role. Returns true when adopted.
     */
    public boolean adoptIfHubKey(SigningKeys.KeyMaterial imported) throws Exception {
        synchronized (LOCK) {
            if (signer() != null || imported == null || imported.certificates.isEmpty()) return false;
            X509Certificate certificate = imported.certificates.get(0);
            if (!new X500Principal(SUBJECT).equals(certificate.getSubjectX500Principal())) return false;
            String fingerprint = imported.fingerprint();
            if (!vault.contains(fingerprint)) return false;
            vault.setHubKeySigner(fingerprint);
            return true;
        }
    }

    /** File name of the Documents export for a certificate SHA-256. */
    public static String exportFileName(String signerSha256) {
        if (signerSha256 == null || !signerSha256.matches("[a-fA-F0-9]{64}")) throw new IllegalArgumentException("signer");
        return "hub-key-" + signerSha256.substring(0, 8).toLowerCase(java.util.Locale.ROOT) + ".p12";
    }

    /** Display path of the export, for UI text ("Documents/VRModsHub/keys/hub-key-xxxxxxxx.p12"). */
    public static String exportDisplayPath(String signerSha256) { return EXPORT_RELATIVE_PATH + exportFileName(signerSha256); }

    /**
     * Writes the PKCS12 export of the Hub key to Documents through MediaStore unless this app already owns a
     * readable export with the same name that opens with the kit password and holds the same key. Returns the
     * export's display path. Throws {@code game.storage} when the export cannot be written.
     */
    public String ensureExported() throws Exception {
        synchronized (LOCK) {
            SigningKeys.KeyMaterial material = load();
            String fingerprint = material.fingerprint(), name = exportFileName(fingerprint);
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) throw new IOException("game.storage");
            ContentResolver resolver = context.getContentResolver();
            Uri collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
            Uri existing = findOwnExport(resolver, collection, name);
            if (existing != null && exportMatches(resolver, existing, fingerprint)) return exportDisplayPath(fingerprint);
            char[] password = SigningKeys.kitPassword();
            byte[] bytes = null;
            Uri target = existing;
            boolean created = false;
            try {
                bytes = SigningKeys.toPkcs12(material, EXPORT_ALIAS, password);
                if (target == null) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    values.put(MediaStore.MediaColumns.MIME_TYPE, EXPORT_MIME);
                    values.put(MediaStore.MediaColumns.RELATIVE_PATH, EXPORT_RELATIVE_PATH);
                    values.put(MediaStore.MediaColumns.IS_PENDING, 1);
                    target = resolver.insert(collection, values);
                    if (target == null) throw new IOException("game.storage");
                    created = true;
                }
                try (OutputStream out = resolver.openOutputStream(target, "wt")) {
                    if (out == null) throw new IOException("game.storage");
                    out.write(bytes);
                }
                if (created) {
                    ContentValues done = new ContentValues();
                    done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    resolver.update(target, done, null, null);
                }
                if (!exportMatches(resolver, target, fingerprint)) throw new IOException("game.storage");
                created = false;
                String actual = displayName(resolver, target);
                return actual == null ? exportDisplayPath(fingerprint) : EXPORT_RELATIVE_PATH + actual;
            } catch (SecurityException error) {
                throw new IOException("game.storage", error);
            } finally {
                Arrays.fill(password, '\0');
                if (bytes != null) Arrays.fill(bytes, (byte) 0);
                if (created && target != null) { try { resolver.delete(target, null, null); } catch (Exception ignored) { } }
            }
        }
    }

    private static Uri findOwnExport(ContentResolver resolver, Uri collection, String name) {
        String[] projection = {MediaStore.MediaColumns._ID};
        String selection = MediaStore.MediaColumns.RELATIVE_PATH + "=? AND " + MediaStore.MediaColumns.DISPLAY_NAME + "=?";
        try (Cursor cursor = resolver.query(collection, projection, selection, new String[]{EXPORT_RELATIVE_PATH, name}, null)) {
            if (cursor != null && cursor.moveToFirst()) return android.content.ContentUris.withAppendedId(collection, cursor.getLong(0));
        } catch (Exception ignored) { }
        return null;
    }

    /** MediaStore may rename on a name clash (for example "hub-key-xxxxxxxx (1).p12"); report the real name. */
    private static String displayName(ContentResolver resolver, Uri uri) {
        try (Cursor cursor = resolver.query(uri, new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) return cursor.getString(0);
        } catch (Exception ignored) { }
        return null;
    }

    private static boolean exportMatches(ContentResolver resolver, Uri uri, String fingerprint) {
        byte[] bytes = null;
        try (InputStream in = resolver.openInputStream(uri)) {
            if (in == null) return false;
            bytes = readBounded(in, SigningKeys.MAX_STORE);
            return SigningKeys.loadWithKnownPasswords(bytes, fingerprint).fingerprint().equals(fingerprint);
        } catch (Exception error) {
            return false;
        } finally {
            if (bytes != null) Arrays.fill(bytes, (byte) 0);
        }
    }

    private static byte[] readBounded(InputStream in, int max) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[16384];
        int n, total = 0;
        while ((n = in.read(buffer)) != -1) {
            if ((total += n) > max) throw new IOException("personal.invalidKeyFile");
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }
}
