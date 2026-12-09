package org.vrmods.hub.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Extracts one explicitly named APK to a fixed private path; archive paths never become output paths. */
public final class SafeArchive {
    public interface CancelCheck { void check() throws IOException; }
    private SafeArchive() { }
    public static void extract(File archive, File target, String pattern, long maxApk, long maxExpanded, int maxEntries, CancelCheck cancel) throws IOException {
        boolean found = false;
        int entries = 0;
        long total = 0;
        try (ZipInputStream zip = new ZipInputStream(new FileInputStream(archive))) {
            ZipEntry entry;
            byte[] buffer = new byte[65536];
            while ((entry = zip.getNextEntry()) != null) {
                cancel.check();
                if (++entries > maxEntries) throw new HubException("core.error.archiveEntries");
                String name = entry.getName();
                boolean selected = !entry.isDirectory() && UpdatePolicy.matchesAsset(name, pattern);
                if (selected && found) throw new HubException("core.error.archiveAmbiguous");
                if (selected && (!name.endsWith(".apk") || name.contains("..") || name.startsWith("/") || name.contains("\\"))) throw new HubException("core.error.archivePath");
                OutputStream out = selected ? new FileOutputStream(target) : null;
                long entryBytes = 0;
                try {
                    int count;
                    while ((count = zip.read(buffer)) != -1) {
                        cancel.check(); total += count; entryBytes += count;
                        if (total > maxExpanded || (selected && entryBytes > maxApk)) throw new HubException("core.error.archiveSize");
                        if (out != null) out.write(buffer, 0, count);
                    }
                } finally { if (out != null) out.close(); }
                if (selected) found = true;
                zip.closeEntry();
            }
        }
        if (!found) throw new HubException("core.error.archiveMissing");
    }
}
