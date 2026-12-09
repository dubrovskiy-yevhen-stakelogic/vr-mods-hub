package org.vrmods.hub.personal;

import org.vrmods.hub.build.Json;
import org.vrmods.hub.build.RecipePack;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The pinned mod-pack authorities from {@code assets/mod-authorities.json}
 * ({@code {"keys":[{"id","publicKey": base64 SPKI}]}}). Used by schema-1 {@link ModPack} and schema-2
 * {@link RecipePack}. Pure Java (no android.*): the caller opens the asset stream.
 */
public final class ModAuthority implements RecipePack.Trust {
    public static final String ASSET = "mod-authorities.json";
    public static final int MAX_FILE = 65536;
    public static final int MIN_RSA_BITS = 3072;
    private final Map<String, PublicKey> keys;

    private ModAuthority(Map<String, PublicKey> keys) { this.keys = Collections.unmodifiableMap(keys); }

    /** Reads and closes {@code input} (at most 64 KiB). */
    public static ModAuthority load(InputStream input) throws IOException {
        try (InputStream in = input) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) { if (out.size() + n > MAX_FILE) throw new IOException("authority file too large"); out.write(buffer, 0, n); }
            return parse(out.toByteArray());
        }
    }

    /** Strict parse: unique ids matching {@code [A-Za-z0-9._-]{1,80}}, RSA keys of at least 3072 bits. */
    public static ModAuthority parse(byte[] json) throws IOException {
        Map<String, Object> root = Json.asObject(Json.parse(json));
        List<Object> list = Json.array(root, "keys");
        Map<String, PublicKey> keys = new LinkedHashMap<>();
        try {
            KeyFactory factory = KeyFactory.getInstance("RSA");
            for (Object item : list) {
                Map<String, Object> row = Json.asObject(item);
                String id = Json.string(row, "id");
                if (!id.matches("[A-Za-z0-9._-]{1,80}") || keys.containsKey(id)) throw new IOException("invalid or duplicate authority id");
                PublicKey key = factory.generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(Json.string(row, "publicKey"))));
                if (!(key instanceof RSAPublicKey) || ((RSAPublicKey) key).getModulus().bitLength() < MIN_RSA_BITS) throw new IOException("authority key must be RSA-3072 or larger");
                keys.put(id, key);
            }
        } catch (GeneralSecurityException | IllegalArgumentException error) {
            throw new IOException("invalid authority key", error);
        }
        return new ModAuthority(keys);
    }

    /** The pinned key for {@code keyId}, or null. */
    @Override
    public PublicKey key(String keyId) { return keyId == null ? null : keys.get(keyId); }

    public boolean has(String keyId) { return key(keyId) != null; }

    /** RSA-SHA256 (PKCS#1 v1.5) over the exact {@code data} bytes; false for an unknown key or a bad signature. */
    public boolean verify(String keyId, byte[] data, byte[] signature) {
        PublicKey key = key(keyId);
        if (key == null) return false;
        return verify(key, data, signature);
    }

    public static boolean verify(PublicKey key, byte[] data, byte[] signature) {
        try {
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(key);
            verifier.update(data);
            return verifier.verify(signature);
        } catch (GeneralSecurityException error) {
            return false;
        }
    }
}
