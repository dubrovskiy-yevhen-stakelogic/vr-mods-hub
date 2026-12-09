package org.vrmods.hub.build;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;

/**
 * Manifest selection and the binary {@code VRMD} v1 delta (GAME-BUILD-PACK.md section 4). Pure Java.
 * Structural or hash problems in a delta → {@code game.deltaMismatch}; no usable row → {@code game.unsupportedInstall}.
 */
public final class ManifestDelta {
    public static final int MAX_TO_SIZE = 1 << 20;
    public static final int MAX_OPS = 65536;
    private static final byte[] MAGIC = "VRMD".getBytes(StandardCharsets.US_ASCII);
    private ManifestDelta() { }

    /** Loads a delta file by its manifest {@code source}. */
    public interface DeltaSource { byte[] read(Map<String, Object> delta) throws IOException; }

    /**
     * Picks the output manifest for an input base manifest {@code m} (the section 4 table).
     * {@code manifestField} is the schema-2 {@code manifest} object.
     */
    public static byte[] select(byte[] m, Map<String, Object> manifestField, DeltaSource deltas) throws IOException {
        String want = GameContent.str(manifestField, "sha256");
        long wantSize = GameContent.num(manifestField, "size");
        String have = GameContent.sha256(m);
        if (have.equals(want)) {
            if (m.length != wantSize) throw GameContent.fail("game.invalidPack", "manifest size disagrees with its hash");
            return m;
        }
        for (Object a : GameContent.arr(manifestField, "acceptInstalled")) if (have.equals(a)) return m;
        for (Object o : GameContent.arr(manifestField, "deltas")) {
            Map<String, Object> d = GameContent.obj(o, "delta");
            if (!have.equals(GameContent.str(d, "fromSha256"))) continue;
            byte[] file = deltas.read(d);
            byte[] out = apply(file, m);
            if (!GameContent.sha256(out).equals(want) || out.length != wantSize) throw GameContent.fail("game.deltaMismatch", "delta result differs from manifest.sha256");
            return out;
        }
        throw GameContent.fail("game.unsupportedInstall", "unknown AndroidManifest.xml " + have);
    }

    /** Applies a VRMD v1 delta to {@code from}; checks fromSize/fromSha256, op bounds, the exact file end and toSha256. */
    public static byte[] apply(byte[] delta, byte[] from) throws IOException {
        if (delta.length < 84) throw bad("short delta");
        ByteBuffer b = ByteBuffer.wrap(delta).order(ByteOrder.LITTLE_ENDIAN);
        if (!Arrays.equals(Arrays.copyOfRange(delta, 0, 4), MAGIC)) throw bad("magic");
        if (delta[4] != 1 || delta[5] != 0 || delta[6] != 0 || delta[7] != 0) throw bad("version/reserved");
        long fromSize = b.getInt(8) & 0xffffffffL, toSize = b.getInt(12) & 0xffffffffL;
        byte[] fromSha = Arrays.copyOfRange(delta, 16, 48), toSha = Arrays.copyOfRange(delta, 48, 80);
        long opCount = b.getInt(80) & 0xffffffffL;
        if (toSize > MAX_TO_SIZE) throw bad("toSize");
        if (opCount < 1 || opCount > MAX_OPS) throw bad("opCount");
        if (from.length != fromSize || !Arrays.equals(GameContent.sha256().digest(from), fromSha)) throw bad("input manifest differs from fromSha256/fromSize");
        byte[] out = new byte[(int) toSize]; int o = 0, p = 84;
        for (long i = 0; i < opCount; i++) {
            if (p + 5 > delta.length) throw bad("truncated op");
            int tag = delta[p] & 0xff;
            if (tag == 0x01) {
                if (p + 9 > delta.length) throw bad("truncated COPY");
                long src = b.getInt(p + 1) & 0xffffffffL, len = b.getInt(p + 5) & 0xffffffffL;
                if (len < 1 || src + len > fromSize || o + len > toSize) throw bad("COPY bounds");
                System.arraycopy(from, (int) src, out, o, (int) len); o += (int) len; p += 9;
            } else if (tag == 0x02) {
                long len = b.getInt(p + 1) & 0xffffffffL;
                if (len < 1 || o + len > toSize || p + 5 + len > delta.length) throw bad("ADD bounds");
                System.arraycopy(delta, p + 5, out, o, (int) len); o += (int) len; p += 5 + (int) len;
            } else throw bad("unknown op tag " + tag);
        }
        if (o != toSize) throw bad("op lengths do not sum to toSize");
        if (p != delta.length) throw bad("trailing bytes after the last op");
        if (!Arrays.equals(GameContent.sha256().digest(out), toSha)) throw bad("toSha256");
        return out;
    }

    /** The header {@code fromSha256} as hex (for matching the manifest's {@code delta.fromSha256}). */
    public static String fromSha256(byte[] delta) throws IOException {
        if (delta.length < 84) throw bad("short delta");
        return GameContent.hex(Arrays.copyOfRange(delta, 16, 48));
    }
    /** The header {@code toSha256} as hex. */
    public static String toSha256(byte[] delta) throws IOException {
        if (delta.length < 84) throw bad("short delta");
        return GameContent.hex(Arrays.copyOfRange(delta, 48, 80));
    }

    private static IOException bad(String detail) { return GameContent.fail("game.deltaMismatch", detail); }
}
