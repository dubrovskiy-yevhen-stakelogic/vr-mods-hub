import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.*;
import org.vrmods.hub.build.*;

/** ElfSegments (gamecode.py load_segments/read_range port) and the fill map (section 5). */
public final class GamecodeFillTest {
    public static void main(String[] args) throws Exception {
        File work = BuildTestSupport.fresh(new File(args.length > 0 ? args[0] : "work"), "build-tests-fill");
        RebuildFixture fx = new RebuildFixture(new File(work, "fx"));

        // ---- ElfSegments over the STORED engine inside the stock base ----
        try (ApkRewriter.Zip base = ApkRewriter.Zip.open(new File(fx.stockDir, "base.apk"))) {
            ElfSegments elf = GamecodeFill.openEngine(base, RebuildFixture.ENGINE, fx.engine.length);
            BuildTestSupport.eq(elf.segments.size(), 3, "PT_LOAD with filesz > 0 only (PT_DYNAMIC and an empty PT_LOAD skipped)");
            BuildTestSupport.eq(elf.fileOffset(0x10010, 16), 0x1010L, "offset in first segment");
            BuildTestSupport.eq(elf.fileOffset(0x20810, 32), 0x3810L, "overlapping PT_LOADs: the first in table order wins");
            BuildTestSupport.eq(elf.fileOffset(0x11ff0, 16), 0x2ff0L, "range ending exactly at the segment end");
            for (int r = 0; r < RebuildFixture.RANGES.length; r++)
                BuildTestSupport.check(Arrays.equals(elf.readRange(RebuildFixture.RANGES[r][0], (int) RebuildFixture.RANGES[r][1]), fx.rangeBytes(r)), "readRange " + r);
            BuildTestSupport.fails("game.engineMismatch", () -> elf.fileOffset(0x11ff1, 16), "range crossing the segment end");
            BuildTestSupport.fails("game.engineMismatch", () -> elf.fileOffset(0x30000, 4), "range outside every segment");
            BuildTestSupport.fails("game.engineMismatch", () -> elf.fileOffset(0x0ffff, 4), "range starting before a segment");
            BuildTestSupport.fails("game.engineMismatch", () -> GamecodeFill.openEngine(base, RebuildFixture.ENGINE, fx.engine.length + 1), "engine size differs");
            BuildTestSupport.fails("game.engineMismatch", () -> GamecodeFill.openEngine(base, "assets/b.txt", base.entry("assets/b.txt").size), "deflated engine refused");
        }
        // ---- bad ELF headers ----
        File bad = new File(work, "bad-elf.apk");
        byte[] notElf = fx.engine.clone(); notElf[1] = 'X';
        byte[] machine = fx.engine.clone(); ByteBuffer.wrap(machine).order(ByteOrder.LITTLE_ENDIAN).putShort(0x12, (short) 62);
        byte[] phnum = fx.engine.clone(); ByteBuffer.wrap(phnum).order(ByteOrder.LITTLE_ENDIAN).putShort(0x38, (short) 0);
        byte[] phent = fx.engine.clone(); ByteBuffer.wrap(phent).order(ByteOrder.LITTLE_ENDIAN).putShort(0x36, (short) 64);
        byte[] be = fx.engine.clone(); be[5] = 2;
        byte[] phoff = fx.engine.clone(); ByteBuffer.wrap(phoff).order(ByteOrder.LITTLE_ENDIAN).putLong(0x20, fx.engine.length - 10);
        byte[] segOff = fx.engine.clone(); ByteBuffer.wrap(segOff).order(ByteOrder.LITTLE_ENDIAN).putLong(64 + 8, fx.engine.length - 8); // first PT_LOAD p_offset near the end
        Object[][] cases = {{notElf, "magic"}, {machine, "e_machine"}, {phnum, "e_phnum 0"}, {phent, "e_phentsize"}, {be, "big endian"}, {phoff, "phdrs outside"}};
        for (Object[] c : cases) {
            BuildTestSupport.zip(bad, Collections.singletonList(BuildTestSupport.stored(RebuildFixture.ENGINE, (byte[]) c[0])));
            try (ApkRewriter.Zip z = ApkRewriter.Zip.open(bad)) {
                BuildTestSupport.fails("game.engineMismatch", () -> GamecodeFill.openEngine(z, RebuildFixture.ENGINE, fx.engine.length), "bad ELF: " + c[1]);
            }
        }
        BuildTestSupport.zip(bad, Collections.singletonList(BuildTestSupport.stored(RebuildFixture.ENGINE, segOff)));
        try (ApkRewriter.Zip z = ApkRewriter.Zip.open(bad)) {
            ElfSegments elf = GamecodeFill.openEngine(z, RebuildFixture.ENGINE, fx.engine.length);
            BuildTestSupport.fails("game.engineMismatch", () -> elf.readRange(0x10010, 16), "segment maps past the engine end");
        }

        // ---- fill map ----
        byte[] mapBytes = Json.canonical(fx.fillMap("lib/arm64-v8a/librdrvr.so", fx.rdrvrHoled, fx.rdrvrReal, RebuildFixture.RDRVR_DST));
        GamecodeFill fill = GamecodeFill.parse(mapBytes);
        BuildTestSupport.eq(fill.ranges.size(), 3, "ranges parsed");
        Map<String, Object> engineRef = RebuildFixture.ref3("path", RebuildFixture.ENGINE, "sha256", BuildTestSupport.sha(fx.engine), "size", (long) fx.engine.length);
        Map<String, Object> entry = new TreeMap<>();
        entry.put("path", "lib/arm64-v8a/librdrvr.so"); entry.put("size", (long) fx.rdrvrReal.length);
        entry.put("sourceSha256", BuildTestSupport.sha(fx.rdrvrHoled)); entry.put("sha256", BuildTestSupport.sha(fx.rdrvrReal));
        fill.checkAgainst(engineRef, entry);
        BuildTestSupport.passed++;
        Map<String, Object> otherEntry = new TreeMap<>(entry); otherEntry.put("path", "lib/arm64-v8a/libopenxr_loader.so");
        BuildTestSupport.fails("game.invalidPack", () -> fill.checkAgainst(engineRef, otherEntry), "target path must equal the entry");

        File target = new File(work, "librdrvr.so");
        try (ApkRewriter.Zip base = ApkRewriter.Zip.open(new File(fx.stockDir, "base.apk"))) {
            ElfSegments elf = GamecodeFill.openEngine(base, RebuildFixture.ENGINE, fx.engine.length);
            Files.write(target.toPath(), fx.rdrvrHoled);
            fill.apply(elf, target);
            BuildTestSupport.check(Arrays.equals(Files.readAllBytes(target.toPath()), fx.rdrvrReal), "fill gives the real build bit for bit");
            Files.write(target.toPath(), fx.rdrvrReal);
            BuildTestSupport.fails("game.fillMismatch", () -> fill.apply(elf, target), "source is not the holed build");
            byte[] holedWrong = fx.rdrvrHoled.clone(); holedWrong[50] ^= 1;
            Files.write(target.toPath(), holedWrong);
            BuildTestSupport.fails("game.fillMismatch", () -> fill.apply(elf, target), "holed hash");
        }
        // an engine whose range bytes differ → engineMismatch
        byte[] patched = fx.engine.clone(); patched[0x1010] ^= 1;
        BuildTestSupport.zip(bad, Collections.singletonList(BuildTestSupport.stored(RebuildFixture.ENGINE, patched)));
        try (ApkRewriter.Zip z = ApkRewriter.Zip.open(bad)) {
            ElfSegments elf = GamecodeFill.openEngine(z, RebuildFixture.ENGINE, fx.engine.length);
            Files.write(target.toPath(), fx.rdrvrHoled);
            BuildTestSupport.fails("game.engineMismatch", () -> fill.apply(elf, target), "range hash differs");
        }
        // a map whose target hash is wrong → fillMismatch after filling
        Map<String, Object> wrongMap = fx.fillMap("lib/arm64-v8a/librdrvr.so", fx.rdrvrHoled, fx.rdrvrReal, RebuildFixture.RDRVR_DST);
        @SuppressWarnings("unchecked") Map<String, Object> t = (Map<String, Object>) wrongMap.get("target");
        t.put("sha256", BuildTestSupport.sha(fx.rdrvrHoled));
        GamecodeFill wrong = GamecodeFill.parse(Json.canonical(wrongMap));
        try (ApkRewriter.Zip base = ApkRewriter.Zip.open(new File(fx.stockDir, "base.apk"))) {
            ElfSegments elf = GamecodeFill.openEngine(base, RebuildFixture.ENGINE, fx.engine.length);
            Files.write(target.toPath(), fx.rdrvrHoled);
            BuildTestSupport.fails("game.fillMismatch", () -> wrong.apply(elf, target), "final hash differs");
        }

        // ---- map validation → invalidPack ----
        BuildTestSupport.fails("game.invalidPack", () -> GamecodeFill.parse(mutate(fx, m -> range(m, 0).put("dst", Arrays.asList(100L, 108L)))), "overlapping dst");
        BuildTestSupport.fails("game.invalidPack", () -> GamecodeFill.parse(mutate(fx, m -> range(m, 0).put("dst", Arrays.asList(5000L, 100L)))), "dst not sorted");
        BuildTestSupport.fails("game.invalidPack", () -> GamecodeFill.parse(mutate(fx, m -> range(m, 2).put("dst", Collections.singletonList(8190L)))), "dst past the target end");
        BuildTestSupport.fails("game.invalidPack", () -> GamecodeFill.parse(mutate(fx, m -> range(m, 1).put("dst", Collections.singletonList(50L)))), "ranges not sorted by dst[0]");
        BuildTestSupport.fails("game.invalidPack", () -> GamecodeFill.parse(mutate(fx, m -> range(m, 0).put("extra", 1L))), "unknown field");
        BuildTestSupport.fails("game.invalidPack", () -> GamecodeFill.parse(mutate(fx, m -> range(m, 0).put("id", "bad-id"))), "id pattern");
        BuildTestSupport.fails("game.invalidPack", () -> GamecodeFill.parse(mutate(fx, m -> range(m, 0).put("length", 65537L))), "length above 65536");
        BuildTestSupport.fails("game.invalidPack", () -> GamecodeFill.parse(mutate(fx, m -> m.put("formatVersion", 2L))), "formatVersion");
        BuildTestSupport.fails("game.invalidPack", () -> GamecodeFill.parse(mutate(fx, m -> m.put("ranges", new ArrayList<>()))), "no ranges");
        BuildTestSupport.fails("game.invalidPack", () -> GamecodeFill.parse((new String(mapBytes, "US-ASCII").replace(",", ", ")).getBytes("US-ASCII")), "non-canonical bytes");
        System.out.println("GamecodeFillTest OK (" + BuildTestSupport.passed + " checks)");
    }

    interface Mutation { void apply(Map<String, Object> m); }
    static byte[] mutate(RebuildFixture fx, Mutation mutation) {
        Map<String, Object> m = fx.fillMap("lib/arm64-v8a/librdrvr.so", fx.rdrvrHoled, fx.rdrvrReal, RebuildFixture.RDRVR_DST);
        mutation.apply(m);
        return Json.canonical(m);
    }
    @SuppressWarnings("unchecked")
    static Map<String, Object> range(Map<String, Object> m, int i) { return (Map<String, Object>) ((List<Object>) m.get("ranges")).get(i); }
}
