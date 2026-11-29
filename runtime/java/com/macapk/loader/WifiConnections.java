// WifiConnections -- the system's side of an app asking to join a Wi-Fi network: AOSP 14's
// WifiNetworkFactory for ConnectivityManager.requestNetwork with a WifiNetworkSpecifier
// (android.net.WifiNetworkRequests), and the connect a legacy app's WifiManager.enableNetwork starts.
//
// A request finds its network (an exact SSID at once; a pattern in the host's scans, every ten seconds
// as WifiNetworkFactory scans, the strongest match), asks the user (the launcher's "Device to use with
// <app>" dialog, as Android's NetworkRequestDialogActivity asks; a network the user approved for the app
// is not asked about again in this run), joins it through the host (HostWifiConnection), and watches it
// until the app lets go or it drops; then the host goes back to the network it was on. A refusal, a
// failed join or the request's time running out is onUnavailable; a drop is onLost. A newer request
// replaces the one before, as WifiNetworkFactory serves one at a time.
//
// Differences from a phone, which the host cannot avoid: the PC has one Wi-Fi connection, so the whole PC
// is on the device's network meanwhile, not just the app; and the user's approval lasts for the run, not
// for good.
//
// The host and the dialog are behind Backend and Consent, so a test drives a request on a plain JVM
// (windows/test/java/android/net/WifiNetworkRequestTest.java) without a radio or a launcher.
package com.macapk.loader;

import android.net.wifi.WifiConfiguration;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

public final class WifiConnections {
    private static final String TAG = "WifiConnections";

    private WifiConnections() {}

    /** A network to join, as the host takes it. */
    public static final class Target {
        public final String ssid;        // unquoted
        public final String bssid;       // "aa:bb:cc:dd:ee:ff", or null for any access point
        public final int security;       // HostWifiConnection.SECURITY_*
        public final String passphrase;  // unquoted, or null
        public final boolean hidden;

        public Target(String ssid, String bssid, int security, String passphrase, boolean hidden) {
            this.ssid = ssid;
            this.bssid = bssid;
            this.security = security;
            this.passphrase = passphrase;
            this.hidden = hidden;
        }

        @Override public String toString() {
            return "\"" + ssid + "\"" + (bssid != null ? " " + bssid : "");
        }
    }

    /** Which network a request joins. */
    public interface Matcher {
        /** The network to join without a scan (an exact SSID), or null when only a scan can say. */
        Target direct();

        /** The network among a scan's, each {ssid, bssid, capabilities, level dBm, frequency MHz}, or null. */
        Target pick(List<String[]> scan);
    }

    /** A request's outcome, on its worker thread. */
    public interface Listener {
        void onConnected(Target network);

        void onUnavailable();

        void onLost();
    }

    /** The host's Wi-Fi: HostWifiConnection and HostRadios. */
    public interface Backend {
        int connect(Target t, int timeoutMs);

        boolean restore();

        int waitLost(int timeoutMs);

        boolean startScan();

        String[] scanResults();
    }

    /** The user's word on joining `ssid`: true for Connect. Asked until `timeoutMs` or `cancelled`. */
    public interface Consent {
        boolean approve(String ssid, long timeoutMs, BooleanSupplier cancelled);
    }

    static volatile Backend sBackend = new HostBackend();
    static volatile Consent sConsent = new LauncherConsent();
    /** How long a join may take: the host's, as a phone's supplicant gives an association. */
    static int sConnectTimeoutMs = 30_000;
    /** WifiNetworkFactory's PERIODIC_SCAN_INTERVAL_MS, and the four seconds a scan takes on Windows. */
    static int sScanPeriodMs = 10_000;
    static int sScanWaitMs = 4_000;
    /** How soon the worker sees the app let go while it waits for a drop. */
    private static final int WATCH_POLL_MS = 250;

    /** Replaces the host and the dialog, and the timings; for a test on a plain JVM. */
    public static void setHostForTest(Backend backend, Consent consent, int scanPeriodMs, int scanWaitMs) {
        sBackend = backend;
        sConsent = consent;
        sScanPeriodMs = scanPeriodMs;
        sScanWaitMs = scanWaitMs;
        synchronized (APPROVED) {
            APPROVED.clear();
        }
    }

