package org.vrmods.hub.boost;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.util.Arrays;
import javax.net.ssl.SSLSocket;
import org.conscrypt.Conscrypt;

/** Bounded localhost-only implementation of the Android wireless pairing protocol. */
final class AdbPairingClient {
    private AdbPairingClient() { }

    static void pair(int port, String code, KeyPair key) throws Exception {
        validatePort(port);
        if (code == null || !code.matches("[0-9]{6}")) throw new IllegalArgumentException("Enter the six-digit pairing code");
        byte[] secret = null;
        try (Socket transport = new Socket()) {
            transport.connect(new InetSocketAddress("127.0.0.1", port), 3000);
            transport.setTcpNoDelay(true);
            try (SSLSocket tls = AdbTls.wrap(transport, port, key)) {
                byte[] exporter = Conscrypt.exportKeyingMaterial(tls, "adb-label\0", null, 64);
                if (exporter == null || exporter.length != 64) throw new IOException("TLS key export failed");
                byte[] digits = code.getBytes(StandardCharsets.US_ASCII);
                secret = Arrays.copyOf(digits, digits.length + exporter.length);
                System.arraycopy(exporter, 0, secret, digits.length, exporter.length);
                Arrays.fill(digits, (byte) 0);
                Arrays.fill(exporter, (byte) 0);
                try (PairingContext pairing = new PairingContext(secret)) {
                    Arrays.fill(secret, (byte) 0);
                    DataInputStream input = new DataInputStream(tls.getInputStream());
                    DataOutputStream output = new DataOutputStream(tls.getOutputStream());
                    long deadline = System.nanoTime() + 20_000_000_000L;
                    write(output, 0, pairing.message());
                    if (!pairing.initialize(read(tls, input, 0, deadline))) throw new IOException("Invalid pairing response");
                    byte[] peerInfo = new byte[8192];
                    byte[] publicKey = AdbCrypto.publicKey(key);
                    System.arraycopy(publicKey, 0, peerInfo, 1, publicKey.length);
                    write(output, 1, pairing.encrypt(peerInfo));
                    byte[] peer = pairing.decrypt(read(tls, input, 1, deadline));
                    if (peer == null || peer.length != 8192) throw new IOException("Pairing code was rejected or expired");
                    Arrays.fill(peer, (byte) 0);
                }
            }
        } finally { if (secret != null) Arrays.fill(secret, (byte) 0); }
    }

    static void validatePort(int port) {
        if (port < 1024 || port > 65535) throw new IllegalArgumentException("Enter a valid wireless debugging port (1024–65535)");
    }
    private static void write(DataOutputStream output, int type, byte[] payload) throws IOException {
        if (payload == null || payload.length == 0 || payload.length > 16384) throw new IOException("Pairing encryption failed");
        output.writeByte(1); output.writeByte(type); output.writeInt(payload.length); output.write(payload); output.flush();
    }
    private static byte[] read(Socket socket, DataInputStream input, int type, long deadline) throws IOException {
        byte[] header = new byte[6];
        readFully(socket, input, header, deadline);
        int length = java.nio.ByteBuffer.wrap(header, 2, 4).getInt();
        if (header[0] != 1 || header[1] != type || length <= 0 || length > 16384) throw new IOException("Invalid pairing packet");
        byte[] payload = new byte[length];
        readFully(socket, input, payload, deadline);
        return payload;
    }
    private static void readFully(Socket socket, DataInputStream input, byte[] data, long deadline) throws IOException {
        int offset = 0;
        while (offset < data.length) {
            long left = (deadline - System.nanoTime()) / 1_000_000L;
            if (left <= 0) throw new java.net.SocketTimeoutException("Pairing timed out");
            socket.setSoTimeout((int) Math.max(1, Math.min(left, 15000)));
            int count = input.read(data, offset, data.length - offset);
            if (count < 0) throw new IOException("Pairing connection closed");
            offset += count;
        }
    }
}
