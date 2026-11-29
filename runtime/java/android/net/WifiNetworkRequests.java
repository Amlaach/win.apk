// android.net.WifiNetworkRequests -- ConnectivityManager's requests that carry a WifiNetworkSpecifier
// (API 29): "connect to this device's Wi-Fi", the IoT setup, camera, OBD dongle and robot vacuum
// onboarding flow. On a phone WifiNetworkFactory asks the user, joins the network as a local-only one
// (no internet capability, not the default network) and hands the app a Network for it; the request
// lives until the app unregisters its callback, and then the phone leaves that network.
//
// Here the join, the user's approval and the way back are com.macapk.loader.WifiConnections'; this
// class is the ConnectivityManager side: which network a specifier matches in a scan, the Network
// (its own netId, from 100 as ConnectivityService numbers them; the default network is 1) with
// AOSP's local-only capabilities (TRANSPORT_WIFI, no INTERNET, the specifier, the WifiInfo) and the
// Wi-Fi interface's addresses, and the callbacks in AOSP's order on the callback's handler:
// onAvailable, onCapabilitiesChanged, onLinkPropertiesChanged, onBlockedStatusChanged; onLost when
// it drops; onUnavailable when the user cancels, the join fails or the request's time runs out, after
// which the request is gone, as AOSP releases an unfulfillable one.
//
// What a PC cannot do as a phone does: the device's network is the PC's Wi-Fi connection for the
// time, so it is not local to the app (WifiConnections). Network.bindSocket binds to the interface's
// address, so a socket leaves through it; bindProcessToNetwork is recorded, and the device's own
// addresses route through its network anyway, being on its link.
package android.net;

import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.PatternMatcher;

import com.macapk.loader.WifiConnections;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

final class WifiNetworkRequests {
    private WifiNetworkRequests() {}

    private static final AtomicInteger sNextNetId = new AtomicInteger(100);

    /** AOSP's capabilities of a specifier's local-only Wi-Fi network: no INTERNET, so not VALIDATED. */
    private static final int[] LOCAL_CAPABILITIES = {
        NetworkCapabilities.NET_CAPABILITY_NOT_METERED, NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED,
        NetworkCapabilities.NET_CAPABILITY_TRUSTED, NetworkCapabilities.NET_CAPABILITY_NOT_VPN,
        NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING, NetworkCapabilities.NET_CAPABILITY_FOREGROUND,
        NetworkCapabilities.NET_CAPABILITY_NOT_CONGESTED, NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED,
        NetworkCapabilities.NET_CAPABILITY_NOT_VCN_MANAGED,
    };

    /** One request, from requestNetwork to unregisterNetworkCallback. */
    private static final class Entry {
        final ConnectivityManager.NetworkCallback cb;
        final android.os.Handler handler;
        final WifiNetworkSpecifier specifier;
        volatile WifiConnections.Request request;
        volatile boolean released;
        volatile Network network;
        volatile NetworkCapabilities caps;
        volatile LinkProperties link;
        volatile InetAddress local;

        Entry(ConnectivityManager.NetworkCallback cb, android.os.Handler handler, WifiNetworkSpecifier specifier) {
            this.cb = cb;
            this.handler = handler;
            this.specifier = specifier;
        }
    }

    private static final Map<ConnectivityManager.NetworkCallback, Entry> ENTRIES = new IdentityHashMap<>();

    static boolean handles(NetworkRequest request) {
        return request != null && request.getNetworkSpecifier() instanceof WifiNetworkSpecifier;
    }

    static void request(NetworkRequest request, final ConnectivityManager.NetworkCallback cb,
            android.os.Handler handler, int timeoutMs) {
        if (cb == null) throw new IllegalArgumentException("null NetworkCallback");
        final WifiNetworkSpecifier spec = (WifiNetworkSpecifier) request.getNetworkSpecifier();
        final Entry e = new Entry(cb, handler, spec);
        synchronized (ENTRIES) {
            if (ENTRIES.containsKey(cb)) throw new IllegalArgumentException("NetworkCallback was already registered");
            ENTRIES.put(cb, e);
        }
        if (!joinable(spec)) {
            com.macapk.loader.NativeLog.w("Connectivity", "Wi-Fi request for " + spec + ": not a network the host"
                    + " joins (it joins open and personal WPA/WPA2/WPA3 ones, with an 8 to 63 character passphrase)");
            unavailable(e);
            return;
        }
        e.request = WifiConnections.start(matcherOf(spec), timeoutMs, new WifiConnections.Listener() {
            @Override public void onConnected(WifiConnections.Target t) { available(e); }
            @Override public void onUnavailable() { unavailable(e); }
            @Override public void onLost() { lost(e); }
        });
        if (e.released) WifiConnections.release(e.request);
    }

