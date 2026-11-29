// android.net.wifi.WifiManager -- Wi-Fi service. The state, the connection and
// the scan results come from the host's radio when the host reports one
// (com.macapk.loader.HostRadios). An app targeting Android 9 or lower joins
// the networks it adds (addNetwork, enableNetwork) through the same request
// as a WifiNetworkSpecifier's (com.macapk.loader.WifiConnections: the user is
// asked first); network suggestions are kept and answered for, never joined.
// Turning the radio on or off answers "not possible".
package android.net.wifi;

import android.net.DhcpInfo;
import android.os.WorkSource;
import com.macapk.loader.WifiConnections;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.IntSupplier;

public class WifiManager {
    public static final int WIFI_STATE_DISABLING = 0;
    public static final int WIFI_STATE_DISABLED  = 1;
    public static final int WIFI_STATE_ENABLING  = 2;
    public static final int WIFI_STATE_ENABLED   = 3;
    public static final int WIFI_STATE_UNKNOWN   = 4;

    // Action constants -- F-Droid's WifiStateChangeService and similar
    // listeners register IntentFilters with these.
    public static final String WIFI_STATE_CHANGED_ACTION = "android.net.wifi.WIFI_STATE_CHANGED";
    public static final String NETWORK_STATE_CHANGED_ACTION = "android.net.wifi.STATE_CHANGE";
    public static final String SCAN_RESULTS_AVAILABLE_ACTION = "android.net.wifi.SCAN_RESULTS";
    public static final String NETWORK_IDS_CHANGED_ACTION = "android.net.wifi.NETWORK_IDS_CHANGED";
    public static final String SUPPLICANT_STATE_CHANGED_ACTION = "android.net.wifi.supplicant.STATE_CHANGE";
    public static final String SUPPLICANT_CONNECTION_CHANGE_ACTION = "android.net.wifi.supplicant.CONNECTION_CHANGE";
    public static final String CONFIGURED_NETWORKS_CHANGED_ACTION = "android.net.wifi.CONFIGURED_NETWORKS_CHANGE";
    public static final String RSSI_CHANGED_ACTION = "android.net.wifi.RSSI_CHANGED";

    public static final String EXTRA_WIFI_STATE = "wifi_state";
    public static final String EXTRA_PREVIOUS_WIFI_STATE = "previous_wifi_state";
    public static final String EXTRA_NEW_STATE = "newState";
    public static final String EXTRA_NETWORK_INFO = "networkInfo";
    public static final String EXTRA_BSSID = "bssid";
    public static final String EXTRA_WIFI_INFO = "wifiInfo";
    public static final String EXTRA_NEW_RSSI = "newRssi";
    public static final String EXTRA_SUPPLICANT_CONNECTED = "connected";

    public static final int WIFI_MODE_FULL = 1;
    public static final int WIFI_MODE_SCAN_ONLY = 2;
    public static final int WIFI_MODE_FULL_HIGH_PERF = 3;
    public static final int WIFI_MODE_FULL_LOW_LATENCY = 4;

    private final WifiInfo info = new WifiInfo();
    private final DhcpInfo dhcp = new DhcpInfo();

    public WifiManager() { startEvents(); }

    // ---- the host's events (HostRadios.wifiEvent) -> the broadcasts ----------
    //
    // One thread for the process, started with the first WifiManager, turns
    // the host's Wi-Fi notifications into WIFI_STATE_CHANGED_ACTION,
    // NETWORK_STATE_CHANGED_ACTION (with EXTRA_NETWORK_INFO), RSSI_CHANGED_ACTION
    // and SCAN_RESULTS_AVAILABLE_ACTION, as WifiStateMachine sends them. A host
    // that reports no events (wifiEvent() < 0) gets no thread and the old
    // answers (startScan's timer).

    private static final Object sEventsLock = new Object();
    private static boolean sEventsStarted;
    private static boolean sEventsReported;  // the host answers wifiEvent

