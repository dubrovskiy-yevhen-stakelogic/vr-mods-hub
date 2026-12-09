package org.vrmods.hub.boost;

import java.math.BigInteger;
import java.net.Socket;
import java.security.KeyPair;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.time.Instant;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;
import org.conscrypt.Conscrypt;
import org.vrmods.hub.build.X509Builder;

/** Private provider: never changes the process-wide TLS provider or trust policy. */
final class AdbTls {
    private AdbTls() { }

    static SSLSocket wrap(Socket local, int port, KeyPair pair) throws Exception {
        if (!local.getInetAddress().isLoopbackAddress()) throw new SecurityException("ADB must be local");
        X509Certificate cert = certificate(pair);
        X509ExtendedKeyManager keys = new X509ExtendedKeyManager() {
            public String[] getClientAliases(String type, Principal[] issuers) { return "RSA".equals(type) ? new String[]{"adb"} : null; }
            public String chooseClientAlias(String[] types, Principal[] issuers, Socket socket) { return rsaAlias(types); }
            public String chooseEngineClientAlias(String[] types, Principal[] issuers, SSLEngine engine) { return rsaAlias(types); }
            public String[] getServerAliases(String type, Principal[] issuers) { return null; }
            public String chooseServerAlias(String type, Principal[] issuers, Socket socket) { return null; }
            public X509Certificate[] getCertificateChain(String alias) { return new X509Certificate[]{cert}; }
            public PrivateKey getPrivateKey(String alias) { return pair.getPrivate(); }
        };
        // Android ADB uses self-signed certificates. Pairing authenticates this
        // local endpoint with SPAKE2 + the TLS exporter; adbd authenticates our
        // persisted public key. Never reuse this trust manager for network hosts.
        X509TrustManager localAdb = new X509TrustManager() {
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            public void checkClientTrusted(X509Certificate[] chain, String authType) { }
            public void checkServerTrusted(X509Certificate[] chain, String authType) throws java.security.cert.CertificateException {
                if (chain == null || chain.length == 0) throw new java.security.cert.CertificateException("Missing ADB certificate");
            }
        };
        SSLContext tls = SSLContext.getInstance("TLSv1.3", Conscrypt.newProvider());
        tls.init(new KeyManager[]{keys}, new TrustManager[]{localAdb}, null);
        SSLSocket socket = (SSLSocket) tls.getSocketFactory().createSocket(local, "127.0.0.1", port, true);
        socket.setEnabledProtocols(new String[]{"TLSv1.3"});
        socket.setUseClientMode(true);
        socket.setSoTimeout(15_000);
        socket.startHandshake();
        return socket;
    }

    private static String rsaAlias(String[] types) {
        if (types != null) for (String type : types) if ("RSA".equals(type)) return "adb";
        return null;
    }

    /** Self-signed ADB TLS identity; encoding kept byte-identical to the pre-X509Builder certificate. */
    static X509Certificate certificate(KeyPair pair) throws Exception {
        return X509Builder.selfSigned(pair)
            .subject("CN=VR Mods Hub ADB")
            .serial(BigInteger.ONE)
            .validity(Instant.parse("2020-01-01T00:00:00Z"), Instant.parse("2099-12-31T23:59:59Z"))
            .generalizedTimeOnly(true)
            .build();
    }
}
