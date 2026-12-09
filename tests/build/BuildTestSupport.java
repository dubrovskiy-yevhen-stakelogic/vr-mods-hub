import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.vrmods.hub.build.*;

/** Shared helpers for the rebuild tests (synthetic fixtures, test keys, assertions). Not a test itself. */
final class BuildTestSupport {
    private BuildTestSupport() { }
    static int passed;

    // ---- assertions ----
    static void check(boolean condition, String what) { if (!condition) throw new AssertionError(what); passed++; }
    static void eq(Object a, Object b, String what) { if (!Objects.equals(a, b)) throw new AssertionError(what + ": " + a + " != " + b); passed++; }
    interface Body { void run() throws Exception; }
    /** Expects an IOException whose message (the message key) is {@code key}. */
    static void fails(String key, Body body, String what) {
        try { body.run(); } catch (IOException e) {
            if (!key.equals(e.getMessage())) throw new AssertionError(what + ": expected " + key + ", got " + GameContent.describe(e), e);
            passed++; return;
        } catch (Exception e) { throw new AssertionError(what + ": expected " + key + ", got " + e, e); }
        throw new AssertionError(what + ": expected " + key + ", but it succeeded");
    }

    // ---- bytes ----
    static byte[] random(long seed, int n) { byte[] b = new byte[n]; new Random(seed).nextBytes(b); return b; }
    static byte[] concat(byte[]... parts) { ByteArrayOutputStream o = new ByteArrayOutputStream(); for (byte[] p : parts) o.write(p, 0, p.length); return o.toByteArray(); }
    static String sha(byte[] b) { return GameContent.sha256(b); }

