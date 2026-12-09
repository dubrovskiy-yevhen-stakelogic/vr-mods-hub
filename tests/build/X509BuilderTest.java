import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Arrays;
import java.util.Date;
import javax.security.auth.x500.X500Principal;
import org.vrmods.hub.build.X509Builder;

/** Host tests for the pure-Java X.509 encoder. Keys are generated in memory only. */
public final class X509BuilderTest {
    private static int checks;
    private interface Attempt { void run() throws Exception; }
    private static void check(boolean result, String message) { if (!result) throw new AssertionError(message); checks++; }
    private static void reject(Attempt action, String message) {
        try { action.run(); } catch (Exception expected) { checks++; return; }
        throw new AssertionError(message);
    }
    private static KeyPair pair(String algorithm, int size) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance(algorithm);
        generator.initialize(size);
        return generator.generateKeyPair();
    }
    /** Verbatim copy of the AdbTls encoder before the X509Builder refactor (the regression reference). */
    private static byte[] legacyAdbCertificate(KeyPair pair) throws Exception {
        byte[] algorithm = new byte[]{0x30,0x0d,0x06,0x09,0x2a,(byte)0x86,0x48,(byte)0x86,(byte)0xf7,0x0d,0x01,0x01,0x0b,0x05,0x00};
        byte[] name = new X500Principal("CN=VR Mods Hub ADB").getEncoded();
        byte[] tbs = der(0x30, join(der(0xa0, der(2, new byte[]{2})), der(2, new byte[]{1}), algorithm,
            name, der(0x30, join(der(0x18, "20200101000000Z".getBytes(StandardCharsets.US_ASCII)),
            der(0x18, "20991231235959Z".getBytes(StandardCharsets.US_ASCII)))), name, pair.getPublic().getEncoded()));
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(pair.getPrivate());
        signature.update(tbs);
        return der(0x30, join(tbs, algorithm, der(3, join(new byte[]{0}, signature.sign()))));
    }
    private static byte[] join(byte[]... items) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] item : items) out.write(item, 0, item.length);
        return out.toByteArray();
    }
    private static byte[] der(int tag, byte[] value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        if (value.length < 128) out.write(value.length);
        else if (value.length < 256) { out.write(0x81); out.write(value.length); }
        else { out.write(0x82); out.write(value.length >> 8); out.write(value.length); }
        out.write(value, 0, value.length);
        return out.toByteArray();
    }
    /** Tag bytes of the two Validity times, found by walking the TBS structure. */
    private static int[] validityTags(byte[] certificate) {
        int[] position = {0};
        enter(certificate, position);            // Certificate SEQUENCE
        enter(certificate, position);            // TBSCertificate SEQUENCE
        skip(certificate, position);             // [0] version
        skip(certificate, position);             // serial
        skip(certificate, position);             // signature algorithm
        skip(certificate, position);             // issuer
        enter(certificate, position);            // Validity SEQUENCE
        int first = certificate[position[0]] & 255; skip(certificate, position);
        int second = certificate[position[0]] & 255;
        return new int[]{first, second};
    }
    private static int length(byte[] data, int[] position) {
        int first = data[position[0]++] & 255;
        if (first < 128) return first;
        int value = 0;
        for (int i = 0; i < (first & 127); i++) value = (value << 8) | (data[position[0]++] & 255);
        return value;
    }
    private static void enter(byte[] data, int[] position) { position[0]++; length(data, position); }
    private static void skip(byte[] data, int[] position) { position[0]++; int n = length(data, position); position[0] += n; }

    public static void main(String[] args) throws Exception {
        KeyPair rsa2048 = pair("RSA", 2048);
        Instant adbFrom = Instant.parse("2020-01-01T00:00:00Z"), adbUntil = Instant.parse("2099-12-31T23:59:59Z");
        X509Certificate adb = X509Builder.selfSigned(rsa2048).subject("CN=VR Mods Hub ADB").serial(BigInteger.ONE)
            .validity(adbFrom, adbUntil).generalizedTimeOnly(true).build();
        check(Arrays.equals(adb.getEncoded(), legacyAdbCertificate(rsa2048)), "ADB certificate byte-identical to the pre-refactor encoder");
        check(adb.getNotBefore().equals(Date.from(adbFrom)) && adb.getNotAfter().equals(Date.from(adbUntil)), "ADB validity");
        check("SHA256withRSA".equalsIgnoreCase(adb.getSigAlgName()) && adb.getVersion() == 3, "ADB algorithm and version");

        KeyPair rsa3072 = pair("RSA", 3072);
        Instant from = Instant.parse("2026-11-17T10:20:30.999Z");
        X509Certificate hub = X509Builder.selfSigned(rsa3072).subject("CN=VR Mods Hub personal key").validityYears(from, 30).build();
        hub.verify(rsa3072.getPublic());
        check(((RSAPublicKey) hub.getPublicKey()).getModulus().bitLength() == 3072, "RSA-3072 public key");
        check(hub.getSubjectX500Principal().equals(new X500Principal("CN=VR Mods Hub personal key")), "subject");
        check(hub.getIssuerX500Principal().equals(hub.getSubjectX500Principal()), "self-signed issuer");
        check(hub.getNotBefore().equals(Date.from(Instant.parse("2026-11-17T10:20:30Z"))), "notBefore truncated to seconds");
        check(hub.getNotAfter().equals(Date.from(Instant.parse("2056-11-17T10:20:30Z"))), "30 calendar years");
        int[] tags = validityTags(hub.getEncoded());
        check(tags[0] == 0x17 && tags[1] == 0x18, "RFC 5280: UTCTime before 2050, GeneralizedTime from 2050");
        int[] adbTags = validityTags(adb.getEncoded());
        check(adbTags[0] == 0x18 && adbTags[1] == 0x18, "legacy switch keeps GeneralizedTime");
        check(hub.getSerialNumber().signum() > 0 && hub.getSerialNumber().bitLength() == 63, "random positive 63-bit serial");
        X509Certificate other = X509Builder.selfSigned(rsa3072).subject("CN=VR Mods Hub personal key").validityYears(from, 30).build();
        check(!other.getSerialNumber().equals(hub.getSerialNumber()), "serials differ between certificates");
        check(hub.getVersion() == 3 && hub.getExtensionValue("2.5.29.19") == null, "v3 without extensions");
        X509Certificate reparsed = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(hub.getEncoded()));
        check(Arrays.equals(reparsed.getEncoded(), hub.getEncoded()), "JCA re-parse round trip");

        X509Certificate utcEdge = X509Builder.selfSigned(rsa2048).validity(Instant.parse("1950-01-01T00:00:00Z"), Instant.parse("2049-12-31T23:59:59Z")).build();
        int[] edge = validityTags(utcEdge.getEncoded());
        check(edge[0] == 0x17 && edge[1] == 0x17, "UTCTime boundaries 1950 and 2049");
        check(utcEdge.getNotAfter().equals(Date.from(Instant.parse("2049-12-31T23:59:59Z"))), "2049 decodes as 2049");
        X509Certificate past = X509Builder.selfSigned(rsa2048).validity(Instant.parse("1949-12-31T23:59:59Z"), Instant.parse("2050-01-01T00:00:00Z")).build();
        int[] pastTags = validityTags(past.getEncoded());
        check(pastTags[0] == 0x18 && pastTags[1] == 0x18, "GeneralizedTime outside 1950..2049");

        KeyPair rsa4096 = pair("RSA", 4096);
        X509Certificate big = X509Builder.selfSigned(rsa4096).subject("CN=Big, O=VR Mods Hub, C=US").validityYears(from, 1).build();
        big.verify(rsa4096.getPublic());
        check(big.getEncoded().length > 1000, "multi-byte DER lengths");

        KeyPair ec = pair("EC", 256);
        X509Certificate ecCert = X509Builder.selfSigned(ec).subject("CN=EC fixture").serial(BigInteger.valueOf(255)).validityYears(from, 2).build();
        ecCert.verify(ec.getPublic());
        check("SHA256withECDSA".equalsIgnoreCase(ecCert.getSigAlgName()), "EC signature algorithm");
        check(ecCert.getSerialNumber().equals(BigInteger.valueOf(255)), "serial with high bit gets a leading zero");

        KeyPair dsa = pair("DSA", 2048);
        reject(() -> X509Builder.selfSigned(dsa).validityYears(from, 1).build(), "DSA key accepted");
        reject(() -> X509Builder.selfSigned(rsa2048).serial(BigInteger.ZERO), "zero serial accepted");
        reject(() -> X509Builder.selfSigned(rsa2048).serial(BigInteger.ONE.shiftLeft(160)), "serial over 20 bytes accepted");
        reject(() -> X509Builder.selfSigned(rsa2048).validity(from, from), "empty validity accepted");
        reject(() -> X509Builder.selfSigned(rsa2048).validityYears(from, 0), "zero years accepted");
        reject(() -> X509Builder.selfSigned(rsa2048).build(), "missing validity accepted");
        reject(() -> X509Builder.selfSigned(null), "null key pair accepted");
        reject(() -> X509Builder.selfSigned(new KeyPair(rsa2048.getPublic(), rsa3072.getPrivate())).validityYears(from, 1).build(), "mismatched key pair accepted");

        String fingerprint = hex(MessageDigest.getInstance("SHA-256").digest(hub.getEncoded()));
        check(fingerprint.length() == 64, "fingerprint");
        System.out.println("PASS " + checks + " X509Builder host checks");
    }
    private static String hex(byte[] data) {
        StringBuilder s = new StringBuilder();
        for (byte b : data) s.append(String.format("%02x", b & 255));
        return s.toString();
    }
}