    private static void startEvents() {
        synchronized (sEventsLock) {
            if (sEventsStarted) return;
            sEventsStarted = true;
            int first = com.macapk.loader.HostRadios.wifiEvent(0);
            if (first < 0) return;
            sEventsReported = true;
        }
        Thread t = new Thread(WifiManager::pumpEvents, "wifi-events");
        t.setDaemon(true);
        t.start();
    }

    private static boolean eventsReported() {
        synchronized (sEventsLock) { return sEventsReported; }
    }

    private static void pumpEvents() {
        int lastState = -1;
        long lastRssiAt = 0;
        for (;;) {
            int e = com.macapk.loader.HostRadios.wifiEvent(10000);
            if (e < 0) return;
            if (e == 0) continue;
            android.content.Context ctx = android.app.ActivityThread.currentApplication();
            if (ctx == null) continue;
            try {
                WifiManager wm = (WifiManager) ctx.getSystemService(android.content.Context.WIFI_SERVICE);
                if (wm == null) wm = new WifiManager();
                switch (e) {
                case com.macapk.loader.HostRadios.WIFI_EVENT_STATE: {
                    int state = wm.getWifiState();
                    android.content.Intent i = new android.content.Intent(WIFI_STATE_CHANGED_ACTION);
                    i.putExtra(EXTRA_WIFI_STATE, state);
                    i.putExtra(EXTRA_PREVIOUS_WIFI_STATE, lastState < 0 ? WIFI_STATE_UNKNOWN : lastState);
                    lastState = state;
                    ctx.sendBroadcast(i);
                    break;
                }
                case com.macapk.loader.HostRadios.WIFI_EVENT_CONNECTED:
                case com.macapk.loader.HostRadios.WIFI_EVENT_DISCONNECTED: {
                    boolean up = e == com.macapk.loader.HostRadios.WIFI_EVENT_CONNECTED;
                    android.content.Intent i = new android.content.Intent(NETWORK_STATE_CHANGED_ACTION);
                    i.putExtra(EXTRA_NETWORK_INFO, new android.net.NetworkInfo(
                            android.net.ConnectivityManager.TYPE_WIFI,
                            up ? android.net.NetworkInfo.State.CONNECTED : android.net.NetworkInfo.State.DISCONNECTED));
                    if (up) i.putExtra(EXTRA_BSSID, wm.getConnectionInfo().getBSSID());
                    ctx.sendBroadcast(i);
                    android.content.Intent s = new android.content.Intent(SUPPLICANT_CONNECTION_CHANGE_ACTION);
                    s.putExtra(EXTRA_SUPPLICANT_CONNECTED, up);
                    ctx.sendBroadcast(s);
                    break;
                }
                case com.macapk.loader.HostRadios.WIFI_EVENT_SIGNAL: {
                    // WifiStateMachine polls the RSSI every three seconds
                    // and reports changes; the host reports every change.
                    long now = android.os.SystemClock.elapsedRealtime();
                    if (now - lastRssiAt < 3000) break;
                    lastRssiAt = now;
                    android.content.Intent i = new android.content.Intent(RSSI_CHANGED_ACTION);
                    i.putExtra(EXTRA_NEW_RSSI, wm.getConnectionInfo().getRssi());
                    ctx.sendBroadcast(i);
                    break;
                }
                case com.macapk.loader.HostRadios.WIFI_EVENT_SCAN: {
                    android.content.Intent i = new android.content.Intent(SCAN_RESULTS_AVAILABLE_ACTION);
                    i.putExtra(EXTRA_RESULTS_UPDATED, true);
                    ctx.sendBroadcast(i);
                    break;
                }
                default:
                    break;
                }
            } catch (Throwable t) {
                android.util.Log.w("WifiManager", "wifi event " + e + " not delivered", t);
            }
        }
    }

    // ---- the host's radio (com.macapk.loader.HostRadios) -------------------
    //
    // A host that reports its Wi-Fi (Win.apk) answers with the real state,
    // connection and scan results; one that does not (HostRadios.wifiState()
    // < 0) keeps the stub answers: "on", a nameless connection, no networks.

    public boolean isWifiEnabled() {
        int s = com.macapk.loader.HostRadios.wifiState();
        return s < 0 || s == WIFI_STATE_ENABLED;
    }

