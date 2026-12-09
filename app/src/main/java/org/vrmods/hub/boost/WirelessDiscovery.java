package org.vrmods.hub.boost;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayDeque;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Bounded mDNS discovery. Other devices' advertisements are never returned or connected. */
final class WirelessDiscovery {
    static JSONObject discover(Context context) throws Exception { return discover(context, 5000); }
    static JSONObject discover(Context context, long waitMs) throws Exception {
        NsdManager manager = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
        JSONObject result = new JSONObject();
        if (manager == null) return result.put("connectPorts", new JSONArray()).put("pairingPorts", new JSONArray());
        Session session = new Session(manager);
        NsdManager.DiscoveryListener connections = session.listener(false);
        NsdManager.DiscoveryListener pairing = session.listener(true);
        boolean connectionsStarted = false, pairingStarted = false;
        try {
            manager.discoverServices("_adb-tls-connect._tcp.", NsdManager.PROTOCOL_DNS_SD, connections);
            connectionsStarted = true;
            manager.discoverServices("_adb-tls-pairing._tcp.", NsdManager.PROTOCOL_DNS_SD, pairing);
            pairingStarted = true;
            new CountDownLatch(1).await(Math.max(500, Math.min(5000, waitMs)), TimeUnit.MILLISECONDS);
        } finally {
            synchronized (session) { session.stopped = true; session.queue.clear(); }
            if (connectionsStarted) try { manager.stopServiceDiscovery(connections); } catch (RuntimeException ignored) { }
            if (pairingStarted) try { manager.stopServiceDiscovery(pairing); } catch (RuntimeException ignored) { }
        }
        synchronized (session) {
            result.put("connectPorts", new JSONArray(session.connect));
            result.put("pairingPorts", new JSONArray(session.pair));
        }
        return result;
    }

    private static final class Session {
        final NsdManager manager;
        final Set<Integer> connect = new TreeSet<>(), pair = new TreeSet<>();
        final ArrayDeque<Entry> queue = new ArrayDeque<>();
        boolean resolving, stopped;
        Session(NsdManager manager) { this.manager = manager; }
        NsdManager.DiscoveryListener listener(boolean pairing) {
            return new NsdManager.DiscoveryListener() {
                public void onDiscoveryStarted(String type) { }
                public void onDiscoveryStopped(String type) { }
                public void onStartDiscoveryFailed(String type, int error) { }
                public void onStopDiscoveryFailed(String type, int error) { }
                public void onServiceLost(NsdServiceInfo info) { }
                public void onServiceFound(NsdServiceInfo info) {
                    synchronized (Session.this) {
                        if (stopped || queue.size() >= 16) return;
                        // the pairing window is the one the player waits on: resolve it before the connection ports
                        if (pairing) queue.addFirst(new Entry(info, true)); else queue.addLast(new Entry(info, false));
                        next();
                    }
                }
            };
        }
        synchronized void next() {
            if (stopped || resolving || queue.isEmpty()) return;
            Entry entry = queue.remove();
            resolving = true;
            try {
                manager.resolveService(entry.info, new NsdManager.ResolveListener() {
                    public void onResolveFailed(NsdServiceInfo info, int error) { done(null); }
                    public void onServiceResolved(NsdServiceInfo info) { done(info); }
                    private void done(NsdServiceInfo info) {
                        synchronized (Session.this) {
                            if (!stopped && info != null && isLocal(info.getHost()) && info.getPort() >= 1024 && info.getPort() <= 65535)
                                (entry.pairing ? pair : connect).add(info.getPort());
                            resolving = false;
                            next();
                        }
                    }
                });
            } catch (RuntimeException exception) { resolving = false; next(); }
        }
    }
    private static boolean isLocal(InetAddress address) {
        if (address == null) return false;
        try { return address.isLoopbackAddress() || NetworkInterface.getByInetAddress(address) != null; }
        catch (Exception ignored) { return false; }
    }
    private static final class Entry {
        final NsdServiceInfo info; final boolean pairing;
        Entry(NsdServiceInfo info, boolean pairing) { this.info = info; this.pairing = pairing; }
    }
}
