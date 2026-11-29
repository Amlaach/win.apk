// HostBluetoothClassic -- classic (BR/EDR) discovery, pairing and SDP through
// the host, for android.bluetooth.BluetoothClassicService (startDiscovery,
// createBond, removeBond, getUuids, fetchUuidsWithSdp). Win.apk binds the
// natives (windows/host/native_bluetooth_classic.cpp, on the Win32 Bluetooth
// API and Winsock's SDP search). Every call blocks: the service makes them on
// threads of its own.
//
// A host without the natives (the Mac, which binds none of these) throws
// UnsatisfiedLinkError; every call then answers as a radio that can do none
// of it: no inquiry, pairing that fails, no services. Not remembered: a call
// made before the host has bound its natives must not disable them for the
// run.
package com.macapk.loader;

public final class HostBluetoothClassic {
    private HostBluetoothClassic() {}

    /** BluetoothDevice.UNBOND_REASON_AUTH_FAILED: pair's answer when the host cannot pair. */
    private static final int AUTH_FAILED = 1;

    /** One inquiry of `units` x 1.28 s: the devices that answered and the host
     *  has not paired, three strings each: address, name (empty when not yet
     *  known), class of device (decimal). Null when no inquiry could run. */
    public static String[] inquiry(int units) {
        try {
            return nativeInquiry(units);
        } catch (UnsatisfiedLinkError e) {
            return null;
        }
    }

    /** Pairs with the device through the host's own pairing UI, where the user
     *  confirms; blocks until it ends. 0 when paired, else Android's unbond
     *  reason (BluetoothDevice.UNBOND_REASON_*). */
    public static int pair(String address) {
        try {
            return nativePair(address);
        } catch (UnsatisfiedLinkError e) {
            return AUTH_FAILED;
        }
    }

    /** Removes the host's pairing with the device; false when there was none
     *  or it could not be removed. */
    public static boolean unpair(String address) {
        try {
            return nativeUnpair(address);
        } catch (UnsatisfiedLinkError e) {
            return false;
        }
    }

    /** The service UUIDs the host keeps for a paired device (no radio
     *  traffic), null when it knows none. */
    public static String[] installedServices(String address) {
        try {
            return nativeInstalledServices(address);
        } catch (UnsatisfiedLinkError e) {
            return null;
        }
    }

    /** The service class UUIDs of every SDP record the device offers, asked of
     *  the device now; null when it could not be reached. */
    public static String[] sdpServices(String address) {
        try {
            return nativeSdpServices(address);
        } catch (UnsatisfiedLinkError e) {
            return null;
        }
    }

    private static native String[] nativeInquiry(int units);
    private static native int nativePair(String address);
    private static native boolean nativeUnpair(String address);
    private static native String[] nativeInstalledServices(String address);
    private static native String[] nativeSdpServices(String address);
}
