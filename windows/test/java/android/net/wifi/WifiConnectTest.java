// WifiConnectTest -- an app joining a Wi-Fi network, over a stand-in for the host's Wi-Fi and the
// launcher's dialog (com.macapk.loader.WifiConnections.setHostForTest), on a plain JVM: no adapter is
// touched. ConnectivityManager.requestNetwork with a WifiNetworkSpecifier (the user's answer, the
// callbacks in AOSP's order, the local-only network's capabilities, the way back on unregister, a drop,
// a failed join, a timeout, a pattern found in a scan), the specifier's checks, a legacy app's
// addNetwork/enableNetwork (and the answers a current app gets), and network suggestions.
// In android.net.wifi for WifiManager's target SDK (sTargetSdk).
//
//   javac -cp android-framework.jar;aosp-graphics.jar;macapk-loader.jar;aosp-app.jar -d out windows/test/java/android/net/wifi/WifiConnectTest.java
//   MACAPK_LOG_LEVEL=7 java -cp ...;out android.net.wifi.WifiConnectTest
package android.net.wifi;

import android.net.ConnectivityManager;
import android.net.MacAddress;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.PatternMatcher;

import com.macapk.loader.HostWifiConnection;
import com.macapk.loader.WifiConnections;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class WifiConnectTest {
    private static int failures;

    private static void check(String what, boolean ok, Object got) {
        System.out.println("  [" + (ok ? "PASS" : "FAIL") + "] " + what + (ok ? "" : ": " + got));
        if (!ok) failures++;
    }

    /** The host's Wi-Fi as the test sets it up; what was asked of it in `calls`. */
    static final class FakeHost implements WifiConnections.Backend {
        final List<String> calls = Collections.synchronizedList(new ArrayList<>());
        volatile int answer = HostWifiConnection.CONNECTED;
        volatile String[] scan = new String[0];
        volatile boolean up;
        volatile WifiConnections.Target last;

        @Override public int connect(WifiConnections.Target t, int timeoutMs) {
            last = t;
            calls.add("connect " + t.ssid);
            up = answer == HostWifiConnection.CONNECTED;
            return answer;
        }
        @Override public boolean restore() {
            calls.add("restore");
            up = false;
            return true;
        }
        @Override public int waitLost(int timeoutMs) {
            long end = System.currentTimeMillis() + timeoutMs;
            while (up && System.currentTimeMillis() < end) sleep(5);
            return up ? 0 : 1;
        }
        @Override public boolean startScan() { return true; }
        @Override public String[] scanResults() { return scan; }

        /** The device switched off. */
        void drop() { up = false; }

        int count(String call) {
            synchronized (calls) {
                return (int) calls.stream().filter(call::equals).count();
            }
        }
    }

    /** The launcher's dialog: answers `yes`, counts the questions. */
    static final class FakeDialog implements WifiConnections.Consent {
        volatile boolean yes = true;
        final List<String> asked = Collections.synchronizedList(new ArrayList<>());

        @Override public boolean approve(String ssid, long timeoutMs, java.util.function.BooleanSupplier cancelled) {
            asked.add(ssid);
            return yes;
        }
    }

    /** A callback that records what it is told, in order. */
    static final class Recorder extends ConnectivityManager.NetworkCallback {
        final List<String> events = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch available = new CountDownLatch(4);
        final CountDownLatch unavailable = new CountDownLatch(1);
        final CountDownLatch lost = new CountDownLatch(1);
        volatile Network network;
        volatile NetworkCapabilities caps;

        @Override public void onAvailable(Network n) {
            network = n;
            events.add("available");
            available.countDown();
        }
        @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
            caps = c;
            events.add("capabilities");
            available.countDown();
        }
        @Override public void onLinkPropertiesChanged(Network n, android.net.LinkProperties lp) {
            events.add("link");
            available.countDown();
        }
        @Override public void onBlockedStatusChanged(Network n, boolean blocked) {
            events.add("blocked=" + blocked);
            available.countDown();
        }
        @Override public void onUnavailable() {
            events.add("unavailable");
            unavailable.countDown();
        }
        @Override public void onLost(Network n) {
            events.add("lost");
            lost.countDown();
        }
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static boolean await(CountDownLatch l) throws InterruptedException {
        return l.await(5, TimeUnit.SECONDS);
    }

    static NetworkRequest requestFor(WifiNetworkSpecifier s) {
        return new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(s).build();
    }

    static FakeHost host;
    static FakeDialog dialog;

    static void reset() {
        host = new FakeHost();
        dialog = new FakeDialog();
        WifiConnections.setHostForTest(host, dialog, 40, 10);
    }

    public static void main(String[] args) throws Exception {
        specifierChecks();
        requestJoinsAndLeaves();
        requestRefusedOrFailed();
        requestPatternAndTimeout();
        requestDrops();
        legacyApp();
        suggestions();
        System.out.println(failures == 0 ? "ALL PASSED" : "FAILED: " + failures);
        System.exit(failures == 0 ? 0 : 1);
    }

    static void specifierChecks() {
        System.out.println("the specifier's checks (AOSP's Builder)");
        WifiNetworkSpecifier s = new WifiNetworkSpecifier.Builder().setSsid("Robot-1A2B")
                .setWpa2Passphrase("12345678").build();
        check("an exact SSID with WPA2: quoted SSID and key, WPA_PSK", "\"Robot-1A2B\"".equals(s.wifiConfiguration.SSID)
                && "\"12345678\"".equals(s.wifiConfiguration.preSharedKey)
                && s.wifiConfiguration.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA_PSK), s);
        check("equal specifiers are equal", s.equals(new WifiNetworkSpecifier.Builder().setSsid("Robot-1A2B")
                .setWpa2Passphrase("12345678").build()), null);
        check("nothing to match", throwsIn(() -> new WifiNetworkSpecifier.Builder().build(),
                IllegalStateException.class), null);
        check("two securities", throwsIn(() -> new WifiNetworkSpecifier.Builder().setSsid("a")
                .setWpa2Passphrase("12345678").setWpa3Passphrase("12345678").build(), IllegalStateException.class), null);
        check("a hidden network needs an exact SSID", throwsIn(() -> new WifiNetworkSpecifier.Builder()
                .setSsidPattern(new PatternMatcher("Robot", PatternMatcher.PATTERN_PREFIX)).setIsHiddenSsid(true)
                .build(), IllegalStateException.class), null);
        check("an empty SSID matches nothing", throwsIn(() -> new WifiNetworkSpecifier.Builder().setSsid("").build(),
                IllegalStateException.class), null);
        check("match-all needs a band", throwsIn(() -> new WifiNetworkSpecifier.Builder()
                .setSsidPattern(new PatternMatcher("", PatternMatcher.PATTERN_PREFIX)).build(),
                IllegalStateException.class), null);
        check("a passphrase that is not ASCII", throwsIn(() -> new WifiNetworkSpecifier.Builder()
                .setWpa2Passphrase("pässword"), IllegalArgumentException.class), null);
        WifiNetworkSpecifier b = new WifiNetworkSpecifier.Builder()
                .setBssid(MacAddress.fromString("02:11:22:33:44:55")).build();
        check("a BSSID alone: any SSID, that access point", b.wifiConfiguration.SSID == null
                && "02:11:22:33:44:55".equals(b.wifiConfiguration.BSSID), b);
    }

    static void requestJoinsAndLeaves() throws Exception {
        System.out.println("requestNetwork with a WifiNetworkSpecifier");
        reset();
        ConnectivityManager cm = new ConnectivityManager();
        WifiNetworkSpecifier spec = new WifiNetworkSpecifier.Builder().setSsid("Robot-1A2B")
                .setWpa2Passphrase("12345678").build();
        Recorder r = new Recorder();
        cm.requestNetwork(requestFor(spec), r);
        check("the four callbacks", await(r.available), r.events);
        check("in AOSP's order", r.events.equals(Arrays.asList("available", "capabilities", "link", "blocked=false")),
                r.events);
        check("the user was asked once, about that network", dialog.asked.equals(Arrays.asList("Robot-1A2B")),
                dialog.asked);
        WifiConnections.Target t = host.last;
        check("joined by name with its WPA2 passphrase", t != null && t.ssid.equals("Robot-1A2B")
                && t.security == HostWifiConnection.SECURITY_PSK && "12345678".equals(t.passphrase)
                && t.bssid == null && !t.hidden, t);
        NetworkCapabilities c = r.caps;
        check("a local-only Wi-Fi network: Wi-Fi, no internet, the specifier", c != null
                && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && !c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                && !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                && spec.equals(c.getNetworkSpecifier()), c);
        Network n = r.network;
        check("not the default network", n != null && !n.equals(new Network()), n);
        check("listed by getAllNetworks", Arrays.asList(cm.getAllNetworks()).contains(n), null);
        check("getNetworkCapabilities answers for it", cm.getNetworkCapabilities(n) != null
                && !cm.getNetworkCapabilities(n).hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET), null);
        check("bindProcessToNetwork takes it", cm.bindProcessToNetwork(n) && n.equals(cm.getBoundNetworkForProcess()),
                null);
        cm.bindProcessToNetwork(null);
        boolean twice = false;
        try {
            cm.requestNetwork(requestFor(spec), r);
        } catch (IllegalArgumentException e) {
            twice = true;
        }
        check("a callback in use is refused", twice, null);
        cm.unregisterNetworkCallback(r);
        sleep(600);
        check("unregistered: the PC goes back to its network", host.count("restore") == 1, host.calls);
        check("and the network is gone", !Arrays.asList(cm.getAllNetworks()).contains(n)
                && !cm.bindProcessToNetwork(n), null);
        check("no callback after unregistering", r.events.size() == 4, r.events);

        Recorder again = new Recorder();
        cm.requestNetwork(requestFor(spec), again);
        check("the same network again: joined", await(again.available), again.events);
        check("without asking again (approved for the app's run)", dialog.asked.size() == 1, dialog.asked);
        cm.unregisterNetworkCallback(again);
        sleep(600);

        boolean timeout = false;
        try {
            cm.requestNetwork(requestFor(spec), new Recorder(), 0);
        } catch (IllegalArgumentException e) {
            timeout = true;
        }
        check("a timeout of 0 is refused", timeout, null);
    }

    static void requestRefusedOrFailed() throws Exception {
        System.out.println("refused, failed, not joinable");
        reset();
        ConnectivityManager cm = new ConnectivityManager();
        dialog.yes = false;
        Recorder r = new Recorder();
        cm.requestNetwork(requestFor(new WifiNetworkSpecifier.Builder().setSsid("Cam").build()), r);
        check("Cancel: onUnavailable", await(r.unavailable), r.events);
        check("and nothing joined", host.calls.isEmpty(), host.calls);
        boolean reusable = true;
        try {
            cm.requestNetwork(requestFor(new WifiNetworkSpecifier.Builder().setSsid("Cam").build()), new Recorder());
        } catch (IllegalArgumentException e) {
            reusable = false;
        }
        check("the request is gone: a new one may be made", reusable, null);

        reset();
        host.answer = HostWifiConnection.FAILED;
        Recorder f = new Recorder();
        cm.requestNetwork(requestFor(new WifiNetworkSpecifier.Builder().setSsid("OBD").setWpa2Passphrase("wrongpass")
                .build()), f);
        check("a failed join: onUnavailable", await(f.unavailable) && !f.events.contains("available"), f.events);
        check("no restore asked (the host went back itself)", host.count("restore") == 0, host.calls);

        reset();
        host.answer = HostWifiConnection.NO_ADDRESS;  // joined, but the device's DHCP never answered
        Recorder a = new Recorder();
        cm.requestNetwork(requestFor(new WifiNetworkSpecifier.Builder().setSsid("Cam").build()), a);
        check("joined without an address: onUnavailable, never onAvailable (Android's provisioning)",
                await(a.unavailable) && !a.events.contains("available"), a.events);

        reset();
        host.answer = HostWifiConnection.TIMED_OUT;
        Recorder t = new Recorder();
        cm.requestNetwork(requestFor(new WifiNetworkSpecifier.Builder().setSsid("Slow").build()), t);
        check("a join that timed out: onUnavailable, never onAvailable", await(t.unavailable)
                && !t.events.contains("available"), t.events);

        check("the dialog gets the SSID as hex: a quote cannot split the command line",
                "6122622063".equals(com.macapk.loader.WifiConnections.ssidHex("a\"b c"))
                && "d7a9".equals(com.macapk.loader.WifiConnections.ssidHex("\u05e9")),
                com.macapk.loader.WifiConnections.ssidHex("a\"b c"));

        reset();
        WifiEnterpriseConfig eap = new WifiEnterpriseConfig();
        Recorder e = new Recorder();
        cm.requestNetwork(requestFor(new WifiNetworkSpecifier.Builder().setSsid("Corp").setWpa2EnterpriseConfig(eap)
                .build()), e);
        check("an Enterprise network: onUnavailable, nobody asked", await(e.unavailable) && dialog.asked.isEmpty(),
                e.events);
    }

    static void requestPatternAndTimeout() throws Exception {
        System.out.println("a pattern, found in the scans");
        reset();
        ConnectivityManager cm = new ConnectivityManager();
        WifiNetworkSpecifier pattern = new WifiNetworkSpecifier.Builder()
                .setSsidPattern(new PatternMatcher("Dreame-", PatternMatcher.PATTERN_PREFIX)).build();
        host.scan = new String[] {
            "Home", "aa:aa:aa:aa:aa:01", "[WPA2-PSK-CCMP][ESS]", "-40", "2412",
            "Dreame-weak", "aa:aa:aa:aa:aa:02", "[ESS]", "-80", "2437",
            "Dreame-strong", "aa:aa:aa:aa:aa:03", "[ESS]", "-50", "2462",
            "Dreame-locked", "aa:aa:aa:aa:aa:04", "[WPA2-PSK-CCMP][ESS]", "-30", "2412",
        };
        Recorder r = new Recorder();
        cm.requestNetwork(requestFor(pattern), r);
        check("joined", await(r.available), r.events);
        WifiConnections.Target t = host.last;
        check("the strongest open match, at its access point", t != null && t.ssid.equals("Dreame-strong")
                && "aa:aa:aa:aa:aa:03".equals(t.bssid) && t.security == HostWifiConnection.SECURITY_OPEN, t);
        cm.unregisterNetworkCallback(r);
        sleep(600);

        reset();
        host.scan = new String[] {"Home", "aa:aa:aa:aa:aa:01", "[WPA2-PSK-CCMP][ESS]", "-40", "2412"};
        Recorder none = new Recorder();
        cm.requestNetwork(requestFor(pattern), none, 300);
        check("no match before the timeout: onUnavailable", await(none.unavailable), none.events);
        check("nobody asked, nothing joined", dialog.asked.isEmpty() && host.calls.isEmpty(), host.calls);

        reset();
        WifiNetworkSpecifier masked = new WifiNetworkSpecifier.Builder().setSsid("Cam")
                .setBssidPattern(MacAddress.fromString("10:20:30:00:00:00"), MacAddress.fromString("ff:ff:ff:00:00:00"))
                .build();
        host.scan = new String[] {
            "Cam", "99:20:30:00:00:01", "[ESS]", "-30", "2412",
            "Cam", "10:20:30:40:50:60", "[ESS]", "-60", "2412",
        };
        Recorder m = new Recorder();
        cm.requestNetwork(requestFor(masked), m);
        check("a BSSID pattern is matched under its mask", await(m.available) && host.last != null
                && "10:20:30:40:50:60".equals(host.last.bssid), host.last);
        cm.unregisterNetworkCallback(m);
        sleep(600);
    }

    static void requestDrops() throws Exception {
        System.out.println("the device's network drops");
        reset();
        ConnectivityManager cm = new ConnectivityManager();
        Recorder r = new Recorder();
        cm.requestNetwork(requestFor(new WifiNetworkSpecifier.Builder().setSsid("Robot").build()), r);
        check("joined", await(r.available), r.events);
        host.drop();
        check("onLost", await(r.lost), r.events);
        sleep(100);
        check("the PC goes back to its network", host.count("restore") == 1, host.calls);
        cm.unregisterNetworkCallback(r);
        sleep(600);
        check("unregistering after the drop leaves nothing more to do", host.count("restore") == 1, host.calls);

        System.out.println("a newer request replaces the one before");
        reset();
        Recorder first = new Recorder();
        cm.requestNetwork(requestFor(new WifiNetworkSpecifier.Builder().setSsid("One").build()), first);
        check("the first joined", await(first.available), first.events);
        Recorder second = new Recorder();
        cm.requestNetwork(requestFor(new WifiNetworkSpecifier.Builder().setSsid("Two").build()), second);
        check("the second joined", await(second.available), second.events);
        check("the first lost its network", await(first.lost), first.events);
        cm.unregisterNetworkCallback(first);
        cm.unregisterNetworkCallback(second);
        sleep(600);
    }

    static void legacyApp() throws Exception {
        System.out.println("an app targeting Android 9 adds and enables its network");
        reset();
        WifiManager.sTargetSdk = () -> 28;
        WifiManager wm = new WifiManager();
        WifiConfiguration c = new WifiConfiguration();
        c.SSID = "\"OBD-II\"";
        c.preSharedKey = "\"12345678\"";
        c.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
        int id = wm.addNetwork(c);
        check("addNetwork gives an id", id >= 0, id);
        check("the same network again keeps its id", wm.addNetwork(c) == id, null);
        check("its own networks are listed", wm.getConfiguredNetworks().size() == 1, wm.getConfiguredNetworks());
        WifiConfiguration wep = new WifiConfiguration();
        wep.SSID = "\"Old\"";
        wep.wepKeys[0] = "\"abcde\"";
        check("a WEP network is refused", wm.addNetwork(wep) == -1, null);
        WifiConfiguration shortKey = new WifiConfiguration(c);
        shortKey.SSID = "\"Short\"";
        shortKey.preSharedKey = "\"1234567\"";
        check("a 7-character passphrase is refused, as AOSP validates it", wm.addNetwork(shortKey) == -1, null);
        check("enableNetwork(id, true) starts the join", wm.enableNetwork(id, true), null);
        long end = System.currentTimeMillis() + 3000;
        while (!host.up && System.currentTimeMillis() < end) sleep(10);
        check("the user asked, the network joined", dialog.asked.equals(Arrays.asList("OBD-II")) && host.up
                && host.last.security == HostWifiConnection.SECURITY_PSK, host.calls);
        check("disconnect leaves it", wm.disconnect(), null);
        sleep(600);
        check("and the PC goes back", host.count("restore") == 1, host.calls);
        check("removeNetwork", wm.removeNetwork(id) && wm.getConfiguredNetworks().isEmpty(), null);
        check("an unknown id", !wm.enableNetwork(id, true) && !wm.removeNetwork(id), null);

        System.out.println("an app targeting Android 10 or later may not (AOSP)");
        WifiManager.sTargetSdk = () -> 34;
        check("addNetwork -1", wm.addNetwork(c) == -1, null);
        check("updateNetwork -1", wm.updateNetwork(c) == -1, null);
        check("enable, disable, remove, disconnect, reconnect: false", !wm.enableNetwork(0, true)
                && !wm.disableNetwork(0) && !wm.removeNetwork(0) && !wm.disconnect() && !wm.reconnect(), null);
        check("no configured networks", wm.getConfiguredNetworks().isEmpty(), null);
        WifiManager.sTargetSdk = () -> 0;
    }

    static void suggestions() throws Exception {
        System.out.println("network suggestions");
        WifiManager wm = new WifiManager();
        WifiNetworkSuggestion a = new WifiNetworkSuggestion.Builder().setSsid("Cafe").setWpa2Passphrase("12345678")
                .build();
        WifiNetworkSuggestion b = new WifiNetworkSuggestion.Builder().setSsid("Office").setIsEnhancedOpen(true).build();
        check("the suggestion keeps what was set", "Cafe".equals(a.getSsid()) && "12345678".equals(a.getPassphrase())
                && b.isEnhancedOpen(), a);
        check("add", wm.addNetworkSuggestions(Arrays.asList(a, b)) == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS
                && wm.getNetworkSuggestions().size() == 2, wm.getNetworkSuggestions());
        WifiNetworkSuggestion a2 = new WifiNetworkSuggestion.Builder().setSsid("Cafe").setWpa2Passphrase("newpass12")
                .build();
        check("an equal one replaces it", wm.addNetworkSuggestions(Collections.singletonList(a2))
                == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS && wm.getNetworkSuggestions().size() == 2, null);
        WifiNetworkSuggestion never = new WifiNetworkSuggestion.Builder().setSsid("Never").build();
        check("removing one never added is refused", wm.removeNetworkSuggestions(Collections.singletonList(never))
                == WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_REMOVE_INVALID && wm.getNetworkSuggestions().size() == 2,
                null);
        int[] status = {-1};
        wm.addSuggestionUserApprovalStatusListener(Runnable::run, s -> status[0] = s);
        check("approval pending (nobody approves them here)",
                status[0] == WifiManager.STATUS_SUGGESTION_APPROVAL_PENDING, status[0]);
        check("an empty list removes all", wm.removeNetworkSuggestions(Collections.emptyList())
                == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS && wm.getNetworkSuggestions().isEmpty(), null);
        check("no SSID", throwsIn(() -> new WifiNetworkSuggestion.Builder().build(), IllegalStateException.class), null);
        check("a negative priority", throwsIn(() -> new WifiNetworkSuggestion.Builder().setPriority(-2),
                IllegalArgumentException.class), null);
    }

    static boolean throwsIn(Runnable r, Class<? extends Throwable> type) {
        try {
            r.run();
            return false;
        } catch (Throwable t) {
            return type.isInstance(t);
        }
    }
}
