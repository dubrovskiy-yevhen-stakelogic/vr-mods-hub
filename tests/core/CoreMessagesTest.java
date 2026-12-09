import org.vrmods.hub.core.CoreMessages;
import org.vrmods.hub.core.HubException;

public final class CoreMessagesTest {
    static int checks;
    static void ok(boolean value) { checks++; if (!value) throw new AssertionError("Check " + checks); }
    public static void main(String[] args) {
        ok(CoreMessages.text("core.downloadProgress", 5, 15).equals("Downloaded 5 of 15 MB"));
        ok(CoreMessages.text("core.error.storage", 1024).equals("Not enough space. Free at least 1024 MB"));
        HubException keyed = new HubException("core.error.http", 503);
        ok(keyed.key.equals("core.error.http") && keyed.arguments[0].equals(503));
        ok(keyed.getMessage().equals("The update server returned HTTP 503"));
        ok(HubException.from(keyed) == keyed);
        ok(HubException.from(new java.net.UnknownHostException()).key.equals("core.error.offline"));
        ok(HubException.from(new java.net.SocketTimeoutException()).key.equals("core.error.timeout"));
        ok(HubException.from(new javax.net.ssl.SSLException("failure")).key.equals("core.error.tls"));
        ok(HubException.from(new java.io.IOException("private diagnostic")).getMessage().equals("The operation failed (IOException). Please try again"));
        ok(CoreMessages.english().values().stream().noneMatch(value -> value.matches(".*[А-Яа-яЁё].*")));
        try { CoreMessages.text("missing.key"); throw new AssertionError("Missing key silently accepted"); }
        catch (IllegalArgumentException expected) { checks++; }
        System.out.println("Passed " + checks + " core message contract checks");
    }
}
