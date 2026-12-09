package org.vrmods.hub.build;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * ELF64 PT_LOAD reader over an engine stored inside an APK (GAME-BUILD-PACK.md section 5.2 steps 4-7).
 * A Java port of the kit's {@code gamecode.py} {@code load_segments} / {@code read_range}: the FIRST PT_LOAD segment
 * (in table order, {@code p_filesz > 0}) that contains the whole range wins. Problems → {@code game.engineMismatch}.
 */
public final class ElfSegments {
    public static final int EM_AARCH64 = 183;
    /** One kept PT_LOAD: vaddr, file offset, file size (as in gamecode.py). */
    public static final class Segment {
        public final long vaddr, offset, filesz;
        Segment(long vaddr, long offset, long filesz) { this.vaddr = vaddr; this.offset = offset; this.filesz = filesz; }
    }

    private final FileChannel channel;
    private final long base, size;
    public final List<Segment> segments;

    /**
     * @param channel the file holding the engine bytes (the APK)
     * @param base    the engine's first byte in {@code channel} (the STORED entry's data start from the local header)
     * @param size    the engine size ({@code engine.size})
     */
    public static ElfSegments load(FileChannel channel, long base, long size) throws IOException {
        return new ElfSegments(channel, base, size);
    }
    private ElfSegments(FileChannel channel, long base, long size) throws IOException {
        this.channel = channel; this.base = base; this.size = size;
        if (size < 64) throw bad("engine too small");
        ByteBuffer h = readAbs(0, 64);
        if (h.get(0) != 0x7f || h.get(1) != 'E' || h.get(2) != 'L' || h.get(3) != 'F' || h.get(4) != 2 || h.get(5) != 1)
            throw bad("not a 64-bit little-endian ELF file");
        if ((h.getShort(0x12) & 0xffff) != EM_AARCH64) throw bad("e_machine is not AArch64");
        long phoff = h.getLong(0x20);
        int phentsize = h.getShort(0x36) & 0xffff, phnum = h.getShort(0x38) & 0xffff;
        if (phentsize != 56 || phnum < 1 || phnum > 64) throw bad("program header table shape");
        if (phoff < 64 || phoff > size || phoff + 56L * phnum > size) throw bad("program header table outside the engine");
        ByteBuffer t = readAbs(phoff, 56 * phnum);
        List<Segment> list = new ArrayList<>();
        for (int i = 0; i < phnum; i++) {
            int at = 56 * i;
            int type = t.getInt(at);
            long off = t.getLong(at + 8), vaddr = t.getLong(at + 16), filesz = t.getLong(at + 32);
            if (type == 1 && filesz != 0) list.add(new Segment(vaddr, off, filesz));
        }
        segments = Collections.unmodifiableList(list);
    }

    /** The engine file offset of {@code [vaddr, vaddr+length)}: first containing segment, bounded by the engine size. */
    public long fileOffset(long vaddr, int length) throws IOException {
        if (vaddr < 0 || length < 1) throw bad("bad range");
        for (Segment s : segments) {
            // unsigned containment: s.vaddr <= vaddr && vaddr + length <= s.vaddr + s.filesz
            if (Long.compareUnsigned(s.vaddr, vaddr) > 0) continue;
            long rel = vaddr - s.vaddr;                                   // >= 0 unsigned
            if (Long.compareUnsigned(rel, s.filesz) > 0 || Long.compareUnsigned(s.filesz - rel, length) < 0) continue;
            long off = s.offset + rel;
            if (s.offset < 0 || off < 0 || off > size - length) throw bad(String.format("range 0x%x+%d maps outside the engine", vaddr, length));
            return off;
        }
        throw bad(String.format("range 0x%x+%d is outside the loaded engine segments", vaddr, length));
    }
    /** Reads {@code length} bytes at {@code vaddr} (gamecode.py read_range). */
    public byte[] readRange(long vaddr, int length) throws IOException {
        long off = fileOffset(vaddr, length);
        ByteBuffer b = readAbs(off, length);
        byte[] out = new byte[length]; b.get(out); return out;
    }

    private ByteBuffer readAbs(long engineOffset, int n) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN);
        while (b.hasRemaining()) { int r = channel.read(b, base + engineOffset + b.position()); if (r < 0) throw bad("unexpected end of engine"); }
        b.flip(); return b;
    }
    private static IOException bad(String detail) { return GameContent.fail("game.engineMismatch", detail); }
}
