package org.vrmods.hub.smoke;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

/**
 * Implements HubEngine.Transport (docs/GAME-BUILD-PACK.md 9.4) for device tests: every GitHub API, release-asset
 * and CDN URL is sent to tests/fake-github.mjs at https://127.0.0.1:&lt;port&gt; (reached through adb reverse),
 * with the path kept. TLS trusts only the pinned throwaway test certificate. No cleartext, no other hosts,
 * no network-security-config change. Installed by reflection; production code has no test switch.
 */
final class FakeGithubTransport implements InvocationHandler {
    static final Set<String> HOSTS = new HashSet<>(Arrays.asList("api.github.com", "github.com",
            "objects.githubusercontent.com", "release-assets.githubusercontent.com"));
    private final int port;
    private final SSLSocketFactory sockets;
    private final Map<String, Integer> requests = new LinkedHashMap<>();

    FakeGithubTransport(int port, InputStream pemCertificate) throws Exception {
        this.port = port;
        X509Certificate certificate = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(pemCertificate);
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        trust.setCertificateEntry("fake-github", certificate);
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(trust);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, factory.getTrustManagers(), null);
        sockets = context.getSocketFactory();
    }

    HttpURLConnection open(URL url) throws IOException {
        String host = url.getHost() == null ? "" : url.getHost().toLowerCase(Locale.ROOT);
        if (!"https".equalsIgnoreCase(url.getProtocol()) || !HOSTS.contains(host) || (url.getPort() != -1 && url.getPort() != 443))
            throw new IOException("Fake GitHub transport refuses " + url.getProtocol() + "://" + host);
        synchronized (requests) { requests.merge(host + " " + firstSegments(url.getPath()), 1, Integer::sum); }
        URL target = new URL("https", "127.0.0.1", port, url.getFile());
        HttpsURLConnection connection = (HttpsURLConnection) target.openConnection();
        connection.setSSLSocketFactory(sockets);
        connection.setHostnameVerifier((name, session) -> "127.0.0.1".equals(name));
        connection.setRequestProperty("X-Fake-Github-Host", host);
        return connection;
    }

    Map<String, Integer> requests() { synchronized (requests) { return new LinkedHashMap<>(requests); } }

    private static String firstSegments(String path) {
        String[] parts = path.split("/");
        StringBuilder out = new StringBuilder();
        for (int i = 1; i < parts.length && i <= 4; i++) out.append('/').append(parts[i]);
        return out.toString();
    }

    @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        switch (method.getName()) {
            case "open": return open((URL) args[0]);
            case "toString": return "FakeGithubTransport(127.0.0.1:" + port + ")";
            case "hashCode": return System.identityHashCode(proxy);
            case "equals": return proxy == args[0];
            default: throw new UnsupportedOperationException(method.getName());
        }
    }
}
