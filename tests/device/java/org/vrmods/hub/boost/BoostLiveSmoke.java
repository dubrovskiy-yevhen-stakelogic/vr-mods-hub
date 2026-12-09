package org.vrmods.hub.boost;

import android.content.Context;
import org.json.JSONObject;

/** OPT-IN: actually requests balanced levels, then restores the exact initial values. */
public final class BoostLiveSmoke {
    private BoostLiveSmoke() { }

    /** Android's ordinary USB-debugging dialog fingerprint. Never exports the key. */
    public static String fingerprint(Context context) throws Exception {
        java.io.File directory = new java.io.File(context.getNoBackupFilesDir(), "adb");
        if (!new java.io.File(directory, "adb-rsa.pk8").isFile()) throw new IllegalStateException("Hub ADB identity has not been created");
        Class<?> crypto = Class.forName("org.vrmods.hub.boost.AdbCrypto", true, context.getClassLoader());
        java.lang.reflect.Method load = crypto.getDeclaredMethod("loadOrCreate", java.io.File.class);
        load.setAccessible(true);
        java.security.KeyPair pair = (java.security.KeyPair) load.invoke(null, directory);
        java.lang.reflect.Method publicKey = crypto.getDeclaredMethod("publicKey", java.security.KeyPair.class);
        publicKey.setAccessible(true);
        String encoded = new String((byte[]) publicKey.invoke(null, pair), java.nio.charset.StandardCharsets.US_ASCII).split(" ", 2)[0];
        byte[] digest = java.security.MessageDigest.getInstance("MD5").digest(java.util.Base64.getDecoder().decode(encoded));
        StringBuilder result = new StringBuilder();
        for (byte value : digest) {
            if (result.length() > 0) result.append(':');
            result.append(String.format(java.util.Locale.ROOT, "%02X", value & 255));
        }
        return result.toString();
    }

    public static JSONObject run(Context context) throws Exception {
        JSONObject report = new JSONObject();
        report.put("scope", "Explicit real local-ADB CPU/GPU apply/readback/restore; no games launched");
        try (BoostController controller = new BoostController(context)) {
            JSONObject connected = controller.connect();
            report.put("connection", connected);
            if (!connected.optBoolean("ok")) return report.put("passed", false).put("requiresSetup", true);
            JSONObject before = controller.status();
            report.put("before", before);
            if (!before.optBoolean("valuesVerified") || before.optBoolean("canRestore")) {
                return report.put("passed", false).put("skipped", "Existing Hub profile/journal or unverified baseline; no settings changed");
            }
            JSONObject applied = null, restored = null;
            try {
                applied = controller.apply("balanced");
                report.put("applied", applied);
            } finally {
                // Attempt restoration even after a rejected or partial write.
                restored = controller.restore();
                report.put("restored", restored);
            }
            JSONObject after = controller.status();
            report.put("after", after);
            boolean requested = applied != null && applied.optBoolean("ok") && applied.optBoolean("valuesVerified")
                && "4".equals(applied.optString("cpuLevel")) && "3".equals(applied.optString("gpuLevel"));
            boolean unchanged = after.optBoolean("valuesVerified")
                && before.optString("cpuLevel").equals(after.optString("cpuLevel"))
                && before.optString("gpuLevel").equals(after.optString("gpuLevel"))
                && !after.optBoolean("canRestore");
            report.put("balancedReadBack", requested);
            report.put("baselineRestored", unchanged);
            report.put("passed", requested && restored != null && restored.optBoolean("ok") && unchanged);
        }
        return report;
    }
}
