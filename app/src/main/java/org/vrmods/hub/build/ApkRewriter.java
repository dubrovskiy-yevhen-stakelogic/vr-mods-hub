package org.vrmods.hub.build;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * Streaming raw-copy ZIP rewrite of one APK (GAME-BUILD-PACK.md section 3).
 * Kept entries are copied RAW (never re-encoded) and verified against {@code game-content.json} while streaming;
 * added entries are written with sizes patched into their local headers. The output is unsigned and unaligned:
 * {@link ApkSigning} aligns stored entries (16 KiB for {@code .so}) and signs.
 * Pure Java: no android.*, no org.json. No ZIP64 (inputs and outputs stay below 4 GiB).
 */
public final class ApkRewriter {
    private ApkRewriter() { }

    /** Cancellation and byte progress. */
    public interface Progress {
        void bytes(long delta);
        boolean canceled();
        Progress NONE = new Progress() { public void bytes(long d) { } public boolean canceled() { return false; } };
    }

    // =====================================================================================================
    // Reader
    // =====================================================================================================

    /** A read-only ZIP index over a file: central directory plus local data offsets. */
    public static final class Zip implements Closeable {
        public static final class Entry {
            public final String name; public final int flags, method, time, date; public final long crc32, csize, size, localOffset;
            long dataStart = -1;
            Entry(String name, int flags, int method, int time, int date, long crc32, long csize, long size, long localOffset) {
                this.name = name; this.flags = flags; this.method = method; this.time = time; this.date = date;
                this.crc32 = crc32; this.csize = csize; this.size = size; this.localOffset = localOffset;
            }
        }
        public final File file;
        private final FileChannel channel;
        private final long length, cdOffset;
        public final List<Entry> entries;
        private final Map<String, Entry> byName = new HashMap<>();
        private final boolean duplicates;

        public static Zip open(File file) throws IOException { return open(file, GameContent.MAX_ENTRIES_PER_APK); }
        public static Zip open(File file, int maxEntries) throws IOException {
            FileChannel ch = FileChannel.open(file.toPath(), StandardOpenOption.READ);
            try { return new Zip(file, ch, maxEntries); } catch (IOException | RuntimeException e) { ch.close(); throw e; }
        }
        private Zip(File file, FileChannel channel, int maxEntries) throws IOException {
            this.file = file; this.channel = channel; this.length = channel.size();
            if (length < 22) throw bad("not a zip");
            int tail = (int) Math.min(length, 22 + 65535);
            ByteBuffer t = read(length - tail, tail);
            int eocd = -1;
            for (int i = tail - 22; i >= 0; i--) if (t.getInt(i) == 0x06054b50 && i + 22 + (t.getShort(i + 20) & 0xffff) == tail) { eocd = i; break; }
            if (eocd < 0) throw bad("no end of central directory");
            int disk = t.getShort(eocd + 4) & 0xffff, cdDisk = t.getShort(eocd + 6) & 0xffff;
            int countDisk = t.getShort(eocd + 8) & 0xffff, count = t.getShort(eocd + 10) & 0xffff;
            long cdSize = t.getInt(eocd + 12) & 0xffffffffL; cdOffset = t.getInt(eocd + 16) & 0xffffffffL;
            if (disk != 0 || cdDisk != 0 || countDisk != count) throw bad("multi-disk zip");
            if (count == 0xffff || cdSize == 0xffffffffL || cdOffset == 0xffffffffL) throw bad("zip64 is not supported");
            if (count > maxEntries) throw bad("too many entries");
            if (cdOffset + cdSize > length - tail + eocd || cdSize > 64L * 1024 * 1024) throw bad("bad central directory bounds");
            ByteBuffer cd = read(cdOffset, (int) cdSize);
            List<Entry> list = new ArrayList<>(count); boolean dup = false; int p = 0;
            for (int i = 0; i < count; i++) {
                if (p + 46 > cdSize || cd.getInt(p) != 0x02014b50) throw bad("bad central directory record");
                int flags = cd.getShort(p + 8) & 0xffff, method = cd.getShort(p + 10) & 0xffff;
                int time = cd.getShort(p + 12) & 0xffff, date = cd.getShort(p + 14) & 0xffff;
                long crc = cd.getInt(p + 16) & 0xffffffffL, csize = cd.getInt(p + 20) & 0xffffffffL, size = cd.getInt(p + 24) & 0xffffffffL;
                int nameLen = cd.getShort(p + 28) & 0xffff, extraLen = cd.getShort(p + 30) & 0xffff, commentLen = cd.getShort(p + 32) & 0xffff;
                long local = cd.getInt(p + 42) & 0xffffffffL;
                if (p + 46 + nameLen + extraLen + commentLen > cdSize) throw bad("truncated central directory");
                if (csize == 0xffffffffL || size == 0xffffffffL || local == 0xffffffffL) throw bad("zip64 is not supported");
                byte[] nb = new byte[nameLen]; cd.position(p + 46); cd.get(nb); cd.position(0);
                String name = new String(nb, StandardCharsets.UTF_8);
                if ((flags & 1) != 0) throw bad("encrypted entry " + name);
                if (local + 30 > cdOffset) throw bad("bad local offset " + name);
                Entry e = new Entry(name, flags, method, time, date, crc, csize, size, local);
                list.add(e);
                if (byName.put(name, e) != null) dup = true;
                p += 46 + nameLen + extraLen + commentLen;
            }
            entries = Collections.unmodifiableList(list); duplicates = dup;
        }
        public boolean hasDuplicates() { return duplicates; }
        public Entry entry(String name) { return byName.get(name); }
        public long length() { return length; }
        public FileChannel channel() { return channel; }

