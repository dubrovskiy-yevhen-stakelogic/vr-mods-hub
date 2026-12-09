package org.vrmods.hub.boost;

import android.content.Context;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.KeyPair;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;
import org.conscrypt.Conscrypt;

/** Physical Android runtime check. Uses a fake local TLS peer, never adbd/settings/properties. */
public final class BoostNativeSmoke {
    private static int checks;
    public static String run(Context context) throws Exception {
        checks = 0;
        ClassLoader loader = context.getClassLoader();
        Class<?> crypto = Class.forName("org.vrmods.hub.boost.AdbCrypto", true, loader);
        Method load = accessible(crypto, "loadOrCreate", File.class);
        File directory = new File(context.getCacheDir(), "boost-native-smoke");
        KeyPair key = (KeyPair) load.invoke(null, directory);
        KeyPair reloaded = (KeyPair) load.invoke(null, directory);
        check(Arrays.equals(key.getPrivate().getEncoded(), reloaded.getPrivate().getEncoded()), "private key persistence");
        Class<?> tlsClass = Class.forName("org.vrmods.hub.boost.AdbTls", true, loader);
        X509Certificate cert = (X509Certificate) accessible(tlsClass, "certificate", KeyPair.class).invoke(null, key);
        cert.verify(key.getPublic()); cert.checkValidity();
        check(Arrays.equals(cert.getPublicKey().getEncoded(), key.getPublic().getEncoded()), "self-signed certificate identity");
        check(Conscrypt.isAvailable(), "Conscrypt native library loads");

        Class<?> pairingClass = Class.forName("org.vrmods.hub.boost.PairingContext", true, loader);
        Constructor<?> constructor = pairingClass.getDeclaredConstructor(byte[].class);
        constructor.setAccessible(true);
        byte[] password = new byte[70];
        new java.security.SecureRandom().nextBytes(password);
        Object pairing = constructor.newInstance((Object) password);
        Arrays.fill(password, (byte) 0);
        try {
            byte[] msg = (byte[]) accessible(pairingClass, "message").invoke(pairing);
            check(msg != null && msg.length > 0 && msg.length <= 1024, "BoringSSL SPAKE2 message generation");
            boolean accepted = (Boolean) accessible(pairingClass, "initialize", byte[].class).invoke(pairing, (Object) new byte[0]);
            check(!accepted, "empty SPAKE2 peer rejected");
            byte[] encrypted = (byte[]) accessible(pairingClass, "encrypt", byte[].class).invoke(pairing, (Object) new byte[]{1});
            check(encrypted == null, "encryption rejected before authenticated key derivation");
        } finally { ((AutoCloseable) pairing).close(); }

        SSLContext serverContext = SSLContext.getInstance("TLSv1.3", Conscrypt.newProvider());
        serverContext.init(new KeyManager[]{new X509ExtendedKeyManager() {
            public String[] getClientAliases(String type, Principal[] issuers) { return new String[]{"smoke"}; }
            public String chooseClientAlias(String[] types, Principal[] issuers, Socket socket) { return "smoke"; }
            public String chooseEngineClientAlias(String[] types, Principal[] issuers, SSLEngine engine) { return "smoke"; }
            public String[] getServerAliases(String type, Principal[] issuers) { return "RSA".equals(type) ? new String[]{"smoke"} : null; }
            public String chooseServerAlias(String type, Principal[] issuers, Socket socket) { return "RSA".equals(type) ? "smoke" : null; }
            public X509Certificate[] getCertificateChain(String alias) { return new X509Certificate[]{cert}; }
            public PrivateKey getPrivateKey(String alias) { return key.getPrivate(); }
        }}, new TrustManager[]{new X509TrustManager() {
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            public void checkClientTrusted(X509Certificate[] chain, String type) throws java.security.cert.CertificateException {
                if (chain == null || chain.length != 1 || !Arrays.equals(chain[0].getPublicKey().getEncoded(), key.getPublic().getEncoded()))
                    throw new java.security.cert.CertificateException("Unexpected smoke client identity");
            }
            public void checkServerTrusted(X509Certificate[] chain, String type) { }
        }}, null);
        try (SSLServerSocket server = (SSLServerSocket) serverContext.getServerSocketFactory().createServerSocket()) {
            server.setEnabledProtocols(new String[]{"TLSv1.3"});
            server.setNeedClientAuth(true);
            server.setSoTimeout(12000);
            server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            FutureTask<byte[]> peer = new FutureTask<>(() -> {
                try (SSLSocket socket = (SSLSocket) server.accept()) {
                    socket.setSoTimeout(12000);
                    socket.startHandshake();
                    if (!"TLSv1.3".equals(socket.getSession().getProtocol())) throw new AssertionError("Server protocol downgrade");
                    if (socket.getSession().getPeerCertificates().length == 0) throw new AssertionError("Missing client certificate");
                    if (socket.getInputStream().read() != 73) throw new AssertionError("TLS payload mismatch");
                    socket.getOutputStream().write(74); socket.getOutputStream().flush();
                    return Conscrypt.exportKeyingMaterial(socket, "adb-label\0", null, 64);
                }
            });
            Thread thread = new Thread(peer, "boost-tls-smoke-peer"); thread.setDaemon(true); thread.start();
            try (Socket plain = new Socket()) {
                plain.connect(new InetSocketAddress("127.0.0.1", server.getLocalPort()), 3000);
                try (SSLSocket client = (SSLSocket) accessible(tlsClass, "wrap", Socket.class, int.class, KeyPair.class)
                        .invoke(null, plain, server.getLocalPort(), key)) {
                    check("TLSv1.3".equals(client.getSession().getProtocol()), "real TLS 1.3 mutual handshake");
                    client.getOutputStream().write(73); client.getOutputStream().flush();
                    check(client.getInputStream().read() == 74, "encrypted loopback payload roundtrip");
                    byte[] exported = Conscrypt.exportKeyingMaterial(client, "adb-label\0", null, 64);
                    byte[] remote = peer.get(15, TimeUnit.SECONDS);
                    check(exported != null && exported.length == 64 && Arrays.equals(exported, remote), "ADB TLS exporter matches both peers");
                    Arrays.fill(exported, (byte) 0); Arrays.fill(remote, (byte) 0);
                }
            } finally { peer.cancel(true); }
        }
        return checks + " checks passed: persisted RSA, X.509, native SPAKE2, TLS 1.3 mTLS, ADB exporter; no adbd or device-setting changes";
    }
    private static Method accessible(Class<?> type, String name, Class<?>... parameters) throws Exception {
        Method method = type.getDeclaredMethod(name, parameters); method.setAccessible(true); return method;
    }
    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label); checks++;
    }
}
