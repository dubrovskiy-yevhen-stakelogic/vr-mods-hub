package org.vrmods.hub.fixture;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;

/**
 * Disposable test app; no game code, data, network access or performance permissions.
 * Game-fixture extras (tests/device GameFixtureSmoke), all inside this app's own external files dir:
 *   seedSaves     writes rdrvr/save-export/*.SAV, save-files.txt and rdrvr/vr.cfg (like the kit's save export)
 *   verifyImport  hashes every file in rdrvr/save-import it can read into rdrvr/import-check.txt
 */
public final class FixtureActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        android.content.SharedPreferences prefs = getSharedPreferences("fixture", MODE_PRIVATE);
        String marker = prefs.getString("marker", null);
        if (marker == null) { marker = UUID.randomUUID().toString(); prefs.edit().putString("marker", marker).commit(); }
        StringBuilder status = new StringBuilder();
        try {
            if (getIntent().getBooleanExtra("seedSaves", false)) status.append(seedSaves(marker));
            if (getIntent().getBooleanExtra("verifyImport", false)) status.append(verifyImport());
        } catch (Exception failed) { status.append("\nFixture save step failed: ").append(failed); }
        TextView text = new TextView(this);
        text.setTextSize(24); text.setPadding(40, 40, 40, 40);
        text.setText("Hub Installer Fixture\n\nDisposable test application\nData marker: " + marker + status);
        setContentView(text);
    }

    private String seedSaves(String marker) throws IOException {
        File root = new File(getExternalFilesDir(null), "rdrvr");
        File export = new File(root, "save-export");
        if (!export.isDirectory() && !export.mkdirs()) throw new IOException("Cannot create " + export);
        SecureRandom random = new SecureRandom();
        String[] names = {"SLOT00__PROFILE.SAV", "SLOT01__GAME.SAV", "SLOT02__GAME.SAV"};
        StringBuilder list = new StringBuilder();
        for (int i = 0; i < names.length; i++) {
            byte[] bytes = new byte[4096 * (i + 1) + 11];
            random.nextBytes(bytes);
            write(new File(export, names[i]), bytes);
            list.append(names[i]).append('\n');
        }
        write(new File(export, "save-files.txt"), list.toString().getBytes(StandardCharsets.US_ASCII));
        write(new File(root, "vr.cfg"), ("fixture=1\nmarker=" + marker + "\n").getBytes(StandardCharsets.US_ASCII));
        return "\nSeeded " + names.length + " fixture saves";
    }

    private String verifyImport() throws Exception {
        File root = new File(getExternalFilesDir(null), "rdrvr");
        File[] files = new File(root, "save-import").listFiles();
        StringBuilder out = new StringBuilder();
        int count = 0;
        if (files != null) {
            Arrays.sort(files);
            for (File file : files) if (file.isFile()) { out.append(sha256(file)).append("  ").append(file.getName()).append('\n'); count++; }
        }
        out.append("count ").append(count).append('\n');
        write(new File(root, "import-check.txt"), out.toString().getBytes(StandardCharsets.US_ASCII));
        return "\nImport check: " + count + " readable files";
    }

    private static void write(File file, byte[] bytes) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) { out.write(bytes); out.getFD().sync(); }
    }
    private static String sha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) { byte[] buffer = new byte[8192]; int n; while ((n = in.read(buffer)) != -1) digest.update(buffer, 0, n); }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", b & 255));
        return hex.toString();
    }
}
