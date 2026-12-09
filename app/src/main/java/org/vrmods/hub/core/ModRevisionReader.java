package org.vrmods.hub.core;

import android.content.pm.PackageInfo;
import android.os.Build;
import org.json.JSONObject;
import org.json.JSONTokener;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.Locale;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Reads a mod's own revision, without mistaking the retail game's version for it.
 * Metadata describes the installed APK; it is not publisher authentication and
 * must never authorize a patch, a signer change, or a downgrade by itself.
 */
public final class ModRevisionReader {
    private static final String RDR_ENTRY = "assets/rdrvr/build.json";
    private static final String HUB_ENTRY = "assets/vrmods-hub/revision.json";
    private static final int MAX_METADATA_BYTES = 16 * 1024;
    private static final int MAX_ZIP_ENTRIES = 50000;
    private ModRevisionReader() { }

    /** Returns null when the known metadata contract is absent or invalid. */
    public static JSONObject read(PackageInfo installed) {
        if (installed == null || installed.applicationInfo == null) return null;
        String path = installed.applicationInfo.publicSourceDir;
        if (path == null || !new File(path).isFile()) path = installed.applicationInfo.sourceDir;
        if (path == null || !new File(path).isFile()) return null;
        try (ZipFile archive = new ZipFile(path)) {
            ZipEntry rdrEntry = null, hubEntry = null;
            int count = 0;
            Enumeration<? extends ZipEntry> entries = archive.entries();
            while (entries.hasMoreElements()) {
                if (++count > MAX_ZIP_ENTRIES) return null;
                ZipEntry candidate = entries.nextElement();
                if (RDR_ENTRY.equals(candidate.getName())) {
                    if (rdrEntry != null) return null;
                    rdrEntry = candidate;
                } else if (HUB_ENTRY.equals(candidate.getName())) {
                    if (hubEntry != null) return null;
                    hubEntry = candidate;
                }
            }
            boolean hub = hubEntry != null;
            if (!hub && !("com.rockstargames.rdr".equals(installed.packageName)
                    || "com.netflix.NGP.Kamo".equals(installed.packageName))) return null;
            ZipEntry entry = hub ? hubEntry : rdrEntry;
            if (entry == null || entry.isDirectory() || entry.getSize() < 1
                    || entry.getSize() > MAX_METADATA_BYTES
                    || entry.getCompressedSize() < 0
                    || entry.getCompressedSize() > MAX_METADATA_BYTES) return null;
            ByteArrayOutputStream bytes = new ByteArrayOutputStream((int) entry.getSize());
            CRC32 crc = new CRC32();
            try (InputStream input = archive.getInputStream(entry)) {
                byte[] buffer = new byte[2048];
                int length;
                while ((length = input.read(buffer)) != -1) {
                    if (bytes.size() + length > MAX_METADATA_BYTES) return null;
                    bytes.write(buffer, 0, length);
                    crc.update(buffer, 0, length);
                }
            }
            if (bytes.size() != entry.getSize() || crc.getValue() != entry.getCrc()) return null;
            JSONTokener tokener = new JSONTokener(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
            Object parsed = tokener.nextValue();
            if (!(parsed instanceof JSONObject) || tokener.nextClean() != 0) return null;
            JSONObject source = (JSONObject) parsed;
            String version = string(source, "modVersion");
            String buildId = string(source, "buildId");
            String engine = string(source, "engineSha256");
            Object reportedCode = source.opt(hub ? "baseVersionCode" : "versionCode");
            // Existing RDR source kits intentionally write VERSION_CODE as a
            // decimal JSON string. Hub revision metadata uses a JSON integer.
            if (!hub && reportedCode instanceof String
                    && ((String) reportedCode).matches("[1-9][0-9]{0,18}")) {
                reportedCode = Long.parseLong((String) reportedCode);
            }
            long installedCode = Build.VERSION.SDK_INT >= 28
                    ? installed.getLongVersionCode() : installed.versionCode;
            if (!installed.packageName.equals(string(source, hub ? "packageName" : "package"))
                    || !(reportedCode instanceof Integer || reportedCode instanceof Long)
                    || ((Number) reportedCode).longValue() != installedCode
                    || !version.matches("[0-9][0-9A-Za-z.+_-]{0,63}")
                    || !buildId.matches("(?i)[a-f0-9]{64}")
                    || (!hub || !engine.isEmpty()) && !engine.matches("(?i)[a-f0-9]{64}")) return null;
            if (hub) {
                Object schema = source.opt("schemaVersion"), sequence = source.opt("sequence");
                if (!(schema instanceof Integer) || ((Integer) schema) != 1
                        || !(sequence instanceof Integer || sequence instanceof Long)
                        || ((Number) sequence).longValue() < 1
                        || ((Number) sequence).longValue() > 9007199254740991L
                        || !string(source, "modId").matches("[a-z0-9_-]{1,50}")) return null;
            }
            engine = engine.toLowerCase(Locale.ROOT);
            JSONObject revision = new JSONObject()
                    .put("modVersion", version)
                    .put("buildId", buildId.toLowerCase(Locale.ROOT))
                    .put("engineSha256", engine)
                    .put("engineProfile", engineProfile(engine))
                    .put("packageName", installed.packageName)
                    .put("baseVersionCode", installedCode)
                    .put("source", hub ? HUB_ENTRY : RDR_ENTRY)
                    .put("trust", "installed-apk-metadata")
                    .put("comparison", "identity-only")
                    .put("engineHashVerified", false);
            if (hub) revision.put("sequence", source.getLong("sequence")).put("modId", source.getString("modId"));
            return revision;
        } catch (Exception invalidOrUnreadable) {
            return null;
        }
    }

    private static String string(JSONObject source, String key) {
        Object value = source.opt(key);
        return value instanceof String ? (String) value : "";
    }

    private static String engineProfile(String digest) {
        if ("3f80845edec32a663c42a8570e3131446813e695076c4bc96e2142c190bc22f3".equals(digest)) return "variant-1";
        if ("0f288e2f9255d04277190bb5ffca742ec395d33a47fb305ddb22b9f0e904ef72".equals(digest)) return "variant-2";
        return "unknown";
    }
}