    /** One app request, from start until it ends or is released. */
    public static final class Request {
        final Matcher matcher;
        final int timeoutMs;
        final Listener listener;
        volatile boolean released;    // the app let go: no more callbacks
        volatile boolean superseded;  // a newer request took over: the callback that says so, then none

        Request(Matcher matcher, int timeoutMs, Listener listener) {
            this.matcher = matcher;
            this.timeoutMs = timeoutMs;
            this.listener = listener;
        }

        boolean over() {
            return released || superseded;
        }
    }

    private static final Object HOST_LOCK = new Object();
    /** The request whose network the host is on; under HOST_LOCK. */
    private static volatile Request sActive;
    private static final List<Request> LIVE = new ArrayList<>();
    /** The SSIDs the user approved for this app in this run. */
    private static final Set<String> APPROVED = new HashSet<>();

    /** Starts a request: `timeoutMs` > 0 ends it with onUnavailable when the network is not up by then. */
    public static Request start(Matcher matcher, int timeoutMs, Listener listener) {
        Request r = new Request(matcher, timeoutMs, listener);
        synchronized (LIVE) {
            for (Request older : LIVE) supersede(older);
            LIVE.add(r);
        }
        Thread t = new Thread(() -> run(r), "wifi-connect");
        t.setDaemon(true);
        t.start();
        return r;
    }

    /** The app is done with the request: no more callbacks, and the host goes back to its network. */
    public static void release(Request r) {
        if (r == null) return;
        r.released = true;
        wake(r);
    }

    private static void supersede(Request r) {
        r.superseded = true;
        wake(r);
    }

    private static void wake(Request r) {
        synchronized (r) {
            r.notifyAll();
        }
    }

    private static void run(Request r) {
        try {
            serve(r);
        } catch (Throwable t) {
            NativeLog.w(TAG, "request failed: " + t);
            end(r, false);
        } finally {
            synchronized (LIVE) {
                LIVE.remove(r);
            }
        }
    }

    private static void serve(Request r) {
        long deadline = r.timeoutMs > 0 ? System.currentTimeMillis() + r.timeoutMs : Long.MAX_VALUE;
        Target t = find(r, deadline);
        if (t == null) {
            end(r, false);
            return;
        }
        if (!approved(r, t, deadline)) {
            end(r, false);
            return;
        }
        int rc;
        synchronized (HOST_LOCK) {
            if (r.over()) {
                end(r, false);
                return;
            }
            sActive = r;
            restoreAtExit();
            rc = sBackend.connect(t, (int) Math.max(1, Math.min(sConnectTimeoutMs, remaining(deadline))));
            if (rc != HostWifiConnection.CONNECTED) sActive = null;  // the host went back on its own
        }
        if (rc != HostWifiConnection.CONNECTED) {
            NativeLog.w(TAG, "could not join " + t + ": " + outcome(rc));
            end(r, false);
            return;
        }
        NativeLog.i(TAG, "joined " + t);
        if (r.over()) {
            leave(r);
            end(r, true);
            return;
        }
        r.listener.onConnected(t);
        watch(r);
    }

    /** The network to join, or null when the request ended or its time ran out first. */
    private static Target find(Request r, long deadline) {
        Target t = r.matcher.direct();
        while (t == null && !r.over() && System.currentTimeMillis() < deadline) {
            sBackend.startScan();
            pause(r, Math.min(sScanWaitMs, remaining(deadline)));
            if (r.over()) break;
            t = r.matcher.pick(parseScan(sBackend.scanResults()));
            if (t == null) pause(r, Math.min(Math.max(0, sScanPeriodMs - sScanWaitMs), remaining(deadline)));
        }
        return r.over() ? null : t;
    }

    private static boolean approved(Request r, Target t, long deadline) {
        synchronized (APPROVED) {
            if (APPROVED.contains(t.ssid)) return true;
        }
        boolean yes = sConsent.approve(t.ssid, remaining(deadline), r::over);
        if (!yes || r.over()) {
            if (!r.over()) NativeLog.i(TAG, "the user did not approve " + t);
            return false;
        }
        synchronized (APPROVED) {
            APPROVED.add(t.ssid);
        }
        return true;
    }

