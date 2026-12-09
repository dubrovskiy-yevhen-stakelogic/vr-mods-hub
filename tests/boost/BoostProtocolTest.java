package org.vrmods.hub.boost;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import javax.crypto.Cipher;

/** Host protocol tests use a fake loopback daemon; they never connect to a headset. */
public final class BoostProtocolTest {
    private static int passed;

    public static void main(String[] args) throws Exception {
        File directory = new File(args.length > 0 ? args[0] : "work/boost-test-keys");
        KeyPair pair = AdbCrypto.loadOrCreate(directory);
        KeyPair reloaded = AdbCrypto.loadOrCreate(directory);
        check(Arrays.equals(pair.getPrivate().getEncoded(), reloaded.getPrivate().getEncoded()), "persisted key");
        byte[] token = new byte[20];
        for (int i = 0; i < token.length; i++) token[i] = (byte) (i + 1);
        Cipher decrypt = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        decrypt.init(Cipher.DECRYPT_MODE, pair.getPublic());
        byte[] signed = decrypt.doFinal(AdbCrypto.signToken(pair, token));
        check(signed.length == 35 && Arrays.equals(token, Arrays.copyOfRange(signed, 15, 35)), "token is signed without rehashing");
        byte[] ascii = AdbCrypto.publicKey(pair);
        String publicString = new String(ascii, StandardCharsets.UTF_8);
        check(ascii[ascii.length - 1] == 0, "NUL-terminated public key");
        byte[] blob = Base64.getDecoder().decode(publicString.substring(0, publicString.indexOf(' ')));
        ByteBuffer encoded = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN);
        check(blob.length == 524 && encoded.getInt() == 64, "ADB RSA key size");
        long n0inv = Integer.toUnsignedLong(encoded.getInt());
        byte[] modulusBytes = new byte[256];
        byte[] rrBytes = new byte[256];
        encoded.get(modulusBytes).get(rrBytes);
        BigInteger modulus = littleBigInteger(modulusBytes);
        check(modulus.equals(((RSAPublicKey) pair.getPublic()).getModulus()), "modulus encoding");
        BigInteger radix = BigInteger.ONE.shiftLeft(32);
        check(modulus.multiply(BigInteger.valueOf(n0inv)).mod(radix).equals(radix.subtract(BigInteger.ONE)), "Montgomery inverse");
        check(littleBigInteger(rrBytes).equals(BigInteger.ONE.shiftLeft(4096).mod(modulus)), "Montgomery square");
        check(encoded.getInt() == 65537, "public exponent");
        boolean invalidToken = false;
        try { AdbCrypto.signToken(pair, new byte[19]); } catch (Exception expected) { invalidToken = true; }
        check(invalidToken, "reject invalid token");
        java.security.cert.X509Certificate certificate = AdbTls.certificate(pair);
        certificate.verify(pair.getPublic());
        certificate.checkValidity();
        check(Arrays.equals(certificate.getPublicKey().getEncoded(), pair.getPublic().getEncoded()), "TLS certificate uses persisted ADB identity");
        check("SHA256withRSA".equalsIgnoreCase(certificate.getSigAlgName()), "TLS certificate standard SHA256 signature");
        boolean invalidPort = false;
        try { AdbPairingClient.validatePort(80); } catch (IllegalArgumentException expected) { invalidPort = true; }
        check(invalidPort, "reject non-debugging port");

        withServer(socket -> {
            Wire wire = new Wire(socket);
            wire.read();
            wire.send(LocalAdbClient.AUTH, 1, 0, token);
        }, client -> {
            boolean rejected = false;
            try { client.connectTls(pair, 5555); } catch (IOException expected) { rejected = true; }
            check(rejected && !client.isConnected(), "TLS connection never downgrades to legacy authentication");
        });

        withServer(socket -> {
            Wire wire = new Wire(socket);
            check(wire.read().command == LocalAdbClient.CNXN, "client connection packet");
            wire.send(LocalAdbClient.AUTH, 1, 0, token);
            Packet signature = wire.read();
            check(signature.command == LocalAdbClient.AUTH && signature.arg0 == 2, "signature auth packet");
            check(Arrays.equals(signature.payload, AdbCrypto.signToken(pair, token)), "signed auth response");
            wire.send(LocalAdbClient.AUTH, 1, 0, token);
            Packet publicKey = wire.read();
            check(publicKey.command == LocalAdbClient.AUTH && publicKey.arg0 == 3
                && Arrays.equals(publicKey.payload, AdbCrypto.publicKey(pair)), "public key auth packet");
            wire.send(LocalAdbClient.CNXN, 0x01000000, 4096, bytes("device::\0"));
            Packet open = wire.read();
            check(open.command == LocalAdbClient.OPEN && new String(open.payload, StandardCharsets.UTF_8).equals("shell:id -u\0"), "shell service");
            wire.send(LocalAdbClient.OKAY, 71, open.arg0, new byte[0]);
            wire.send(LocalAdbClient.WRTE, 71, open.arg0, bytes("20"));
            check(wire.read().command == LocalAdbClient.OKAY, "first write ack");
            wire.send(LocalAdbClient.WRTE, 71, open.arg0, bytes("00\r\n"));
            check(wire.read().command == LocalAdbClient.OKAY, "second write ack");
            wire.send(LocalAdbClient.CLSE, 71, open.arg0, new byte[0]);
            check(wire.read().command == LocalAdbClient.CLSE, "close ack");
        }, client -> {
            client.connect(pair);
            check("2000\n".equals(client.shell("id -u")), "assembled shell output");
        });

