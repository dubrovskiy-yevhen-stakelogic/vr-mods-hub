import static java.nio.charset.StandardCharsets.US_ASCII;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import org.vrmods.hub.build.*;

/** VRMD v1 delta format and the section 4 manifest selection table. */
public final class ManifestDeltaTest {
    public static void main(String[] args) throws Exception {
        byte[] from = "abc".getBytes(US_ASCII), to = "abXYc".getBytes(US_ASCII);
        // Hand-built delta at the documented byte offsets: COPY(0,2) ADD("XY") COPY(2,1)
        ByteBuffer b = ByteBuffer.allocate(84 + 9 + 7 + 9).order(ByteOrder.LITTLE_ENDIAN);
        b.put("VRMD".getBytes(US_ASCII)).put((byte) 1).put(new byte[3]).putInt(3).putInt(5)
         .put(GameContent.sha256().digest(from)).put(GameContent.sha256().digest(to)).putInt(3)
         .put((byte) 1).putInt(0).putInt(2).put((byte) 2).putInt(2).put("XY".getBytes(US_ASCII)).put((byte) 1).putInt(2).putInt(1);
        byte[] delta = b.array();
        BuildTestSupport.check(Arrays.equals(ManifestDelta.apply(delta, from), to), "hand-built delta applies");
        BuildTestSupport.eq(ManifestDelta.fromSha256(delta), BuildTestSupport.sha(from), "header fromSha256 @16");
        BuildTestSupport.eq(ManifestDelta.toSha256(delta), BuildTestSupport.sha(to), "header toSha256 @48");

        // Encoder round trip on bigger data
        byte[] stock = BuildTestSupport.random(1, 14160);
        byte[] modded = BuildTestSupport.concat(Arrays.copyOf(stock, 7000), BuildTestSupport.random(2, 3552), Arrays.copyOfRange(stock, 7000, 14160));
        byte[] d = BuildTestSupport.delta(stock, modded);
        BuildTestSupport.check(Arrays.equals(ManifestDelta.apply(d, stock), modded), "encoder round trip");

        // Corruptions → game.deltaMismatch
        BuildTestSupport.fails("game.deltaMismatch", () -> ManifestDelta.apply(delta, "abd".getBytes(US_ASCII)), "wrong input manifest");
        BuildTestSupport.fails("game.deltaMismatch", () -> ManifestDelta.apply(Arrays.copyOf(delta, delta.length + 1), from), "trailing byte");
        BuildTestSupport.fails("game.deltaMismatch", () -> ManifestDelta.apply(Arrays.copyOf(delta, delta.length - 1), from), "truncated op");
        byte[] magic = delta.clone(); magic[0] = 'X';
        BuildTestSupport.fails("game.deltaMismatch", () -> ManifestDelta.apply(magic, from), "magic");
        byte[] version = delta.clone(); version[4] = 2;
        BuildTestSupport.fails("game.deltaMismatch", () -> ManifestDelta.apply(version, from), "version");
        byte[] reserved = delta.clone(); reserved[6] = 1;
        BuildTestSupport.fails("game.deltaMismatch", () -> ManifestDelta.apply(reserved, from), "reserved");
        byte[] toSha = delta.clone(); toSha[50] ^= 1;
        BuildTestSupport.fails("game.deltaMismatch", () -> ManifestDelta.apply(toSha, from), "toSha256");
        byte[] copyBounds = delta.clone(); ByteBuffer.wrap(copyBounds).order(ByteOrder.LITTLE_ENDIAN).putInt(84 + 9 + 7 + 1, 3); // COPY(3,1) past fromSize
        BuildTestSupport.fails("game.deltaMismatch", () -> ManifestDelta.apply(copyBounds, from), "COPY bounds");
        byte[] count = delta.clone(); ByteBuffer.wrap(count).order(ByteOrder.LITTLE_ENDIAN).putInt(80, 2);
        BuildTestSupport.fails("game.deltaMismatch", () -> ManifestDelta.apply(count, from), "opCount 2 leaves trailing ops / short output");
        byte[] zero = delta.clone(); ByteBuffer.wrap(zero).order(ByteOrder.LITTLE_ENDIAN).putInt(80, 0);
        BuildTestSupport.fails("game.deltaMismatch", () -> ManifestDelta.apply(zero, from), "opCount 0");
        byte[] tag = delta.clone(); tag[84] = 3;
        BuildTestSupport.fails("game.deltaMismatch", () -> ManifestDelta.apply(tag, from), "unknown tag");
        byte[] big = delta.clone(); ByteBuffer.wrap(big).order(ByteOrder.LITTLE_ENDIAN).putInt(12, (1 << 20) + 1);
        BuildTestSupport.fails("game.deltaMismatch", () -> ManifestDelta.apply(big, from), "toSize above 1 MiB");

        // Selection table
        byte[] other = BuildTestSupport.random(3, 17712);
        Map<String, Object> field = new TreeMap<>();
        field.put("sha256", BuildTestSupport.sha(modded)); field.put("size", (long) modded.length);
        field.put("acceptInstalled", Collections.singletonList(BuildTestSupport.sha(other)));
        Map<String, Object> deltaRef = new TreeMap<>(); deltaRef.put("fromSha256", BuildTestSupport.sha(stock)); deltaRef.put("source", "files/m.delta");
        deltaRef.put("sha256", BuildTestSupport.sha(d)); deltaRef.put("size", (long) d.length);
        field.put("deltas", Collections.singletonList(deltaRef));
        ManifestDelta.DeltaSource src = x -> d;
        BuildTestSupport.check(Arrays.equals(ManifestDelta.select(modded, field, src), modded), "row 1: already the target manifest");
        BuildTestSupport.check(Arrays.equals(ManifestDelta.select(other, field, src), other), "row 2: acceptInstalled keeps M");
        BuildTestSupport.check(Arrays.equals(ManifestDelta.select(stock, field, src), modded), "row 3: delta from stock");
        BuildTestSupport.fails("game.unsupportedInstall", () -> ManifestDelta.select(BuildTestSupport.random(4, 100), field, src), "row 4: unknown manifest");
        Map<String, Object> wrongTarget = new TreeMap<>(field); wrongTarget.put("sha256", BuildTestSupport.sha(other));
        BuildTestSupport.fails("game.deltaMismatch", () -> ManifestDelta.select(stock, wrongTarget, src), "delta result must hash to manifest.sha256");
        System.out.println("ManifestDeltaTest OK (" + BuildTestSupport.passed + " checks)");
    }
}