    /** Watches the joined network until the app lets go, a newer request takes over, or it drops. */
    private static void watch(Request r) {
        for (;;) {
            if (r.over()) {
                leave(r);
                end(r, true);
                return;
            }
            int lost = sBackend.waitLost(WATCH_POLL_MS);
            if (lost != 0 && !r.over()) {
                NativeLog.i(TAG, "the app's network dropped");
                leave(r);
                r.listener.onLost();
                return;
            }
        }
    }

    /** The host back on its network, unless a newer request's network replaced this one's already. */
    private static void leave(Request r) {
        synchronized (HOST_LOCK) {
            if (sActive != r) return;
            sActive = null;
            sBackend.restore();
        }
    }

    private static boolean sExitHook;

    /** An orderly exit (System.exit, the last activity finished) gives the network back at once; a crash or a
     *  kill is the host's watchdog's (windows/host/wifi_guard.h), which waits on this process. */
    private static void restoreAtExit() {
        if (sExitHook) return;
        sExitHook = true;
        try {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                if (sActive == null) return;
                // Not waited for long: a join in progress holds the host's lock, and the watchdog is there.
                Thread t = new Thread(() -> sBackend.restore(), "wifi-restore-now");
                t.setDaemon(true);
                t.start();
                try {
                    t.join(2000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, "wifi-restore"));
        } catch (IllegalStateException alreadyExiting) {
            // the watchdog covers it
        }
    }

    /** The SSID's UTF-8 bytes in hex, as the launcher's dialog takes it (--ssid-hex): a name with a quote or
     *  a space would otherwise split on Windows' command line, and the dialog show another network. */
    public static String ssidHex(String ssid) {
        StringBuilder b = new StringBuilder();
        for (byte x : ssid.getBytes(java.nio.charset.StandardCharsets.UTF_8)) b.append(String.format("%02x", x & 0xff));
        return b.toString();
    }

    /** The callback a request that ends without the app's word gets: onLost once up, else onUnavailable. */
    private static void end(Request r, boolean wasUp) {
        if (r.released) return;
        if (wasUp) r.listener.onLost();
        else r.listener.onUnavailable();
    }

    private static long remaining(long deadline) {
        return deadline == Long.MAX_VALUE ? Long.MAX_VALUE / 2 : Math.max(0, deadline - System.currentTimeMillis());
    }

