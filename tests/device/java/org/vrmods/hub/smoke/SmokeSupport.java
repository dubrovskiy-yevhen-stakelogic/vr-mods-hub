package org.vrmods.hub.smoke;

import android.content.pm.PackageInfo;
import android.content.pm.Signature;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Small pure helpers shared by the game smoke instrumentations. */
final class SmokeSupport {
    private SmokeSupport() {}

    static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(String.format(Locale.ROOT, "%02x", b & 255));
        return out.toString();
    }
    static String sha256(byte[] bytes) throws Exception { return hex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
    static String sha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[1 << 20];
            int count;
            while ((count = in.read(buffer)) != -1) digest.update(buffer, 0, count);
        }
        return hex(digest.digest());
    }
    static byte[] readAll(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = in.read(buffer)) != -1) {
            out.write(buffer, 0, count);
            if (out.size() > limit) throw new IOException("Input exceeds " + limit + " bytes");
        }
        return out.toByteArray();
    }
    static String readText(File file, int limit) throws IOException {
        try (InputStream in = new FileInputStream(file)) { return new String(readAll(in, limit), StandardCharsets.UTF_8); }
    }
    /** Entry bytes from an installed or fixture APK (installed APK files are world-readable). Null when absent. */
    static byte[] zipEntry(File apk, String name, int limit) throws IOException {
        try (ZipFile zip = new ZipFile(apk)) {
            ZipEntry entry = zip.getEntry(name);
            if (entry == null) return null;
            try (InputStream in = zip.getInputStream(entry)) { return readAll(in, limit); }
        }
    }
    static String zipText(File apk, String name) throws IOException {
        byte[] bytes = zipEntry(apk, name, 256 * 1024);
        return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
    }
    /** Central-directory CRC32 (8 hex) and size of one entry, or null. */
    static String[] zipCrcAndSize(File apk, String name) throws IOException {
        try (ZipFile zip = new ZipFile(apk)) {
            ZipEntry entry = zip.getEntry(name);
            if (entry == null) return null;
            return new String[]{String.format(Locale.ROOT, "%08x", entry.getCrc()), Long.toString(entry.getSize()), Integer.toString(entry.getMethod())};
        }
    }
    /** SHA-256 of the current signer certificates (one entry per signer; rotation history not included). */
    static List<String> signers(PackageInfo info) throws Exception {
        List<String> result = new ArrayList<>();
        if (info == null || info.signingInfo == null) return result;
        Signature[] signatures = info.signingInfo.getApkContentsSigners(); // current signer(s), not the rotation history
        if (signatures != null) for (Signature signature : signatures) result.add(sha256(signature.toByteArray()));
        return result;
    }
    static List<String> sorted(String[] values) {
        List<String> list = new ArrayList<>();
        if (values != null) list.addAll(Arrays.asList(values));
        Collections.sort(list);
        return list;
    }
    /** Parses "sha256  path" lines (sha256sum output) into sorted "sha256" values. */
    static List<String> hashesOf(String sha256sumOutput) {
        List<String> result = new ArrayList<>();
        for (String line : sha256sumOutput.split("\n")) {
            line = line.trim();
            if (line.matches("[0-9a-f]{64}\\s+.+")) result.add(line.substring(0, 64));
        }
        Collections.sort(result);
        return result;
    }
}
