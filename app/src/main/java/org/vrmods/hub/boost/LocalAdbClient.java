package org.vrmods.hub.boost;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;

/** Single-threaded, bounded legacy/TLS ADB transport. Only connects to this device. */
final class LocalAdbClient implements Closeable {
    static final int CNXN = 0x4e584e43;
    static final int AUTH = 0x48545541;
    static final int OPEN = 0x4e45504f;
    static final int OKAY = 0x59414b4f;
    static final int WRTE = 0x45545257;
    static final int CLSE = 0x45534c43;
    static final int STLS = 0x534c5453;
    private static final int MAX_PACKET = 1024 * 1024;
    private static final int MAX_OUTPUT = 64 * 1024;
    private Socket socket;
    private DataInputStream input;
    private OutputStream output;
    private int nextLocalId = 1;
    private boolean skipChecksum;

    void connect(KeyPair key) throws IOException, GeneralSecurityException {
        try { connect(key, 5555, false); }
        catch (IOException | GeneralSecurityException exception) { throw exception; }
        catch (Exception exception) { throw new IOException("ADB connection failed", exception); }
    }

    void connectTls(KeyPair key, int port) throws Exception {
        AdbPairingClient.validatePort(port);
        connect(key, port, true);
    }

    private void connect(KeyPair key, int port, boolean requireTls) throws Exception {
        close();
        skipChecksum = requireTls;
        socket = new Socket();
        try {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 3000);
            socket.setTcpNoDelay(true);
            input = new DataInputStream(socket.getInputStream());
            output = socket.getOutputStream();
            write(CNXN, requireTls ? 0x01000001 : 0x01000000, 4096, utf8("host::\0"));
            // Quest can require waking the headset and locating a system trust
            // panel. Keep the first legacy authorization connection alive long
            // enough for that ordinary interaction; TLS has no trust popup.
            long deadline = System.nanoTime() + (requireTls ? 30_000_000_000L : 120_000_000_000L);
            boolean signed = false;
            boolean publicKeySent = false;
            boolean tlsEstablished = false;
            for (int packets = 0; packets < 6; packets++) {
                Packet packet = read(deadline);
                if (requireTls && !tlsEstablished) {
                    if (packet.command != STLS) throw new IOException("The port is not a wireless TLS connection port");
                    write(STLS, 0x01000000, 0, new byte[0]);
                    socket = AdbTls.wrap(socket, port, key);
                    input = new DataInputStream(socket.getInputStream());
                    output = socket.getOutputStream();
                    tlsEstablished = true;
                    continue;
                }
                if (packet.command == CNXN) return;
                if (requireTls) throw new IOException("Wireless ADB authorization failed; pair this app again");
                if (packet.command != AUTH || packet.arg0 != 1 || packet.payload.length != 20) {
                    throw new IOException("Unexpected ADB authentication response");
                }
                if (!signed) {
                    write(AUTH, 2, 0, AdbCrypto.signToken(key, packet.payload));
                    signed = true;
                } else if (!publicKeySent) {
                    write(AUTH, 3, 0, AdbCrypto.publicKey(key));
                    publicKeySent = true;
                } else {
                    throw new IOException("ADB authorization was not accepted on the headset");
                }
            }
            throw new IOException("ADB authentication did not complete");
        } catch (Exception exception) {
            close();
            throw exception;
        }
    }

    boolean isConnected() { return socket != null && !socket.isClosed(); }

    String shell(String command) throws IOException {
        if (!isConnected()) throw new IOException("ADB is not connected");
        byte[] service = utf8("shell:" + command + "\0");
        if (service.length > 4096) throw new IOException("ADB command is too long");
        int localId = nextLocalId++;
        int remoteId = 0;
        boolean opened = false;
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        long deadline = System.nanoTime() + 10_000_000_000L;
        try {
            write(OPEN, localId, 0, service);
            for (int packets = 0; packets < 1024; packets++) {
                Packet packet = read(deadline);
                // Ignore only the close acknowledgement from a previous stream.
                if (packet.command == CLSE && packet.arg1 < localId) continue;
                if (packet.arg1 != localId) throw new IOException("Unexpected ADB stream");
                if (packet.command == OKAY && !opened) {
                    remoteId = packet.arg0;
                    if (remoteId == 0) throw new IOException("Invalid ADB stream identifier");
                    opened = true;
                } else if (packet.command == WRTE && opened && packet.arg0 == remoteId) {
                    if (result.size() + packet.payload.length > MAX_OUTPUT) {
                        throw new IOException("ADB response exceeds size limit");
                    }
                    result.write(packet.payload);
                    write(OKAY, localId, remoteId, new byte[0]);
                } else if (packet.command == CLSE) {
                    if (!opened) throw new IOException("ADB shell was rejected");
                    if (packet.arg0 != remoteId && packet.arg0 != 0) {
                        throw new IOException("Unexpected ADB close response");
                    }
                    write(CLSE, localId, remoteId, new byte[0]);
                    return new String(result.toByteArray(), StandardCharsets.UTF_8).replace("\r", "");
                } else {
                    throw new IOException("Unexpected ADB shell response");
                }
            }
            throw new IOException("ADB response exceeded packet limit");
        } catch (IOException exception) {
            close();
            throw exception;
        }
    }

    private Packet read(long deadline) throws IOException {
        byte[] header = new byte[24];
        readFully(header, deadline);
        ByteBuffer buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        int command = buffer.getInt();
        int arg0 = buffer.getInt();
        int arg1 = buffer.getInt();
        int length = buffer.getInt();
        int checksum = buffer.getInt();
        int magic = buffer.getInt();
        if (magic != (command ^ 0xffffffff) || length < 0 || length > MAX_PACKET) {
            throw new IOException("Invalid ADB packet header");
        }
        byte[] payload = new byte[length];
        readFully(payload, deadline);
        if (!skipChecksum && checksum(payload) != checksum) throw new IOException("Invalid ADB packet checksum");
        return new Packet(command, arg0, arg1, payload);
    }

    private void readFully(byte[] destination, long deadline) throws IOException {
        int offset = 0;
        while (offset < destination.length) {
            long millis = (deadline - System.nanoTime()) / 1_000_000L;
            if (millis <= 0) throw new java.net.SocketTimeoutException("ADB timed out");
            socket.setSoTimeout((int) Math.max(1, Math.min(millis, 120_000)));
            int read = input.read(destination, offset, destination.length - offset);
            if (read < 0) throw new EOFException("ADB connection closed");
            offset += read;
        }
    }

    private void write(int command, int arg0, int arg1, byte[] payload) throws IOException {
        ByteBuffer header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
        header.putInt(command).putInt(arg0).putInt(arg1).putInt(payload.length)
            .putInt(checksum(payload)).putInt(command ^ 0xffffffff);
        output.write(header.array());
        output.write(payload);
        output.flush();
    }

    private static int checksum(byte[] payload) {
        int checksum = 0;
        for (byte value : payload) checksum += value & 0xff;
        return checksum;
    }

    private static byte[] utf8(String value) { return value.getBytes(StandardCharsets.UTF_8); }

    @Override public void close() {
        if (socket != null) {
            try { socket.close(); } catch (IOException ignored) { }
        }
        socket = null;
        input = null;
        output = null;
    }

    private static final class Packet {
        final int command;
        final int arg0;
        final int arg1;
        final byte[] payload;
        Packet(int command, int arg0, int arg1, byte[] payload) {
            this.command = command;
            this.arg0 = arg0;
            this.arg1 = arg1;
            this.payload = payload;
        }
    }
}
