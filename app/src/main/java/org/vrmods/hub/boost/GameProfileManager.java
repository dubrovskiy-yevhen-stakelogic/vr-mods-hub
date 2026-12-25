package org.vrmods.hub.boost;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;

/** Installs only the bundled, fixed shell program. No caller-controlled shell source. */
final class GameProfileManager {
    static final String GTA4 = "io.github.gta4.quest";
    static final String SCRIPT = "/data/local/tmp/vrmods-hub/boost-watch.sh";
    private static final Set<String> PACKAGES = new HashSet<>(Arrays.asList(
        "com.miamivr.quest", "com.rockstargames.gtasa", "io.github.hpvr.quest", "io.github.gt2pc.quest",
        "com.rrjb.vr", "com.rockstargames.rdr", "com.netflix.NGP.Kamo", "com.sf2.vr", GTA4));
    private final Context context;
    GameProfileManager(Context context) { this.context = context; }

    static boolean isRdr(String name) { return "com.rockstargames.rdr".equals(name) || "com.netflix.NGP.Kamo".equals(name); }
    static boolean isGta4(String name) { return GTA4.equals(name); }

    String prepare(LocalAdbClient adb, String packageName, String profile) throws Exception {
        if (!PACKAGES.contains(packageName)) throw new IllegalArgumentException("This game is not in the supported catalog");
        if (!("balanced".equals(profile) || "high".equals(profile) || ("rdr".equals(profile) && isRdr(packageName)) || ("gta4".equals(profile) && isGta4(packageName))))
            throw new IllegalArgumentException("Unknown game performance profile");
        context.getPackageManager().getPackageInfo(packageName, 0);
        stop(adb);
        install(adb);
        return adb.shell("sh " + SCRIPT + " start '" + packageName + "' '" + profile + "'");
    }

    String stop(LocalAdbClient adb) throws IOException {
        return adb.shell("if [ -f " + SCRIPT + " ]; then sh " + SCRIPT + " stop; else echo VRH_STOPPED; fi");
    }

    String migrateRdr(LocalAdbClient adb) throws Exception {
        install(adb);
        return adb.shell("sh " + SCRIPT + " migrate-rdr");
    }

    private void install(LocalAdbClient adb) throws Exception {
        byte[] script;
        try (InputStream input = context.getAssets().open("boost-watch.sh"); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) >= 0) {
                if (output.size() + count > 32768) throw new IOException("Bundled performance helper is too large");
                output.write(buffer, 0, count);
            }
            script = output.toByteArray();
        }
        String text = new String(script, StandardCharsets.UTF_8).replace("\r\n", "\n");
        String encoded = Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
        String pending = SCRIPT + ".b64";
        String prepared = adb.shell("umask 077; mkdir -p /data/local/tmp/vrmods-hub && chmod 700 /data/local/tmp/vrmods-hub && : > " + pending + " && echo VRH_READY");
        if (!prepared.contains("VRH_READY")) throw new IOException("Could not prepare the performance helper directory");
        for (int offset = 0; offset < encoded.length(); offset += 2048) {
            String chunk = encoded.substring(offset, Math.min(offset + 2048, encoded.length()));
            if (!adb.shell("printf '%s' '" + chunk + "' >> " + pending + " && echo VRH_CHUNK").contains("VRH_CHUNK"))
                throw new IOException("Could not upload performance helper");
        }
        String installed = adb.shell("base64 -d " + pending + " > " + SCRIPT + ".next && chmod 700 " + SCRIPT
            + ".next && mv " + SCRIPT + ".next " + SCRIPT + " && rm -f " + pending + " && echo VRH_READY");
        if (!installed.contains("VRH_READY")) throw new IOException("Could not install performance helper");
    }
}