    private static void pause(Request r, long ms) {
        if (ms <= 0) return;
        synchronized (r) {
            if (r.over()) return;
            try {
                r.wait(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static List<String[]> parseScan(String[] raw) {
        if (raw == null) return Collections.emptyList();
        List<String[]> out = new ArrayList<>();
        for (int i = 0; i + 4 < raw.length; i += 5) {
            out.add(new String[] {raw[i], raw[i + 1], raw[i + 2], raw[i + 3], raw[i + 4]});
        }
        return out;
    }

    private static String outcome(int rc) {
        switch (rc) {
            case HostWifiConnection.NO_ADAPTER: return "no Wi-Fi adapter";
            case HostWifiConnection.INVALID: return "not a network the host can join as described";
            case HostWifiConnection.REFUSED: return "refused by the host";
            case HostWifiConnection.FAILED: return "the attempt failed (a wrong passphrase, or out of range)";
            case HostWifiConnection.TIMED_OUT: return "no answer in time";
            case HostWifiConnection.NO_ADDRESS: return "joined, but the device's network gave no address in time";
            default: return "outcome " + rc;
        }
    }

    // ---- WifiConfiguration -> Target ---------------------------------------

    /** The network a WifiConfiguration describes (a legacy app's, or a WifiNetworkSpecifier's), or null
     *  when the host cannot join it: no SSID, WEP, or an 802.1X (Enterprise) network. */
    public static Target targetOf(WifiConfiguration c) {
        String ssid = unquoteSsid(c.SSID);
        if (ssid == null || ssid.isEmpty()) return null;
        int security;
        if (c.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.SAE)) {
            security = HostWifiConnection.SECURITY_SAE;
        } else if (c.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.OWE)) {
            security = HostWifiConnection.SECURITY_OWE;
        } else if (c.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA_PSK)) {
            security = HostWifiConnection.SECURITY_PSK;
        } else if (c.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA_EAP)
                || c.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.IEEE8021X)
                || c.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.SUITE_B_192)) {
            return null;
        } else if (c.wepKeys != null && c.wepKeys[0] != null) {
            return null;
        } else if (c.preSharedKey != null && c.allowedKeyManagement.isEmpty()) {
            security = HostWifiConnection.SECURITY_PSK;   // a key with no key management: AOSP takes it as WPA-PSK
        } else {
            security = HostWifiConnection.SECURITY_OPEN;
        }
        String key = null;
        if (security == HostWifiConnection.SECURITY_PSK || security == HostWifiConnection.SECURITY_SAE) {
            key = unquote(c.preSharedKey);
            if (!validKey(key, security)) return null;
        }
        String bssid = c.BSSID == null || c.BSSID.isEmpty() || c.BSSID.equals("any") ? null
                : c.BSSID.toLowerCase(java.util.Locale.ROOT);
        return new Target(ssid, bssid, security, key, c.hiddenSSID);
    }

    /** WifiConfiguration.SSID: "\"name\"", or the name's bytes in hex (no quotes). */
    static String unquoteSsid(String s) {
        if (s == null) return null;
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) return s.substring(1, s.length() - 1);
        if (s.length() % 2 == 0 && s.matches("[0-9a-fA-F]+")) {
            byte[] b = new byte[s.length() / 2];
            for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
            return new String(b, java.nio.charset.StandardCharsets.UTF_8);
        }
        return s;
    }

    /** AOSP's WifiConfigurationUtil.validatePsk: 8 to 63 ASCII characters, or (WPA2 only) the raw key as
     *  64 hex digits; windows/host/wifi_profile.h's valid() is the same rule. */
    private static boolean validKey(String key, int security) {
        if (key == null) return false;
        if (security == HostWifiConnection.SECURITY_PSK && key.length() == 64 && key.matches("[0-9a-fA-F]+")) {
            return true;
        }
        return key.length() >= 8 && key.length() <= 63 && key.chars().allMatch(ch -> ch >= 0x20 && ch <= 0x7e);
    }

    /** A preSharedKey: "\"passphrase\"", or 64 hex digits (the raw key) as they are. */
    private static String unquote(String s) {
        if (s == null) return null;
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) return s.substring(1, s.length() - 1);
        return s;
    }

    // ---- the host -------------------------------------------------------------

    private static final class HostBackend implements Backend {
        @Override public int connect(Target t, int timeoutMs) {
            return HostWifiConnection.connect(t.ssid, t.bssid, t.security, t.passphrase, t.hidden, timeoutMs);
        }

        @Override public boolean restore() { return HostWifiConnection.restore(); }

        @Override public int waitLost(int timeoutMs) { return HostWifiConnection.waitLost(timeoutMs); }

        @Override public boolean startScan() { return HostRadios.wifiStartScan(); }

        @Override public String[] scanResults() { return HostRadios.wifiScanResults(); }
    }

    /** The launcher's dialog: Win.apk.exe wifi-connect, over the app's window, as the permission questions
     *  are asked (exit 0 Connect, 3 Cancel or no answer, 5 no identity). Closed when the request ends
     *  first. Without a user (WINAPK_HEADLESS) or a launcher, nothing is approved, as a phone with nobody
     *  to tap Connect joins nothing. */
    private static final class LauncherConsent implements Consent {
        @Override public boolean approve(String ssid, long timeoutMs, BooleanSupplier cancelled) {
            if ("1".equals(System.getenv("WINAPK_HEADLESS"))) {
                NativeLog.i(TAG, "no user to approve joining \"" + ssid + "\" (headless)");
                return false;
            }
            java.io.File helper = PackageInstallerBackend.locateHelper();
            if (helper == null) {
                NativeLog.e(TAG, "no Win.apk.exe to ask about joining \"" + ssid + "\"");
                return false;
            }
            Process p = null;
            try {
                p = new ProcessBuilder(helper.getAbsolutePath(), "wifi-connect", "--ssid-hex", ssidHex(ssid), "--source",
                        "android", "--json").redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                long deadline = System.currentTimeMillis() + timeoutMs;
                while (!p.waitFor(100, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    if (cancelled.getAsBoolean() || System.currentTimeMillis() >= deadline) {
                        p.destroy();
                        return false;
                    }
                }
                return p.exitValue() == 0;
            } catch (Exception e) {
                NativeLog.e(TAG, "the question failed: " + e);
                if (p != null) p.destroy();
                return false;
            }
        }
    }
}