    /** Ends the request of `cb`; false when `cb` has none here. */
    static boolean release(ConnectivityManager.NetworkCallback cb) {
        Entry e;
        synchronized (ENTRIES) {
            e = ENTRIES.remove(cb);
        }
        if (e == null) return false;
        e.released = true;
        e.network = null;
        WifiConnections.release(e.request);
        return true;
    }

    private static void available(final Entry e) {
        final Network n = new Network(sNextNetId.getAndIncrement());
        e.local = describe(e, n);
        e.network = n;
        final NetworkCapabilities caps = e.caps;
        final LinkProperties link = e.link;
        post(e, () -> {
            e.cb.onAvailable(n);
            e.cb.onCapabilitiesChanged(n, caps);
            e.cb.onLinkPropertiesChanged(n, link);
            e.cb.onBlockedStatusChanged(n, false);
        });
    }

    private static void lost(final Entry e) {
        final Network n = e.network;
        e.network = null;
        if (n != null) post(e, () -> e.cb.onLost(n));
    }

    private static void unavailable(final Entry e) {
        synchronized (ENTRIES) {
            if (ENTRIES.get(e.cb) == e) ENTRIES.remove(e.cb);
        }
        post(e, e.cb::onUnavailable);
    }

    /** On the callback's handler, unless the app has unregistered meanwhile. */
    private static void post(final Entry e, final Runnable r) {
        Runnable guarded = () -> {
            if (!e.released) r.run();
        };
        try {
            if (e.handler.post(guarded)) return;
        } catch (Throwable ignored) {
            // no looper: deliver here
        }
        guarded.run();
    }

    // ---- the network the app gets ---------------------------------------------

    /** Fills the entry's capabilities and link properties; the interface's IPv4 address, or null. */
    private static InetAddress describe(Entry e, Network n) {
        long caps = 0;
        for (int c : LOCAL_CAPABILITIES) caps |= 1L << c;
        e.caps = new NetworkCapabilities(caps, 1L << NetworkCapabilities.TRANSPORT_WIFI, e.specifier, wifiInfo());
        InetAddress local = null;
        List<LinkAddress> addresses = new ArrayList<>();
        List<InetAddress> dns = new ArrayList<>();
        String iface = null;
        int mtu = 0;
        int[] d = com.macapk.loader.HostRadios.wifiDhcp();
        if (d != null && d.length >= 5 && d[0] != 0) {
            local = ipv4(d[0]);
            addresses.add(new LinkAddress(local, Integer.bitCount(d[2])));
            if (d[3] != 0) dns.add(ipv4(d[3]));
            if (d[4] != 0) dns.add(ipv4(d[4]));
            try {
                java.net.NetworkInterface ni = java.net.NetworkInterface.getByInetAddress(local);
                if (ni != null) {
                    iface = ni.getName();
                    mtu = ni.getMTU();
                }
            } catch (Exception ignored) {
                // no name for it: AOSP's own below
            }
        }
        e.link = new LinkProperties(iface != null ? iface : "wlan0", addresses, dns, mtu);
        return local;
    }

    /** DhcpInfo's int (the address bytes least significant first) as an address. */
    private static InetAddress ipv4(int v) {
        byte[] b = {(byte) v, (byte) (v >> 8), (byte) (v >> 16), (byte) (v >> 24)};
        try {
            return InetAddress.getByAddress(b);
        } catch (java.net.UnknownHostException e) {
            return null;  // four bytes always make an address
        }
    }

    private static WifiInfo wifiInfo() {
        try {
            android.app.Application app = com.macapk.loader.app.Apps.current();
            if (app == null) return null;
            WifiManager wm = (WifiManager) app.getSystemService(android.content.Context.WIFI_SERVICE);
            return wm == null ? null : wm.getConnectionInfo();
        } catch (Throwable t) {
            return null;
        }
    }

    private static Entry entryOf(Network n) {
        if (n == null) return null;
        synchronized (ENTRIES) {
            for (Entry e : ENTRIES.values()) {
                if (n.equals(e.network)) return e;
            }
        }
        return null;
    }