        withServer(socket -> {
            Wire wire = new Wire(socket);
            wire.read();
            for (int i = 0; i < 2; i++) {
                wire.send(LocalAdbClient.AUTH, 1, 0, token);
                wire.read();
            }
            wire.send(LocalAdbClient.AUTH, 1, 0, token);
        }, client -> {
            boolean rejected = false;
            try { client.connect(pair); } catch (IOException expected) { rejected = true; }
            check(rejected && !client.isConnected(), "failed authorization closes transport");
        });

        withServer(socket -> {
            Wire wire = new Wire(socket);
            wire.read();
            wire.send(LocalAdbClient.CNXN, 0x01000000, 4096, bytes("device::\0"));
            Packet open = wire.read();
            wire.send(LocalAdbClient.OKAY, 72, open.arg0, new byte[0]);
            byte[] payload = bytes("corrupt");
            byte[] header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(LocalAdbClient.WRTE).putInt(72).putInt(open.arg0).putInt(payload.length)
                .putInt(0).putInt(LocalAdbClient.WRTE ^ 0xffffffff).array();
            socket.getOutputStream().write(header);
            socket.getOutputStream().write(payload);
            socket.getOutputStream().flush();
        }, client -> {
            client.connect(pair);
            boolean rejected = false;
            try { client.shell("id -u"); } catch (IOException expected) { rejected = true; }
            check(rejected && !client.isConnected(), "bad packet checksum closes transport");
        });

        withServer(socket -> {
            Wire wire = new Wire(socket);
            wire.read();
            wire.send(LocalAdbClient.CNXN, 0x01000000, 4096, bytes("device::\0"));
            Packet open = wire.read();
            wire.send(LocalAdbClient.OKAY, 73, open.arg0, new byte[0]);
            wire.send(LocalAdbClient.WRTE, 73, open.arg0, new byte[65537]);
        }, client -> {
            client.connect(pair);
            boolean rejected = false;
            try { client.shell("id -u"); } catch (IOException expected) { rejected = true; }
            check(rejected && !client.isConnected(), "oversized shell output closes transport");
        });

        withServer(socket -> {
            Wire wire = new Wire(socket);
            wire.read();
            byte[] header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(LocalAdbClient.CNXN).putInt(0x01000000).putInt(4096).putInt(1024 * 1024 + 1)
                .putInt(0).putInt(LocalAdbClient.CNXN ^ 0xffffffff).array();
            socket.getOutputStream().write(header);
            socket.getOutputStream().flush();
        }, client -> {
            boolean rejected = false;
            try { client.connect(pair); } catch (IOException expected) { rejected = true; }
            check(rejected && !client.isConnected(), "oversized protocol packet rejected before allocation");
        });
        System.out.println("PASS: " + passed + " boost crypto and ADB protocol checks; fake loopback daemon only.");
    }

    private static void withServer(ServerWork serverWork, ClientWork clientWork) throws Exception {
        // Fail BEFORE connecting if 5555 belongs to a real process. Never interact
        // with a pre-existing daemon, emulator, or headset forwarded port.
        try (ServerSocket server = new ServerSocket(5555, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(5000);
            FutureTask<Void> task = new FutureTask<>(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(5000);
                    serverWork.run(socket);
                }
                return null;
            });
            Thread thread = new Thread(task, "fake-adb-test");
            thread.setDaemon(true);
            thread.start();
            try (LocalAdbClient client = new LocalAdbClient()) { clientWork.run(client); }
            task.get(10, TimeUnit.SECONDS);
        }
    }

    private static BigInteger littleBigInteger(byte[] bytes) {
        byte[] reversed = bytes.clone();
        for (int i = 0; i < bytes.length; i++) reversed[i] = bytes[bytes.length - 1 - i];
        return new BigInteger(1, reversed);
    }

    private static synchronized void check(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
        passed++;
    }

    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    private interface ServerWork { void run(Socket socket) throws Exception; }
    private interface ClientWork { void run(LocalAdbClient client) throws Exception; }

    private static final class Packet {
        int command;
        int arg0;
        byte[] payload;
    }
    private static final class Wire {
        final DataInputStream input;
        final OutputStream output;
        Wire(Socket socket) throws IOException {
            input = new DataInputStream(socket.getInputStream());
            output = socket.getOutputStream();
        }
        Packet read() throws IOException {
            byte[] header = new byte[24];
            input.readFully(header);
            ByteBuffer data = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
            Packet packet = new Packet();
            packet.command = data.getInt();
            packet.arg0 = data.getInt();
            data.getInt();
            int length = data.getInt();
            if (length < 0 || length > 65536) throw new IOException("bad test packet");
            packet.payload = new byte[length];
            input.readFully(packet.payload);
            return packet;
        }
        void send(int command, int arg0, int arg1, byte[] payload) throws IOException {
            int sum = 0;
            for (byte value : payload) sum += value & 0xff;
            output.write(ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(command).putInt(arg0).putInt(arg1).putInt(payload.length)
                .putInt(sum).putInt(command ^ 0xffffffff).array());
            output.write(payload);
            output.flush();
        }
    }
}
