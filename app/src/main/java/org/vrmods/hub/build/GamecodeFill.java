package org.vrmods.hub.build;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Gamecode fill map (GAME-BUILD-PACK.md section 5): copies the engine ranges named by {@code files/NNNN.fill.json}
 * from the player's own {@code librdr.so} into a holed payload {@code .so}. No Rockstar bytes ship in the pack.
 * Map problems → {@code game.invalidPack}; engine problems → {@code game.engineMismatch}; a wrong result → {@code game.fillMismatch}.
 */
public final class GamecodeFill {
    public static final int MAX_RANGES = 4096, MAX_DST = 16, MAX_LENGTH = 65536, MAX_TOTAL = 1 << 20;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_]{1,128}");

    public static final class Range {
        public final String id; public final long vaddr; public final int length; public final String sha256; public final long[] dst;
        Range(String id, long vaddr, int length, String sha256, long[] dst) { this.id = id; this.vaddr = vaddr; this.length = length; this.sha256 = sha256; this.dst = dst; }
    }
    public final String enginePath, engineSha256; public final long engineSize;
    public final String targetPath, holedSha256, targetSha256; public final long targetSize;
    public final List<Range> ranges;

    private GamecodeFill(Map<String, Object> root) throws IOException {
        GameContent.keys(root, "engine", "formatVersion", "ranges", "target");
        if (GameContent.num(root, "formatVersion") != 1) throw bad("formatVersion");
        Map<String, Object> engine = GameContent.obj(root.get("engine"), "engine");
        GameContent.keys(engine, "path", "sha256", "size");
        enginePath = GameContent.str(engine, "path"); engineSha256 = GameContent.str(engine, "sha256"); engineSize = GameContent.num(engine, "size");
        Map<String, Object> target = GameContent.obj(root.get("target"), "target");
        GameContent.keys(target, "holedSha256", "path", "sha256", "size");
        targetPath = GameContent.str(target, "path"); holedSha256 = GameContent.str(target, "holedSha256");
        targetSha256 = GameContent.str(target, "sha256"); targetSize = GameContent.num(target, "size");
        if (!GameContent.isHex64(engineSha256) || !GameContent.isHex64(holedSha256) || !GameContent.isHex64(targetSha256)) throw bad("hashes");
        List<Object> list = GameContent.arr(root, "ranges");
        if (list.isEmpty() || list.size() > MAX_RANGES) throw bad("range count");
        List<Range> out = new ArrayList<>(); long total = 0, previousFirst = -1;
        List<long[]> intervals = new ArrayList<>();
        for (Object o : list) {
            Map<String, Object> r = GameContent.obj(o, "range");
            GameContent.keys(r, "dst", "id", "length", "sha256", "vaddr");
            String id = GameContent.str(r, "id"), sha = GameContent.str(r, "sha256");
            long vaddr = GameContent.num(r, "vaddr"), length = GameContent.num(r, "length");
            if (!ID.matcher(id).matches() || !GameContent.isHex64(sha) || length < 1 || length > MAX_LENGTH) throw bad("range " + id);
            List<Object> dl = GameContent.arr(r, "dst");
            if (dl.isEmpty() || dl.size() > MAX_DST) throw bad("dst count " + id);
            long[] dst = new long[dl.size()];
            for (int i = 0; i < dst.length; i++) {
                Map<String, Object> holder = Collections.singletonMap("dst", dl.get(i));
                dst[i] = GameContent.num(holder, "dst");
                if (i > 0 && dst[i] <= dst[i - 1]) throw bad("dst not sorted " + id);
                if (dst[i] > targetSize - length) throw bad("dst outside the target " + id);
                intervals.add(new long[]{dst[i], dst[i] + length});
                if ((total += length) > MAX_TOTAL) throw bad("too many filled bytes");
            }
            if (dst[0] <= previousFirst) throw bad("ranges not sorted by dst[0]");
            previousFirst = dst[0];
            out.add(new Range(id, vaddr, (int) length, sha, dst));
        }
        intervals.sort((a, b) -> Long.compare(a[0], b[0]));
        for (int i = 1; i < intervals.size(); i++) if (intervals.get(i)[0] < intervals.get(i - 1)[1]) throw bad("overlapping dst intervals");
        ranges = Collections.unmodifiableList(out);
    }

    public static GamecodeFill parse(byte[] bytes) throws IOException {
        return new GamecodeFill(GameContent.obj(GameContent.parseJson(bytes), "fill map"));
    }

    /** Section 5.1: {@code engine} equals the manifest engine; {@code target} equals the owning entry. */
    public void checkAgainst(Map<String, Object> manifestEngine, Map<String, Object> entry) throws IOException {
        if (!enginePath.equals(GameContent.str(manifestEngine, "path")) || !engineSha256.equals(GameContent.str(manifestEngine, "sha256"))
                || engineSize != GameContent.num(manifestEngine, "size")) throw bad("engine differs from the manifest engine");
        if (!targetPath.equals(GameContent.str(entry, "path")) || targetSize != GameContent.num(entry, "size")
                || !holedSha256.equals(GameContent.str(entry, "sourceSha256")) || !targetSha256.equals(GameContent.str(entry, "sha256")))
            throw bad("target differs from its entry");
    }

    /** The engine inside the INPUT base APK (section 5.2 steps 1-5). The caller keeps the Zip open while using it. */
    public static ElfSegments openEngine(ApkRewriter.Zip base, String enginePath, long engineSize) throws IOException {
        ApkRewriter.Zip.Entry e = base.entry(enginePath);
        if (e == null || e.method != 0 || e.size != engineSize || e.csize != engineSize) throw GameContent.fail("game.engineMismatch", "engine entry is missing, compressed or has another size");
        long start;
        try { start = base.dataStart(e); } catch (IOException x) { throw GameContent.fail("game.engineMismatch", GameContent.describe(x)); }
        return ElfSegments.load(base.channel(), start, engineSize);
    }

    /**
     * Fills {@code target} in place (section 5.2 step 8): checks the holed hash, reads and checks every range from the engine,
     * writes it at every {@code dst}, then requires the final hash. The file is fsynced.
     */
    public void apply(ElfSegments engine, File target) throws IOException {
        if (target.length() != targetSize) throw GameContent.fail("game.fillMismatch", "holed size");
        if (!fileSha256(target).equals(holedSha256)) throw GameContent.fail("game.fillMismatch", "holed source hash");
        try (FileChannel ch = FileChannel.open(target.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            for (Range r : ranges) {
                byte[] bytes = engine.readRange(r.vaddr, r.length);
                if (!GameContent.sha256(bytes).equals(r.sha256)) throw GameContent.fail("game.engineMismatch", "range hash " + r.id);
                for (long d : r.dst) { ByteBuffer b = ByteBuffer.wrap(bytes); while (b.hasRemaining()) ch.write(b, d + b.position()); }
            }
            ch.force(true);
        }
        if (!fileSha256(target).equals(targetSha256)) throw GameContent.fail("game.fillMismatch", "filled hash for " + targetPath);
    }

    static String fileSha256(File f) throws IOException {
        MessageDigest md = GameContent.sha256();
        try (InputStream in = new FileInputStream(f)) { byte[] buf = new byte[1 << 16]; int r; while ((r = in.read(buf)) > 0) md.update(buf, 0, r); }
        return GameContent.hex(md.digest());
    }
    private static IOException bad(String detail) { return GameContent.fail("game.invalidPack", "fill map: " + detail); }
}