    public int getWifiState() {
        int s = com.macapk.loader.HostRadios.wifiState();
        return s < 0 ? WIFI_STATE_ENABLED : s;
    }

    public boolean setWifiEnabled(boolean on) { return false; }

    public WifiInfo getConnectionInfo() {
        String[] c = com.macapk.loader.HostRadios.wifiConnection();
        if (c == null) {
            if (com.macapk.loader.HostRadios.wifiState() < 0) return info;
            return new WifiInfo(null, "02:00:00:00:00:00", WifiInfo.INVALID_RSSI, -1,
                    WifiInfo.LINK_SPEED_UNKNOWN, 0, SupplicantState.DISCONNECTED);
        }
        String ssid = c[0].isEmpty() ? null : c[0];
        String bssid = c[1].isEmpty() ? "02:00:00:00:00:00" : c[1];
        return new WifiInfo(ssid, bssid, parse(c[2], WifiInfo.INVALID_RSSI), parse(c[3], -1),
                parse(c[4], WifiInfo.LINK_SPEED_UNKNOWN), hostIpv4(), SupplicantState.COMPLETED);
    }

    private static int parse(String s, int fallback) {
        try { return s.isEmpty() ? fallback : Integer.parseInt(s); }
        catch (NumberFormatException e) { return fallback; }
    }

