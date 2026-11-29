// HostWifiConnection -- the host's Wi-Fi joined on an app's behalf, for WifiConnections (Win.apk:
// windows/host/native_wifi_connect.cpp, WlanConnect on a temporary profile; the network in use before is
// joined again by restore()).
//
// A host without the natives (the Mac) throws UnsatisfiedLinkError: available() is false and every
// join fails with NO_ADAPTER, as on a device with no Wi-Fi. Not remembered, as in HostRadios.
package com.macapk.loader;

public final class HostWifiConnection {
    private HostWifiConnection() {}

    /** The security of the network to join: windows/host/wifi_profile.h's Security. */
    public static final int SECURITY_OPEN = 0;
    public static final int SECURITY_OWE = 1;   // Enhanced Open
    public static final int SECURITY_PSK = 2;   // WPA/WPA2 personal
    public static final int SECURITY_SAE = 3;   // WPA3 personal

    /** How a join ended: windows/host/wifi_session.h's Outcome. */
    public static final int CONNECTED = 0;
    public static final int NO_ADAPTER = 1;
    public static final int INVALID = 2;      // a network Windows could not join as described
    public static final int REFUSED = 3;      // WlanConnect refused it
    public static final int FAILED = 4;       // the attempt failed: a wrong passphrase, the network not found
    public static final int TIMED_OUT = 5;    // also when it succeeds later: the host leaves it again
    public static final int NO_ADDRESS = 6;   // joined, but no address from the device's DHCP in time: left again

    /** Whether the host can join networks at all (it binds the natives). */
    public static boolean available() {
        try {
            nativeWaitLost(0);
            return true;
        } catch (UnsatisfiedLinkError e) {
            return false;
        }
    }

    /** Joins the network, `bssid` ("aa:bb:..") limiting it to one access point when not null, and waits
     *  up to `timeoutMs` for the outcome. On a failure the host is back on the network it was on. */
    public static int connect(String ssid, String bssid, int security, String passphrase, boolean hidden,
            int timeoutMs) {
        try {
            return nativeConnect(ssid, bssid, security, passphrase, hidden, timeoutMs);
        } catch (UnsatisfiedLinkError e) {
            return NO_ADAPTER;
        }
    }

    /** Back to the network in use before the first join; false when nothing was joined. */
    public static boolean restore() {
        try {
            return nativeRestore();
        } catch (UnsatisfiedLinkError e) {
            return false;
        }
    }

    /** 1 when the joined network dropped, 0 when it is still up after `timeoutMs`, -1 when none is joined. */
    public static int waitLost(int timeoutMs) {
        try {
            return nativeWaitLost(timeoutMs);
        } catch (UnsatisfiedLinkError e) {
            return -1;
        }
    }

    private static native int nativeConnect(String ssid, String bssid, int security, String passphrase,
            boolean hidden, int timeoutMs);
    private static native boolean nativeRestore();
    private static native int nativeWaitLost(int timeoutMs);
}