    static boolean isUp(Network n) { return entryOf(n) != null; }

    static NetworkCapabilities capabilitiesOf(Network n) {
        Entry e = entryOf(n);
        return e == null ? null : e.caps;
    }

    static LinkProperties linkPropertiesOf(Network n) {
        Entry e = entryOf(n);
        return e == null ? null : e.link;
    }

    /** The Wi-Fi interface's address on the network `n`, for Network.bindSocket; null when `n` is not one. */
    static InetAddress localAddressOf(Network n) {
        Entry e = entryOf(n);
        return e == null ? null : e.local;
    }

    static List<Network> networks() {
        List<Network> out = new ArrayList<>();
        synchronized (ENTRIES) {
            for (Entry e : ENTRIES.values()) {
                if (e.network != null) out.add(e.network);
            }
        }
        return out;
    }

    // ---- which network a specifier matches ------------------------------------

    /** Whether the host can join the specifier's network at all: not an 802.1X one, a valid passphrase. */
    private static boolean joinable(WifiNetworkSpecifier s) {
        WifiConfiguration c = new WifiConfiguration(s.wifiConfiguration);
        c.SSID = "\"x\"";
        return WifiConnections.targetOf(c) != null;
    }

    /** An exact SSID (with any access point, or one exact BSSID) is joined by name; a pattern is looked
     *  for in the scans: the strongest network whose SSID, BSSID and security match. */
    static WifiConnections.Matcher matcherOf(final WifiNetworkSpecifier s) {
        return new WifiConnections.Matcher() {
            @Override public WifiConnections.Target direct() {
                boolean exactSsid = s.ssidPatternMatcher.getType() == PatternMatcher.PATTERN_LITERAL;
                boolean anyOrExactBssid = s.bssidPatternMatcher.second.equals(MacAddress.ALL_ZEROS_ADDRESS)
                        || s.bssidPatternMatcher.second.equals(MacAddress.BROADCAST_ADDRESS);
                return exactSsid && anyOrExactBssid ? WifiConnections.targetOf(s.wifiConfiguration) : null;
            }

            @Override public WifiConnections.Target pick(List<String[]> scan) {
                List<String[]> sorted = new ArrayList<>(scan);
                Collections.sort(sorted, (a, b) -> Integer.compare(level(b), level(a)));
                for (String[] r : sorted) {
                    if (!matches(s, r[0], r[1], r[2])) continue;
                    WifiConfiguration c = new WifiConfiguration(s.wifiConfiguration);
                    c.SSID = "\"" + r[0] + "\"";
                    c.BSSID = r[1];
                    return WifiConnections.targetOf(c);
                }
                return null;
            }
        };
    }

    /** WifiNetworkFactory's match of a scan result: the SSID pattern, the BSSID under its mask, and a
     *  security of the same kind (the scan's capabilities, "[WPA2-PSK-CCMP][ESS]"). */
    static boolean matches(WifiNetworkSpecifier s, String ssid, String bssid, String capabilities) {
        if (ssid == null || ssid.isEmpty() || !s.ssidPatternMatcher.match(ssid)) return false;
        try {
            byte[] mac = MacAddress.fromString(bssid).toByteArray();
            byte[] base = s.bssidPatternMatcher.first.toByteArray();
            byte[] mask = s.bssidPatternMatcher.second.toByteArray();
            for (int i = 0; i < 6; i++) {
                if ((mac[i] & mask[i]) != (base[i] & mask[i])) return false;
            }
        } catch (RuntimeException e) {
            return false;
        }
        String caps = capabilities == null ? "" : capabilities;
        java.util.BitSet km = s.wifiConfiguration.allowedKeyManagement;
        if (km.get(WifiConfiguration.KeyMgmt.SAE)) return caps.contains("SAE");
        if (km.get(WifiConfiguration.KeyMgmt.OWE)) return caps.contains("OWE");
        if (km.get(WifiConfiguration.KeyMgmt.WPA_PSK)) return caps.contains("PSK");
        return !caps.contains("WEP") && !caps.contains("PSK") && !caps.contains("SAE") && !caps.contains("EAP")
                && !caps.contains("OWE");
    }

    private static int level(String[] r) {
        try {
            return Integer.parseInt(r[3]);
        } catch (RuntimeException e) {
            return -127;
        }
    }
}
