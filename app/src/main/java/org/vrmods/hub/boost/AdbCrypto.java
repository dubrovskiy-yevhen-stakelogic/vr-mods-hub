package org.vrmods.hub.boost;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.Base64;
import javax.crypto.Cipher;

/** ADB's documented RSA key encoding; no third-party source is incorporated. */
final class AdbCrypto {
    private static final byte[] SHA1_DIGEST_INFO = {
        0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02,
        0x1a, 0x05, 0x00, 0x04, 0x14
    };

    private AdbCrypto() { }

    static KeyPair loadOrCreate(File directory) throws IOException, GeneralSecurityException {
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new IOException("Cannot create private ADB key directory");
        }
        File key = new File(directory, "adb-rsa.pk8");
        if (key.isFile()) {
            if (key.length() > 8192) throw new IOException("Invalid ADB key length");
            KeyFactory factory = KeyFactory.getInstance("RSA");
            RSAPrivateCrtKey privateKey = (RSAPrivateCrtKey) factory.generatePrivate(
                new PKCS8EncodedKeySpec(Files.readAllBytes(key.toPath())));
            if (privateKey.getModulus().bitLength() != 2048) {
                throw new IOException("ADB key must be RSA-2048");
            }
            return new KeyPair(factory.generatePublic(new RSAPublicKeySpec(
                privateKey.getModulus(), privateKey.getPublicExponent())), privateKey);
        }
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        File pending = new File(directory, "adb-rsa.pk8.pending");
        try (FileOutputStream stream = new FileOutputStream(pending)) {
            stream.write(pair.getPrivate().getEncoded());
            stream.getFD().sync();
        }
        Files.move(pending.toPath(), key.toPath(), StandardCopyOption.ATOMIC_MOVE);
        return pair;
    }

    static byte[] signToken(KeyPair pair, byte[] token) throws GeneralSecurityException {
        if (token.length != 20) throw new GeneralSecurityException("Invalid ADB auth token");
        byte[] digest = new byte[SHA1_DIGEST_INFO.length + token.length];
        System.arraycopy(SHA1_DIGEST_INFO, 0, digest, 0, SHA1_DIGEST_INFO.length);
        System.arraycopy(token, 0, digest, SHA1_DIGEST_INFO.length, token.length);
        // The token is already a SHA-1 digest: SHA1withRSA would hash it a second time.
        Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        cipher.init(Cipher.ENCRYPT_MODE, pair.getPrivate());
        return cipher.doFinal(digest);
    }

    static byte[] publicKey(KeyPair pair) {
        RSAPublicKey key = (RSAPublicKey) pair.getPublic();
        BigInteger modulus = key.getModulus();
        BigInteger radix = BigInteger.ONE.shiftLeft(32);
        ByteBuffer blob = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN);
        blob.putInt(64);
        blob.putInt(radix.subtract(modulus.mod(radix).modInverse(radix)).intValue());
        blob.put(littleEndian(modulus, 256));
        blob.put(littleEndian(BigInteger.ONE.shiftLeft(4096).mod(modulus), 256));
        blob.putInt(key.getPublicExponent().intValue());
        String encoded = Base64.getEncoder().encodeToString(blob.array()) + " vr-mods-hub@quest\0";
        return encoded.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] littleEndian(BigInteger number, int length) {
        byte[] big = number.toByteArray();
        byte[] little = new byte[length];
        for (int index = 0; index < length && index < big.length; index++) {
            little[index] = big[big.length - index - 1];
        }
        return little;
    }
}