    // ---- zip fixtures ----
    /** A member of a fixture ZIP: stored or deflated (deflated members get data descriptors from ZipOutputStream). */
    static final class Member { final String name; final byte[] data; final boolean stored;
        Member(String name, byte[] data, boolean stored) { this.name = name; this.data = data; this.stored = stored; } }
    static Member stored(String name, byte[] data) { return new Member(name, data, true); }
    static Member deflated(String name, byte[] data) { return new Member(name, data, false); }
    static File zip(File file, List<Member> members) throws IOException {
        file.getParentFile().mkdirs();
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(file))) {
            for (Member m : members) {
                ZipEntry e = new ZipEntry(m.name); e.setTime(315532800000L);
                if (m.stored) { CRC32 c = new CRC32(); c.update(m.data); e.setMethod(ZipEntry.STORED); e.setSize(m.data.length); e.setCompressedSize(m.data.length); e.setCrc(c.getValue()); }
                else e.setMethod(ZipEntry.DEFLATED);
                out.putNextEntry(e); out.write(m.data); out.closeEntry();
            }
        }
        return file;
    }

    // ---- ELF ----
    /**
     * A synthetic AArch64 ELF64 of {@code size} random bytes with program headers:
     * PT_LOAD(off 0x1000, vaddr 0x10000, filesz 0x2000), PT_DYNAMIC, PT_LOAD(filesz 0), PT_LOAD(off 0x3000, vaddr 0x20000, filesz 0x1000),
     * PT_LOAD(off 0x4000, vaddr 0x20800, filesz 0x800) (overlaps the previous one: the first must win).
     */
    static byte[] elf(long seed, int size) {
        byte[] b = random(seed, size);
        ByteBuffer h = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
        b[0] = 0x7f; b[1] = 'E'; b[2] = 'L'; b[3] = 'F'; b[4] = 2; b[5] = 1;
        h.putShort(0x12, (short) 183); h.putLong(0x20, 64); h.putShort(0x36, (short) 56); h.putShort(0x38, (short) 5);
        long[][] ph = {{1, 0x1000, 0x10000, 0x2000}, {2, 0x200, 0x900, 0x100}, {1, 0x500, 0x700, 0}, {1, 0x3000, 0x20000, 0x1000}, {1, 0x4000, 0x20800, 0x800}};
        for (int i = 0; i < ph.length; i++) {
            int at = 64 + 56 * i;
            h.putInt(at, (int) ph[i][0]); h.putInt(at + 4, 5); h.putLong(at + 8, ph[i][1]); h.putLong(at + 16, ph[i][2]);
            h.putLong(at + 24, ph[i][2]); h.putLong(at + 32, ph[i][3]); h.putLong(at + 40, ph[i][3]); h.putLong(at + 48, 0x1000);
        }
        return b;
    }
    /** The python reference: file offset of vaddr (first PT_LOAD wins) for the synthetic ELF. */
    static int elfOffset(long vaddr) {
        if (vaddr >= 0x10000 && vaddr < 0x12000) return (int) (0x1000 + vaddr - 0x10000);
        if (vaddr >= 0x20000 && vaddr < 0x21000) return (int) (0x3000 + vaddr - 0x20000);
        throw new IllegalArgumentException();
    }

    // ---- manifest delta encoder (tests only; the kit has its own deterministic encoder) ----
    static byte[] delta(byte[] from, byte[] to) {
        int prefix = 0; while (prefix < from.length && prefix < to.length && from[prefix] == to[prefix]) prefix++;
        int suffix = 0; while (suffix < from.length - prefix && suffix < to.length - prefix && from[from.length - 1 - suffix] == to[to.length - 1 - suffix]) suffix++;
        ByteArrayOutputStream ops = new ByteArrayOutputStream(); int count = 0;
        ByteBuffer t = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN);
        if (prefix > 0) { t.clear(); t.put((byte) 1).putInt(0).putInt(prefix); ops.write(t.array(), 0, 9); count++; }
        int mid = to.length - prefix - suffix;
        if (mid > 0) { t.clear(); t.put((byte) 2).putInt(mid); ops.write(t.array(), 0, 5); ops.write(to, prefix, mid); count++; }
        if (suffix > 0) { t.clear(); t.put((byte) 1).putInt(from.length - suffix).putInt(suffix); ops.write(t.array(), 0, 9); count++; }
        ByteBuffer h = ByteBuffer.allocate(84).order(ByteOrder.LITTLE_ENDIAN);
        h.put("VRMD".getBytes()).put((byte) 1).put(new byte[3]).putInt(from.length).putInt(to.length)
         .put(GameContent.sha256().digest(from)).put(GameContent.sha256().digest(to)).putInt(count);
        return concat(h.array(), ops.toByteArray());
    }

    // ---- keys ----
    static final class TestKey { final PrivateKey key; final List<X509Certificate> chain; final String sha;
        TestKey(PrivateKey key, List<X509Certificate> chain) throws IOException { this.key = key; this.chain = chain; this.sha = ApkSigning.certSha256(chain.get(0)); } }
    /** A throwaway RSA test key made with the JDK keytool under {@code work}. Test-only password, never a real secret. */
    static TestKey testKey(File work, String alias) throws Exception {
        File ks = new File(work, "build-test-" + alias + ".p12");
        String pass = "test-only-" + alias;
        if (!ks.isFile()) {
            work.mkdirs();
            String keytool = new File(System.getProperty("java.home"), "bin/keytool" + (File.pathSeparatorChar == ';' ? ".exe" : "")).getPath();
            Process p = new ProcessBuilder(keytool, "-genkeypair", "-keystore", ks.getPath(), "-storetype", "PKCS12", "-storepass", pass,
                    "-alias", alias, "-keyalg", "RSA", "-keysize", "2048", "-validity", "3650", "-dname", "CN=VR Mods Hub build test " + alias)
                    .redirectErrorStream(true).start();
            byte[] out = p.getInputStream().readAllBytes();
            if (p.waitFor() != 0) throw new IOException("keytool failed: " + new String(out));
        }
        return loadKey(ks, alias, pass.toCharArray());
    }
    static TestKey loadKey(File ks, String alias, char[] pass) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = new FileInputStream(ks)) { store.load(in, pass); }
        if (alias == null) alias = store.aliases().nextElement();
        PrivateKey key = (PrivateKey) store.getKey(alias, pass);
        List<X509Certificate> chain = new ArrayList<>();
        for (Certificate c : store.getCertificateChain(alias)) chain.add((X509Certificate) c);
        return new TestKey(key, chain);
    }

    static void deleteTree(File f) throws IOException {
        if (!f.exists()) return;
        if (f.isDirectory()) for (File c : Objects.requireNonNull(f.listFiles())) deleteTree(c);
        Files.delete(f.toPath());
    }
    static File fresh(File parent, String name) throws IOException { File d = new File(parent, name); deleteTree(d); d.mkdirs(); return d; }
}
