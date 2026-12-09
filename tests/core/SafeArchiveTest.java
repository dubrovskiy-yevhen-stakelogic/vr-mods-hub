import org.vrmods.hub.core.SafeArchive;
import java.io.*;
import java.nio.file.*;
import java.util.zip.*;

public final class SafeArchiveTest {
    static int checks;
    static File root;
    static void ok(boolean value) { checks++; if (!value) throw new AssertionError("Check " + checks); }
    static File archive(String... names) throws Exception {
        File archive = new File(root, "input.zip");
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(archive))) {
            for (String name : names) { zip.putNextEntry(new ZipEntry(name)); zip.write(new byte[32]); zip.closeEntry(); }
        }
        return archive;
    }
    static void fails(File archive, String pattern, long maxApk, long maxExpanded, int maxEntries) throws Exception {
        try { SafeArchive.extract(archive, new File(root, "out.apk"), pattern, maxApk, maxExpanded, maxEntries, () -> {}); throw new AssertionError("Unexpected success"); }
        catch (IOException expected) { checks++; }
    }
    public static void main(String[] args) throws Exception {
        root = Files.createTempDirectory("hub-archive-test").toFile();
        try {
            File output = new File(root, "out.apk");
            SafeArchive.extract(archive("release/readme.txt", "release/app.apk"), output, "release/app.apk", 64, 128, 10, () -> {});
            ok(output.isFile() && output.length() == 32);
            fails(archive("release/app.apk", "release/app2.apk"), "release/*.apk", 64, 128, 10);
            fails(archive("../app.apk"), "*.apk", 64, 128, 10);
            fails(archive("/app.apk"), "*.apk", 64, 128, 10);
            fails(archive("release\\app.apk"), "*.apk", 64, 128, 10);
            fails(archive("readme.txt"), "app.apk", 64, 128, 10);
            fails(archive("app.apk"), "app.apk", 16, 128, 10);
            fails(archive("readme.txt", "app.apk"), "app.apk", 64, 48, 10);
            fails(archive("readme.txt", "app.apk"), "app.apk", 64, 128, 1);
            try { SafeArchive.extract(archive("app.apk"), output, "app.apk", 64, 128, 10, () -> { throw new IOException("Canceled"); }); throw new AssertionError("Cancellation ignored"); }
            catch (IOException expected) { ok(expected.getMessage().equals("Canceled")); }
            System.out.println("Passed " + checks + " bounded archive checks");
        } finally {
            File[] files = root.listFiles(); if (files != null) for (File file : files) file.delete(); root.delete();
        }
    }
}
