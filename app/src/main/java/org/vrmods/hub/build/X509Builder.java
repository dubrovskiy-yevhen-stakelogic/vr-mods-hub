package org.vrmods.hub.build;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import javax.security.auth.x500.X500Principal;

/**
 * Minimal DER encoder for self-signed X.509 v3 certificates without extensions.
 * Pure Java (no android.*): all cryptographic operations use JCA; this class only encodes.
 * Used by the boost ADB TLS identity and by the Hub personal signing key.
 */
public final class X509Builder {
    private static final byte[] SHA256_WITH_RSA = {0x30,0x0d,0x06,0x09,0x2a,(byte)0x86,0x48,(byte)0x86,(byte)0xf7,0x0d,0x01,0x01,0x0b,0x05,0x00};
    private static final byte[] SHA256_WITH_ECDSA = {0x30,0x0a,0x06,0x08,0x2a,(byte)0x86,0x48,(byte)0xce,0x3d,0x04,0x03,0x02};
    private static final Instant UTC_TIME_START = Instant.parse("1950-01-01T00:00:00Z");
    private static final Instant UTC_TIME_END = Instant.parse("2050-01-01T00:00:00Z");

    private final KeyPair pair;
    private String subject = "CN=VR Mods Hub";
    private BigInteger serial;
    private Instant notBefore, notAfter;
    private boolean generalizedTimeOnly;

    private X509Builder(KeyPair pair) { this.pair = pair; }

    /** A self-signed certificate for {@code pair}: issuer == subject, signed by the pair's own private key. */
    public static X509Builder selfSigned(KeyPair pair) {
        if (pair == null || pair.getPublic() == null || pair.getPrivate() == null) throw new IllegalArgumentException("key pair required");
        return new X509Builder(pair);
    }

    /** RFC 4514 distinguished name, for example {@code "CN=VR Mods Hub personal key"}. */
    public X509Builder subject(String distinguishedName) { subject = distinguishedName; return this; }

    /** Positive serial number. Default: a random 63-bit positive value. */
    public X509Builder serial(BigInteger value) {
        if (value == null || value.signum() <= 0 || value.bitLength() > 159) throw new IllegalArgumentException("serial must be positive and at most 20 bytes");
        serial = value; return this;
    }

    /** Validity period, truncated to whole seconds (UTC). */
    public X509Builder validity(Instant from, Instant until) {
        if (from == null || until == null || !until.isAfter(from)) throw new IllegalArgumentException("invalid validity");
        notBefore = from.truncatedTo(ChronoUnit.SECONDS); notAfter = until.truncatedTo(ChronoUnit.SECONDS); return this;
    }

    /** Validity from {@code from} for {@code years} calendar years. */
    public X509Builder validityYears(Instant from, int years) {
        if (years <= 0 || years > 100) throw new IllegalArgumentException("invalid validity");
        return validity(from, ZonedDateTime.ofInstant(from, ZoneOffset.UTC).plusYears(years).toInstant());
    }

    /**
     * Encode both validity times as GeneralizedTime. RFC 5280 asks for UTCTime before 2050; this switch exists only so
     * the boost ADB certificate stays byte-identical to the encoding used before X509Builder existed.
     */
    public X509Builder generalizedTimeOnly(boolean value) { generalizedTimeOnly = value; return this; }

    public X509Certificate build() throws GeneralSecurityException {
        if (notBefore == null) throw new IllegalStateException("validity required");
        String keyAlgorithm = pair.getPrivate().getAlgorithm();
        byte[] algorithm; String jcaName;
        if ("RSA".equals(keyAlgorithm)) { algorithm = SHA256_WITH_RSA; jcaName = "SHA256withRSA"; }
        else if ("EC".equals(keyAlgorithm)) { algorithm = SHA256_WITH_ECDSA; jcaName = "SHA256withECDSA"; }
        else throw new GeneralSecurityException("unsupported key algorithm " + keyAlgorithm);
        BigInteger number = serial != null ? serial : new BigInteger(63, new SecureRandom()).setBit(62);
        byte[] name = new X500Principal(subject).getEncoded();
        byte[] tbs = der(0x30, join(
            der(0xa0, der(0x02, new byte[]{2})),          // version v3
            der(0x02, number.toByteArray()),               // serialNumber (two's complement, minimal)
            algorithm,                                     // signature
            name,                                          // issuer
            der(0x30, join(time(notBefore), time(notAfter))),
            name,                                          // subject
            pair.getPublic().getEncoded()));               // subjectPublicKeyInfo
        Signature signature = Signature.getInstance(jcaName);
        signature.initSign(pair.getPrivate());
        signature.update(tbs);
        byte[] encoded = der(0x30, join(tbs, algorithm, der(0x03, join(new byte[]{0}, signature.sign()))));
        X509Certificate certificate = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(encoded));
        certificate.verify(pair.getPublic());
        return certificate;
    }

    private byte[] time(Instant value) {
        boolean utc = !generalizedTimeOnly && !value.isBefore(UTC_TIME_START) && value.isBefore(UTC_TIME_END);
        String text = DateTimeFormatter.ofPattern(utc ? "yyMMddHHmmss'Z'" : "yyyyMMddHHmmss'Z'", Locale.ROOT).withZone(ZoneOffset.UTC).format(value);
        return der(utc ? 0x17 : 0x18, text.getBytes(StandardCharsets.US_ASCII));
    }

    static byte[] join(byte[]... items) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] item : items) out.write(item, 0, item.length);
        return out.toByteArray();
    }

    /** DER TLV with definite length (short form below 128, long form otherwise). */
    static byte[] der(int tag, byte[] value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(value.length + 6);
        out.write(tag);
        int length = value.length;
        if (length < 128) out.write(length);
        else {
            int bytes = length > 0xffffff ? 4 : length > 0xffff ? 3 : length > 0xff ? 2 : 1;
            out.write(0x80 | bytes);
            for (int shift = (bytes - 1) * 8; shift >= 0; shift -= 8) out.write(length >>> shift);
        }
        out.write(value, 0, value.length);
        return out.toByteArray();
    }
}
