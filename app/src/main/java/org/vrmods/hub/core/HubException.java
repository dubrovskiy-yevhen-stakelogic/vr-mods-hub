package org.vrmods.hub.core;

import java.io.IOException;

/** An actionable, localizable error. Raw exception details never become primary UI prose. */
public final class HubException extends IOException {
    public final String key;
    public final Object[] arguments;
    public HubException(String key, Object... arguments) {
        super(CoreMessages.text(key, arguments));
        this.key = key;
        this.arguments = arguments.clone();
    }
    public static HubException from(Exception error) {
        if (error instanceof HubException) return (HubException)error;
        if (error instanceof java.net.UnknownHostException) return new HubException("core.error.offline");
        if (error instanceof java.net.SocketTimeoutException) return new HubException("core.error.timeout");
        if (error instanceof javax.net.ssl.SSLException) return new HubException("core.error.tls");
        return new HubException("core.error.unexpected", error.getClass().getSimpleName());
    }
}