    /** The host's IPv4 address on its default route, as AOSP's little-endian
     *  int. Connecting a UDP socket sends nothing; it only picks the route. */
    private static int hostIpv4() {
        try (java.net.DatagramSocket s = new java.net.DatagramSocket()) {
            s.connect(java.net.InetAddress.getByName("192.0.2.1"), 9);
            byte[] a = s.getLocalAddress().getAddress();
            if (a.length != 4) return 0;
            return (a[0] & 0xff) | (a[1] & 0xff) << 8 | (a[2] & 0xff) << 16 | (a[3] & 0xff) << 24;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** AOSP: the connection's DHCP-supplied configuration. The host's
     *  interface configuration when it reports one (HostRadios.wifiDhcp:
     *  Windows does); all zero otherwise (the Mac, or not connected). */
    public DhcpInfo getDhcpInfo() {
        int[] d = com.macapk.loader.HostRadios.wifiDhcp();
        if (d == null || d.length < 7) return dhcp;
        DhcpInfo out = new DhcpInfo();
        out.ipAddress = d[0];
        out.gateway = d[1];
        out.netmask = d[2];
        out.dns1 = d[3];
        out.dns2 = d[4];
        out.serverAddress = d[5];
        out.leaseDuration = d[6];
        return out;
    }

    public List<ScanResult> getScanResults() {
        String[] r = com.macapk.loader.HostRadios.wifiScanResults();
        if (r == null) return Collections.emptyList();
        List<ScanResult> out = new java.util.ArrayList<>();
        long now = android.os.SystemClock.elapsedRealtime() * 1000L;
        for (int i = 0; i + 4 < r.length; i += 5) {
            ScanResult s = new ScanResult();
            s.SSID = r[i];
            s.BSSID = r[i + 1];
            s.capabilities = r[i + 2];
            s.level = parse(r[i + 3], -100);
            s.frequency = parse(r[i + 4], 0);
            s.timestamp = now;
            out.add(s);
        }
        return out;
    }

    /** AOSP: the results arrive later, announced by SCAN_RESULTS_AVAILABLE_ACTION
     *  (EXTRA_RESULTS_UPDATED): when the host says the scan finished
     *  (pumpEvents), or, on a host that reports no events, after the four
     *  seconds Windows takes. */
    public boolean startScan() {
        if (!com.macapk.loader.HostRadios.wifiStartScan()) return false;
        if (eventsReported()) return true;
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(4000L);
                android.content.Context ctx = android.app.ActivityThread.currentApplication();
                if (ctx == null) return;
                android.content.Intent i = new android.content.Intent(SCAN_RESULTS_AVAILABLE_ACTION);
                i.putExtra(EXTRA_RESULTS_UPDATED, true);
                ctx.sendBroadcast(i);
            } catch (Throwable ignored) {
            }
        }, "wifi-scan-results");
        t.setDaemon(true);
        t.start();
        return true;
    }

    public static final String EXTRA_RESULTS_UPDATED = "resultsUpdated";
    public boolean  pingSupplicant()          { return false; }

    // ---- the networks a legacy app adds (targetSdk 28 or lower) -------------
    //
    // AOSP: an app targeting Android 10 or higher may not add, change, enable or
    // disable networks, or disconnect and reconnect: addNetwork and updateNetwork
    // answer -1, the rest false, and getConfiguredNetworks nothing. An older app
    // keeps its own networks (WifiServiceImpl lists only the caller's), and
    // enableNetwork(id, true) joins one: here through WifiConnections, which asks
    // the user first (a phone does not ask an old app's join; a PC leaves the
    // user's network for it) and, when the app removes or disables it or
    // disconnects, takes the PC back to the network it was on. disconnect()
    // leaves only a network the app joined; the user's own is not the app's to
    // drop. The state the app watches comes from the host
    // (NETWORK_STATE_CHANGED_ACTION, getConnectionInfo).

    /** AOSP Build.VERSION_CODES.Q: the first target with the restrictions above. */
    private static final int Q = 29;
    /** The app's targetSdkVersion, 0 when not known (then the current rules); a test replaces it. */
    static IntSupplier sTargetSdk = com.macapk.loader.app.Apps::targetSdk;

    private static final Object NETWORKS = new Object();
    private static final Map<Integer, WifiConfiguration> sNetworks = new LinkedHashMap<>();
    private static int sNextNetworkId;
    private static int sJoinedId = -1;
    private static WifiConnections.Request sJoin;

    private static boolean legacyApp() {
        int t = sTargetSdk.getAsInt();
        return t > 0 && t < Q;
    }

    public int addNetwork(WifiConfiguration config) {
        if (config == null || !legacyApp()) return -1;
        WifiConfiguration c = new WifiConfiguration(config);
        c.networkId = -1;
        return addOrUpdate(c);
    }

    public int updateNetwork(WifiConfiguration config) {
        if (config == null || config.networkId < 0 || !legacyApp()) return -1;
        synchronized (NETWORKS) {
            if (!sNetworks.containsKey(config.networkId)) return -1;
        }
        return addOrUpdate(new WifiConfiguration(config));
    }

    /** WifiConfigManager.addOrUpdateNetwork: a network the host could not join is refused (-1); an
     *  existing one of the same SSID and key management is updated and keeps its id. */
    private static int addOrUpdate(WifiConfiguration c) {
        if (WifiConnections.targetOf(c) == null) return -1;
        synchronized (NETWORKS) {
            if (c.networkId < 0) {
                for (WifiConfiguration known : sNetworks.values()) {
                    if (java.util.Objects.equals(known.SSID, c.SSID)
                            && known.allowedKeyManagement.equals(c.allowedKeyManagement)) {
                        c.networkId = known.networkId;
                        break;
                    }
                }
            }
            if (c.networkId < 0) c.networkId = sNextNetworkId++;
            c.status = WifiConfiguration.Status.ENABLED;
            sNetworks.put(c.networkId, c);
            return c.networkId;
        }
    }

    public boolean removeNetwork(int netId) {
        if (!legacyApp()) return false;
        synchronized (NETWORKS) {
            if (sNetworks.remove(netId) == null) return false;
            if (netId == sJoinedId) leaveJoined();
        }
        return true;
    }

    /** With disableOthers, the app's "connect to this one": the user is asked, then the PC joins it. */
    public boolean enableNetwork(int netId, boolean disableOthers) {
        if (!legacyApp()) return false;
        synchronized (NETWORKS) {
            WifiConfiguration c = sNetworks.get(netId);
            if (c == null) return false;
            c.status = WifiConfiguration.Status.ENABLED;
            if (disableOthers) join(c);
        }
        return true;
    }

    public boolean disableNetwork(int netId) {
        if (!legacyApp()) return false;
        synchronized (NETWORKS) {
            WifiConfiguration c = sNetworks.get(netId);
            if (c == null) return false;
            c.status = WifiConfiguration.Status.DISABLED;
            if (netId == sJoinedId) leaveJoined();
        }
        return true;
    }

    public boolean disconnect() {
        if (!legacyApp()) return false;
        synchronized (NETWORKS) {
            if (sJoin != null) {
                WifiConnections.release(sJoin);
                sJoin = null;
            }
        }
        return true;
    }

    /** Joins the app's last enabled network again when the app left it. */
    public boolean reconnect() {
        if (!legacyApp()) return false;
        synchronized (NETWORKS) {
            WifiConfiguration c = sNetworks.get(sJoinedId);
            if (sJoin == null && c != null && c.status == WifiConfiguration.Status.ENABLED) join(c);
        }
        return true;
    }

    public boolean reassociate() { return legacyApp(); }

    /** AOSP (deprecated): there is nothing to write; true for an app that may still call it. */
    public boolean saveConfiguration() { return legacyApp(); }

    /** The app's own networks (a legacy app's), copies; nothing for a current one. */
    public List<WifiConfiguration> getConfiguredNetworks() {
        if (!legacyApp()) return Collections.emptyList();
        List<WifiConfiguration> out = new ArrayList<>();
        synchronized (NETWORKS) {
            for (WifiConfiguration c : sNetworks.values()) out.add(new WifiConfiguration(c));
        }
        return out;
    }

    /** Under NETWORKS. */
    private static void join(WifiConfiguration c) {
        if (sJoin != null) WifiConnections.release(sJoin);
        sJoinedId = c.networkId;
        final WifiConnections.Target target = WifiConnections.targetOf(c);
        sJoin = WifiConnections.start(new WifiConnections.Matcher() {
            @Override public WifiConnections.Target direct() { return target; }
            @Override public WifiConnections.Target pick(List<String[]> scan) { return target; }
        }, 0, new WifiConnections.Listener() {
            @Override public void onConnected(WifiConnections.Target network) {}
            @Override public void onUnavailable() { ended(); }
            @Override public void onLost() { ended(); }
        });
    }

    private static void ended() {
        synchronized (NETWORKS) {
            sJoin = null;
        }
    }

    /** Under NETWORKS. */
    private static void leaveJoined() {
        if (sJoin != null) WifiConnections.release(sJoin);
        sJoin = null;
        sJoinedId = -1;
    }

    // ---- network suggestions (API 29) ---------------------------------------
    //
    // AOSP keeps each app's suggestions (an equal one replaces the one before)
    // and may join one on its own once the user approves the app in a
    // notification. On a PC the networks Windows joins on its own are the user's,
    // set in Windows: the suggestions are kept and every answer about them is
    // AOSP's, but none is joined, so the approval stays pending and
    // ACTION_WIFI_NETWORK_SUGGESTION_POST_CONNECTION is never sent.

    public static final int STATUS_NETWORK_SUGGESTIONS_SUCCESS = 0;
    public static final int STATUS_NETWORK_SUGGESTIONS_ERROR_INTERNAL = 1;
    public static final int STATUS_NETWORK_SUGGESTIONS_ERROR_APP_DISALLOWED = 2;
    public static final int STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_DUPLICATE = 3;
    public static final int STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_EXCEEDS_MAX_PER_APP = 4;
    public static final int STATUS_NETWORK_SUGGESTIONS_ERROR_REMOVE_INVALID = 5;
    public static final int STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_NOT_ALLOWED = 6;
    public static final int STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_INVALID = 7;
    public static final int STATUS_NETWORK_SUGGESTIONS_ERROR_RESTRICTED_BY_ADMIN = 8;
    public static final int ACTION_REMOVE_SUGGESTION_LINGER = 1;
    public static final int ACTION_REMOVE_SUGGESTION_DISCONNECT = 2;
    public static final int STATUS_SUGGESTION_APPROVAL_UNKNOWN = 0;
    public static final int STATUS_SUGGESTION_APPROVAL_PENDING = 1;
    public static final int STATUS_SUGGESTION_APPROVAL_APPROVED_BY_USER = 2;
    public static final int STATUS_SUGGESTION_APPROVAL_REJECTED_BY_USER = 3;
    public static final int STATUS_SUGGESTION_APPROVAL_APPROVED_BY_CARRIER_PRIVILEGE = 4;
    public static final int STATUS_SUGGESTION_CONNECTION_FAILURE_UNKNOWN = 0;
    public static final int STATUS_SUGGESTION_CONNECTION_FAILURE_ASSOCIATION = 1;
    public static final int STATUS_SUGGESTION_CONNECTION_FAILURE_AUTHENTICATION = 2;
    public static final int STATUS_SUGGESTION_CONNECTION_FAILURE_IP_PROVISIONING = 3;
    public static final String ACTION_WIFI_NETWORK_SUGGESTION_POST_CONNECTION =
            "android.net.wifi.action.WIFI_NETWORK_SUGGESTION_POST_CONNECTION";
    public static final String EXTRA_NETWORK_SUGGESTION = "android.net.wifi.extra.NETWORK_SUGGESTION";
    /** AOSP's per-app limit on a device that is not low on memory. */
    private static final int MAX_SUGGESTIONS_PER_APP = 1024;

    public interface SuggestionConnectionStatusListener {
        void onConnectionStatus(WifiNetworkSuggestion wifiNetworkSuggestion, int failureReason);
    }

    public interface SuggestionUserApprovalStatusListener {
        void onUserApprovalStatusChange(int status);
    }

    private static final List<WifiNetworkSuggestion> sSuggestions = new ArrayList<>();

    public int addNetworkSuggestions(List<WifiNetworkSuggestion> networkSuggestions) {
        java.util.Objects.requireNonNull(networkSuggestions, "networkSuggestions cannot be null");
        synchronized (sSuggestions) {
            int added = 0;
            for (WifiNetworkSuggestion s : networkSuggestions) {
                if (!sSuggestions.contains(s)) added++;
            }
            if (sSuggestions.size() + added > MAX_SUGGESTIONS_PER_APP) {
                return STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_EXCEEDS_MAX_PER_APP;
            }
            for (WifiNetworkSuggestion s : networkSuggestions) {
                sSuggestions.remove(s);
                sSuggestions.add(s);
            }
        }
        return STATUS_NETWORK_SUGGESTIONS_SUCCESS;
    }

    /** An empty list removes all of the app's suggestions; one the app never added is refused, and
     *  nothing is removed then. */
    public int removeNetworkSuggestions(List<WifiNetworkSuggestion> networkSuggestions) {
        java.util.Objects.requireNonNull(networkSuggestions, "networkSuggestions cannot be null");
        synchronized (sSuggestions) {
            if (networkSuggestions.isEmpty()) {
                sSuggestions.clear();
                return STATUS_NETWORK_SUGGESTIONS_SUCCESS;
            }
            if (!sSuggestions.containsAll(networkSuggestions)) {
                return STATUS_NETWORK_SUGGESTIONS_ERROR_REMOVE_INVALID;
            }
            sSuggestions.removeAll(networkSuggestions);
        }
        return STATUS_NETWORK_SUGGESTIONS_SUCCESS;
    }

    /** AOSP (API 33): `action` says whether to leave a suggested network the device is on; none is. */
    public int removeNetworkSuggestions(List<WifiNetworkSuggestion> networkSuggestions, int action) {
        if (action != ACTION_REMOVE_SUGGESTION_LINGER && action != ACTION_REMOVE_SUGGESTION_DISCONNECT) {
            throw new IllegalArgumentException("Invalid action: " + action);
        }
        return removeNetworkSuggestions(networkSuggestions);
    }

    public List<WifiNetworkSuggestion> getNetworkSuggestions() {
        synchronized (sSuggestions) {
            return new ArrayList<>(sSuggestions);
        }
    }

    public int getMaxNumberOfNetworkSuggestionsPerApp() { return MAX_SUGGESTIONS_PER_APP; }

    /** No suggestion is ever joined, so no connection to one fails: the listener is never called. */
    public void addSuggestionConnectionStatusListener(Executor executor, SuggestionConnectionStatusListener listener) {
        java.util.Objects.requireNonNull(executor, "Executor cannot be null");
        java.util.Objects.requireNonNull(listener, "Listener cannot be null");
    }

    public void removeSuggestionConnectionStatusListener(SuggestionConnectionStatusListener listener) {
        java.util.Objects.requireNonNull(listener, "Listener cannot be null");
    }

    /** AOSP tells a new listener the current approval at once: pending while there are suggestions (no
     *  user approves them here), unknown without. */
    public void addSuggestionUserApprovalStatusListener(Executor executor,
            final SuggestionUserApprovalStatusListener listener) {
        java.util.Objects.requireNonNull(executor, "Executor cannot be null");
        java.util.Objects.requireNonNull(listener, "Listener cannot be null");
        final int status;
        synchronized (sSuggestions) {
            status = sSuggestions.isEmpty() ? STATUS_SUGGESTION_APPROVAL_UNKNOWN : STATUS_SUGGESTION_APPROVAL_PENDING;
        }
        executor.execute(() -> listener.onUserApprovalStatusChange(status));
    }

    public void removeSuggestionUserApprovalStatusListener(SuggestionUserApprovalStatusListener listener) {
        java.util.Objects.requireNonNull(listener, "Listener cannot be null");
    }

    public boolean  is5GHzBandSupported()     { return true; }
    public boolean  isP2pSupported()          { return false; }
    public boolean  isScanAlwaysAvailable()   { return false; }

    public WifiLock createWifiLock(int lockType, String tag) { return new WifiLock(); }
    public WifiLock createWifiLock(String tag)               { return new WifiLock(); }

    public MulticastLock createMulticastLock(String tag) { return new MulticastLock(); }

    public static class WifiLock {
        public void acquire() {}
        public void release() {}
        public boolean isHeld() { return false; }
        public void setReferenceCounted(boolean on) {}
        // AOSP: setWorkSource(android.os.WorkSource) -- verified against
        // android-emulator/android-sdk/platforms/android-30/android.jar
        // (`javap -p android.net.wifi.WifiManager$WifiLock`). Same
        // descriptor-mismatch bug class as addNetwork/updateNetwork above: a
        // guest's invokevirtual site carries the WorkSource descriptor and
        // would NoSuchMethodError against the old Object-typed overload.
        public void setWorkSource(WorkSource ws) {}
    }

    public static class MulticastLock {
        public void acquire() {}
        public void release() {}
        public boolean isHeld() { return false; }
        public void setReferenceCounted(boolean on) {}
    }

    /** AOSP calculateSignalLevel(int) (API 30): the level on the device's own
     *  scale, 0..getMaxSignalLevel(), which is AOSP's default of 4. */
    public int calculateSignalLevel(int rssi) { return calculateSignalLevel(rssi, 5); }

    /** AOSP isWifiApEnabled(), a system API: whether this device is running a
     *  hotspot. An app cannot start one here, and does not see the host's. */
    public boolean isWifiApEnabled() { return false; }

    /** AOSP WifiManager.LocalOnlyHotspotCallback (API 26): Play services extends it (R8 puts a
     *  stand-in into the app that fails at first use when no platform class is there). */
    public static class LocalOnlyHotspotCallback {
        public static final int REQUEST_REGISTERED = 0;
        public static final int ERROR_NO_CHANNEL = 1;
        public static final int ERROR_GENERIC = 2;
        public static final int ERROR_INCOMPATIBLE_MODE = 3;
        public static final int ERROR_TETHERING_DISALLOWED = 4;
        public LocalOnlyHotspotCallback() {}
        public void onStarted(LocalOnlyHotspotReservation reservation) {}
        public void onStopped() {}
        public void onFailed(int reason) {}
    }

    /** AOSP WifiManager.LocalOnlyHotspotReservation: what onStarted hands over. None is made here (no
     *  hotspot starts), so it has only the members that need no SoftApConfiguration. */
    public class LocalOnlyHotspotReservation implements AutoCloseable {
        LocalOnlyHotspotReservation() {}
        public WifiConfiguration getWifiConfiguration() { return null; }
        @Override public void close() {}
    }

    /** AOSP startLocalOnlyHotspot (API 26): an app cannot start a hotspot here (isWifiApEnabled), so
     *  the request fails as WifiServiceImpl fails one it cannot serve, ERROR_GENERIC, on the given
     *  handler's looper (the main one without it), after the call has returned. */
    public void startLocalOnlyHotspot(final LocalOnlyHotspotCallback callback, android.os.Handler handler) {
        if (callback == null) throw new IllegalArgumentException("callback cannot be null");
        android.os.Handler h = handler != null ? handler : new android.os.Handler(android.os.Looper.getMainLooper());
        h.post(() -> callback.onFailed(LocalOnlyHotspotCallback.ERROR_GENERIC));
    }

    /** AOSP cancelLocalOnlyHotspotRequest: no request was ever granted. */
    public void cancelLocalOnlyHotspotRequest() {}

    /** AOSP isWpa3SaeSupported(): the host's radio report does not say, and the
     *  networks an app could ask to join with it are refused anyway
     *  (addNetwork), so the claim an app can rely on is "no". */
    public boolean isWpa3SaeSupported() { return false; }

    /** AOSP isStaConcurrencyForLocalOnlyConnectionsSupported() (API 31): a
     *  second station connection beside the main one. One connection, the
     *  host's. */
    public boolean isStaConcurrencyForLocalOnlyConnectionsSupported() { return false; }

    // What the radio can do, asked by connectivity and analytics libraries before anything else.
    // The host's radio report (native_radios.cpp) says none of it, and an app can make no use of
    // any of it here (one connection, the host's): "no", as for the two above. They were missing,
    // a NoSuchMethodError in the nine of the popular apps that ask.
    public boolean isTdlsSupported() { return false; }
    public boolean isPreferredNetworkOffloadSupported() { return false; }
    public boolean isEnhancedPowerReportingSupported() { return false; }
    public boolean isDeviceToApRttSupported() { return false; }
    public boolean is24GHzBandSupported() { return true; }
    public boolean is6GHzBandSupported() { return false; }
    public boolean is60GHzBandSupported() { return false; }
    public boolean isWpa3SuiteBSupported() { return false; }
    public boolean isEnhancedOpenSupported() { return false; }
    public boolean isEasyConnectSupported() { return false; }
    public boolean isWapiSupported() { return false; }
    public boolean isPasspointTermsAndConditionsSupported() { return false; }
    public boolean isWifiDisplayR2Supported() { return false; }
    public boolean isDecoratedIdentitySupported() { return false; }
    public boolean isWpaPersonalSupported() { return true; }
    public boolean isWepSupported() { return false; }
    public boolean isTlsV13Supported() { return false; }
    public boolean isTlsMinimumVersionSupported() { return false; }
    public boolean isTidToLinkMappingNegotiationSupported() { return false; }
    public boolean isDualBandSimultaneousSupported() { return false; }
    public boolean isD2dSupportedWhenInfraStaDisabled() { return false; }
    public boolean isAggressiveRoamingModeSupported() { return false; }
    public boolean isMakeBeforeBreakWifiSwitchingSupported() { return false; }
    public boolean isStaApConcurrencySupported() { return false; }
    public boolean isStaBridgedApConcurrencySupported() { return false; }
    public boolean isBridgedApConcurrencySupported() { return false; }
    public boolean isStaConcurrencyForMultiInternetSupported() { return false; }
    public boolean isScanThrottleEnabled() { return true; }
    public boolean isAutoWakeupEnabled() { return false; }
    /** AOSP getMaxNumberOfChannelsPerNetworkSpecifierRequest() (API 34): 0 where the feature is absent. */
    public int getMaxNumberOfChannelsPerNetworkSpecifierRequest() { return 0; }

    public static int calculateSignalLevel(int rssi, int numLevels) {
        if (rssi <= -100) return 0;
        if (rssi >= -55) return numLevels - 1;
        float inputRange = (-55) - (-100);
        float outputRange = numLevels - 1;
        return (int) ((rssi - (-100)) * outputRange / inputRange);
    }
}