        /** Data start from the LOCAL header (section 5.2 step 3), checked to lie before the central directory. */
        public long dataStart(Entry e) throws IOException {
            if (e.dataStart >= 0) return e.dataStart;
            ByteBuffer h = read(e.localOffset, 30);
            if (h.getInt(0) != 0x04034b50) throw bad("bad local header " + e.name);
            int nameLen = h.getShort(26) & 0xffff, extraLen = h.getShort(28) & 0xffff;
            ByteBuffer nb = read(e.localOffset + 30, nameLen);
            byte[] name = new byte[nameLen]; nb.get(name);
            if (!Arrays.equals(name, e.name.getBytes(StandardCharsets.UTF_8))) throw bad("local name differs " + e.name);
            long start = e.localOffset + 30 + nameLen + extraLen;
            if (start + e.csize > cdOffset) throw bad("entry data overlaps the central directory " + e.name);
            e.dataStart = start;
            return start;
        }
        /** Reads exactly n bytes at an absolute position. */
        public ByteBuffer read(long pos, int n) throws IOException {
            ByteBuffer b = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN);
            while (b.hasRemaining()) { int r = channel.read(b, pos + b.position()); if (r < 0) throw bad("unexpected end of file"); }
            b.flip(); return b;
        }
        /** The raw (stored or compressed) bytes of an entry. */
        public InputStream rawStream(Entry e) throws IOException {
            final long start = dataStart(e), end = start + e.csize;
            return new InputStream() {
                long pos = start;
                @Override public int read() throws IOException { byte[] one = new byte[1]; int r = read(one, 0, 1); return r < 0 ? -1 : one[0] & 0xff; }
                @Override public int read(byte[] b, int off, int len) throws IOException {
                    if (pos >= end) return -1;
                    int n = (int) Math.min(len, end - pos);
                    int r = channel.read(ByteBuffer.wrap(b, off, n), pos);
                    if (r <= 0) throw bad("unexpected end of file");
                    pos += r; return r;
                }
            };
        }
        /** The uncompressed bytes of an entry (STORED or DEFLATED). */
        public InputStream open(Entry e) throws IOException {
            if (e.method == 0) return rawStream(e);
            if (e.method == 8) return new InflaterInputStream(rawStream(e), new Inflater(true), 1 << 16) {
                boolean closed;
                @Override public void close() throws IOException { if (!closed) { closed = true; inf.end(); } super.close(); }
            };
            throw bad("unsupported method " + e.method + " for " + e.name);
        }
        /** Reads a small entry fully (bounded) and checks its size and CRC. */
        public byte[] readSmall(Entry e, int max) throws IOException {
            if (e.size > max) throw bad("entry too large " + e.name);
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) e.size); CRC32 crc = new CRC32();
            try (InputStream in = open(e)) {
                byte[] buf = new byte[8192]; int r;
                while ((r = in.read(buf)) > 0) { if (out.size() + r > max) throw bad("entry too large " + e.name); out.write(buf, 0, r); crc.update(buf, 0, r); }
            }
            if (out.size() != e.size || crc.getValue() != e.crc32) throw bad("entry CRC/size mismatch " + e.name);
            return out.toByteArray();
        }
        @Override public void close() throws IOException { channel.close(); }
        private static IOException bad(String detail) { return GameContent.fail("game.unsupportedInstall", detail); }
    }

    // =====================================================================================================
    // Writer
    // =====================================================================================================

    /** Sequential ZIP writer (no ZIP64, no data descriptors, no extra fields). */
    public static final class Writer implements Closeable {
        private static final int DOS_TIME = 0, DOS_DATE = (1 << 5) | 1; // 1980-01-01 00:00
        private final FileChannel out;
        private final ByteBuffer buf = ByteBuffer.allocate(1 << 20).order(ByteOrder.LITTLE_ENDIAN);
        private long position;
        private final ByteArrayOutputStream cd = new ByteArrayOutputStream();
        private final Set<String> names = new HashSet<>();
        private final List<String> order = new ArrayList<>();
        private int count;
        private boolean finished;
        private final Progress progress;

        public Writer(File file, Progress progress) throws IOException {
            out = FileChannel.open(file.toPath(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            this.progress = progress == null ? Progress.NONE : progress;
        }
        public List<String> names() { return Collections.unmodifiableList(order); }

        /** Copies an input entry's raw bytes, verifying them against the kept-entry description. */
        public void copyRaw(Zip zip, Zip.Entry in, GameContent.Entry expect) throws IOException {
            if (in.method != expect.method || in.crc32 != expect.crc32 || in.csize != expect.csize || in.size != expect.size)
                throw GameContent.fail("game.contentMismatch", "metadata differs for " + in.name);
            long start = zip.dataStart(in);
            long header = beginEntry(in.name, in.method, in.time, in.date, in.crc32, in.csize, in.size, in.flags & 0x0800);
            MessageDigest sha = GameContent.sha256(); CRC32 crc = in.method == 0 ? new CRC32() : null;
            ByteBuffer chunk = ByteBuffer.allocate(1 << 20);
            long pos = start, end = start + in.csize;
            while (pos < end) {
                check();
                chunk.clear(); chunk.limit((int) Math.min(chunk.capacity(), end - pos));
                while (chunk.hasRemaining()) { int r = zip.channel().read(chunk, pos + chunk.position()); if (r < 0) throw GameContent.fail("game.contentMismatch", "short read " + in.name); }
                chunk.flip(); int n = chunk.remaining();
                sha.update(chunk.array(), 0, n); if (crc != null) crc.update(chunk.array(), 0, n);
                write(chunk.array(), 0, n);
                pos += n; progress.bytes(n);
            }
            if (!GameContent.hex(sha.digest()).equals(expect.rawSha256)) throw GameContent.fail("game.contentMismatch", "rawSha256 differs for " + in.name);
            if (crc != null && crc.getValue() != expect.crc32) throw GameContent.fail("game.contentMismatch", "CRC differs for " + in.name);
            endEntry(header, in.name, in.method, in.time, in.date, in.crc32, in.csize, in.size, in.flags & 0x0800);
        }

        /**
         * Adds an entry from a stream of its final (uncompressed) bytes. method 0 = stored, 8 = deflated.
         * The size must equal {@code expectedSize}; returns the SHA-256 of the uncompressed bytes.
         */
        public String add(String name, int method, InputStream data, long expectedSize) throws IOException {
            if (method != 0 && method != 8) throw new IllegalArgumentException("method");
            long header = beginEntry(name, method, DOS_TIME, DOS_DATE, 0, 0, 0, 0);
            MessageDigest sha = GameContent.sha256(); CRC32 crc = new CRC32();
            long size = 0, csize = 0; byte[] in = new byte[1 << 16];
            Deflater deflater = method == 8 ? new Deflater(Deflater.DEFAULT_COMPRESSION, true) : null;
            byte[] dbuf = method == 8 ? new byte[1 << 16] : null;
            try {
                int r;
                while ((r = data.read(in)) > 0) {
                    check();
                    if ((size += r) > expectedSize) throw GameContent.fail("game.invalidPack", "entry larger than declared " + name);
                    sha.update(in, 0, r); crc.update(in, 0, r); progress.bytes(r);
                    if (deflater == null) { write(in, 0, r); csize += r; }
                    else { deflater.setInput(in, 0, r); while (!deflater.needsInput()) { int d = deflater.deflate(dbuf); write(dbuf, 0, d); csize += d; } }
                }
                if (deflater != null) { deflater.finish(); while (!deflater.finished()) { int d = deflater.deflate(dbuf); write(dbuf, 0, d); csize += d; } }
            } finally { if (deflater != null) deflater.end(); }
            if (size != expectedSize) throw GameContent.fail("game.invalidPack", "entry smaller than declared " + name);
            if (csize > 0xFFFFFFFEL) throw GameContent.fail("game.storage", "entry too large " + name);
            endEntry(header, name, method, DOS_TIME, DOS_DATE, crc.getValue(), csize, size, 0);
            return GameContent.hex(sha.digest());
        }
        public String add(String name, int method, byte[] data) throws IOException { return add(name, method, new ByteArrayInputStream(data), data.length); }

        private long beginEntry(String name, int method, int time, int date, long crc, long csize, long size, int flags) throws IOException {
            if (finished) throw new IllegalStateException("finished");
            if (!names.add(name)) throw GameContent.fail("game.unsupportedInstall", "duplicate output entry " + name);
            if (++count > 65534) throw GameContent.fail("game.unsupportedInstall", "too many output entries");
            order.add(name);
            long header = position;
            if (header > 0xFFFFFFFEL) throw GameContent.fail("game.storage", "output exceeds 4 GiB");
            byte[] nb = name.getBytes(StandardCharsets.UTF_8);
            ByteBuffer h = ByteBuffer.allocate(30 + nb.length).order(ByteOrder.LITTLE_ENDIAN);
            h.putInt(0x04034b50).putShort((short) (method == 8 ? 20 : 10)).putShort((short) flags).putShort((short) method)
             .putShort((short) time).putShort((short) date).putInt((int) crc).putInt((int) csize).putInt((int) size)
             .putShort((short) nb.length).putShort((short) 0).put(nb);
            write(h.array(), 0, h.capacity());
            return header;
        }
        private void endEntry(long header, String name, int method, int time, int date, long crc, long csize, long size, int flags) throws IOException {
            ByteBuffer p = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
            p.putInt((int) crc).putInt((int) csize).putInt((int) size);
            patch(header + 14, p.array());
            if (position > 0xFFFFFFFEL) throw GameContent.fail("game.storage", "output exceeds 4 GiB");
            byte[] nb = name.getBytes(StandardCharsets.UTF_8);
            ByteBuffer c = ByteBuffer.allocate(46 + nb.length).order(ByteOrder.LITTLE_ENDIAN);
            c.putInt(0x02014b50).putShort((short) 20).putShort((short) (method == 8 ? 20 : 10)).putShort((short) flags)
             .putShort((short) method).putShort((short) time).putShort((short) date).putInt((int) crc).putInt((int) csize).putInt((int) size)
             .putShort((short) nb.length).putShort((short) 0).putShort((short) 0).putShort((short) 0).putShort((short) 0).putInt(0)
             .putInt((int) header).put(nb);
            cd.write(c.array(), 0, c.capacity());
        }
        /** Writes the central directory and the end record, then fsyncs. */
        public void finish() throws IOException {
            if (finished) return;
            long cdOffset = position; byte[] dir = cd.toByteArray();
            write(dir, 0, dir.length);
            if (position > 0xFFFFFFFEL) throw GameContent.fail("game.storage", "output exceeds 4 GiB");
            ByteBuffer e = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN);
            e.putInt(0x06054b50).putShort((short) 0).putShort((short) 0).putShort((short) count).putShort((short) count)
             .putInt(dir.length).putInt((int) cdOffset).putShort((short) 0);
            write(e.array(), 0, 22);
            flush(); out.force(true); finished = true;
        }
        private void write(byte[] b, int off, int len) throws IOException {
            while (len > 0) {
                int n = Math.min(len, buf.remaining()); buf.put(b, off, n); off += n; len -= n; position += n;
                if (!buf.hasRemaining()) flush();
            }
        }
        private void flush() throws IOException {
            buf.flip(); long at = position - buf.remaining();
            while (buf.hasRemaining()) at += out.write(buf, at);
            buf.clear();
        }
        private void patch(long at, byte[] data) throws IOException {
            flush(); ByteBuffer b = ByteBuffer.wrap(data);
            while (b.hasRemaining()) out.write(b, at + b.position());
        }
        private void check() throws IOException { if (progress.canceled()) throw GameContent.fail("game.cancelled", null); }
        @Override public void close() throws IOException { out.close(); }
    }

    // =====================================================================================================
    // Rewrite
    // =====================================================================================================

    /** An entry added after the kept ones (payload entries, then revision.json). */
    public interface Added {
        String name();
        int method();
        long size();
        InputStream open() throws IOException;
        /** The expected SHA-256 of the final bytes. */
        String sha256();
    }
    public static Added bytes(String name, int method, byte[] data) {
        final String sha = GameContent.sha256(data);
        return new Added() {
            public String name() { return name; } public int method() { return method; } public long size() { return data.length; }
            public InputStream open() { return new ByteArrayInputStream(data); } public String sha256() { return sha; }
        };
    }
    public static Added file(String name, int method, File file, String sha256) {
        return new Added() {
            public String name() { return name; } public int method() { return method; } public long size() { return file.length(); }
            public InputStream open() throws IOException { return new BufferedInputStream(new FileInputStream(file), 1 << 16); }
            public String sha256() { return sha256; }
        };
    }

    /**
     * Rewrites one input APK into {@code output} (unsigned).
     * Order: [manifest (base only)] + kept entries in game-content order + {@code added} in order.
     * Every input member must be classified (section 3); every kept entry must exist and verify.
     *
     * @param manifest the output AndroidManifest.xml bytes for the base, or null for a split
     * @return the output entry names in order
     */
    public static List<String> rewrite(File input, GameContent.Apk content, byte[] manifest, List<Added> added, File output, Progress progress) throws IOException {
        boolean base = content.isBase();
        if (base != (manifest != null)) throw new IllegalArgumentException("manifest is required exactly for the base");
        try (Zip zip = Zip.open(input)) {
            classify(zip, content);
            try (Writer w = new Writer(output, progress)) {
                if (base) w.add(GameContent.MANIFEST_PATH, 8, manifest);
                for (GameContent.Entry kept : content.entries) w.copyRaw(zip, zip.entry(kept.name), kept);
                for (Added a : added) {
                    String sha;
                    try (InputStream in = a.open()) { sha = w.add(a.name(), a.method(), in, a.size()); }
                    if (!sha.equals(a.sha256())) throw GameContent.fail("game.invalidPack", "added entry hash differs " + a.name());
                }
                w.finish();
                return new ArrayList<>(w.names());
            }
        }
    }

    /** The member classification of section 3. Throws {@code game.unsupportedInstall} or {@code game.contentMismatch}. */
    public static void classify(Zip zip, GameContent.Apk content) throws IOException {
        if (zip.hasDuplicates()) throw GameContent.fail("game.unsupportedInstall", "duplicate entry names in " + zip.file.getName());
        boolean base = content.isBase();
        for (Zip.Entry e : zip.entries) {
            String n = e.name;
            if (content.entry(n) != null) continue;                                             // 1. kept
            if (content.drop.contains(n) || GameContent.signatureFile(n)) continue;             // 2. dropped
            if (base && GameContent.MANIFEST_PATH.equals(n)) continue;                          // 3. manifest (section 4)
            if (base && (GameContent.ownedPath(n) || GameContent.REVISION_PATH.equals(n))) continue; // 4. replaced by the payload
            throw GameContent.fail("game.unsupportedInstall", "unexpected member " + n + " in " + content.split);  // 5.
        }
        for (GameContent.Entry kept : content.entries)
            if (zip.entry(kept.name) == null) throw GameContent.fail("game.contentMismatch", "missing " + kept.name + " in " + content.split);
    }
}
