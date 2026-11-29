// android.bluetooth.BluetoothClassicService
//
// The classic (BR/EDR) half of Android's Bluetooth service, in the app's
// process: discovery (BluetoothAdapter.startDiscovery and its broadcasts),
// bonding (BluetoothDevice.createBond and ACTION_BOND_STATE_CHANGED), the service UUIDs SDP finds (getUuids,
// fetchUuidsWithSdp and ACTION_UUID) and what is known of each remote device
// (its name, class and type), as AOSP 14's AdapterService, RemoteDevices and
// BondStateMachine keep them (packages/modules/Bluetooth,
// android/app/src/com/android/bluetooth/btservice). Not public API: the
// adapter and device classes call it.
//
// Windows does the radio work (Host, by default com.macapk.loader
// .HostBluetoothClassic and HostRadios: windows/host/native_bluetooth_classic.cpp).
// Its calls block, so they run on threads of this class. Discovery's
// broadcasts are sent under the service's lock with the state they report
// (delivery is posted, never run in place), so DISCOVERY_STARTED, the
// devices and DISCOVERY_FINISHED keep their order whichever thread sends them,
// as the service's one handler thread keeps it on a device. Each app's process
// has its own copy of this service, so its broadcasts go to its own app only.
//
// Where Windows differs:
// - An inquiry lists its devices when it ends, so discovery is five inquiries
//   of 2.56 s (AOSP's one inquiry of 10 x 1.28 s, the same 12.8 s), and a
//   device is reported (ACTION_FOUND) at the end of the inquiry that heard it.
// - ACTION_FOUND carries no EXTRA_RSSI: Windows' inquiry gives no signal.
// - A device Windows has paired is not reported by discovery: Windows lists
//   every paired device in an inquiry's results, in range or not.
//   getBondedDevices has them.
// - Pairing happens in Windows' own pairing UI (no ACTION_PAIRING_REQUEST:
//   the PIN or the number to compare is asked there, and the app cannot answer
//   it with setPin or setPairingConfirmation).
// - Unpairing is never done for an app. AOSP 14's removeBond is a system API
//   that needs BLUETOOTH_PRIVILEGED, which no app here holds, so it answers
//   false and Windows' pairings (the user's headphones, keyboard...) are left
//   alone: they are the user's, for every program on the PC.
// - A query that answered before this service existed (getBondState,
//   getType, getBluetoothClass, getUuids, isDiscovering, cancelDiscovery)
//   answers as it did, not with a SecurityException, when the app lacks the
//   permission, and nothing the service learned is passed on. What is new
//   (startDiscovery, createBond, fetchUuidsWithSdp) checks as AOSP 14 does.
// - Windows' paired list is read at most once a second (sBondedTtlMs), and a
//   paired device's installed services once, not on every call: apps ask
//   getBondState for every LE scan result, on their main thread.
package android.bluetooth;

import android.content.Intent;
import android.os.ParcelUuid;

import com.macapk.loader.HostBluetooth;
import com.macapk.loader.HostBluetoothClassic;
import com.macapk.loader.HostRadios;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class BluetoothClassicService {
    private BluetoothClassicService() {}

    private static final String TAG = "BluetoothClassic";

    /** What lies outside the app's process: Windows' Bluetooth, the
     *  permissions the app holds and the delivery of broadcasts to it; or a
     *  test's stand-in (BluetoothClassicTest). */
    interface Host {
        boolean enabled();
        boolean canScan();
        boolean canConnect();
        /** Whether discovery's results may reach the app (location, unless neverForLocation). */
        boolean scanResultsAllowed();
        String[] inquiry(int units);
        /** The addresses of the paired devices, null when not known. */
        String[] bonded();
        int pair(String address);
        String[] installedServices(String address);
        String[] sdpServices(String address);
        void sendBroadcast(Intent intent);
    }

    static Host sHost = new Host() {
        @Override public boolean enabled() {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            return adapter != null && adapter.isEnabled();
        }
        @Override public boolean canScan() { return HostBluetooth.canScan(); }
        @Override public boolean canConnect() { return HostBluetooth.canConnect(); }
        @Override public boolean scanResultsAllowed() { return HostBluetooth.scanResultsAllowed(); }
        @Override public String[] inquiry(int units) { return HostBluetoothClassic.inquiry(units); }
        @Override public String[] bonded() {
            String[] b = HostRadios.bluetoothBonded();  // name, address, class of device
            if (b == null) return null;
            String[] out = new String[b.length / 3];
            for (int i = 0; i < out.length; i++) out[i] = b[i * 3 + 1];
            return out;
        }
        @Override public int pair(String address) { return HostBluetoothClassic.pair(address); }
        @Override public String[] installedServices(String address) {
            return HostBluetoothClassic.installedServices(address);
        }
        @Override public String[] sdpServices(String address) { return HostBluetoothClassic.sdpServices(address); }
        @Override public void sendBroadcast(Intent intent) {
            android.app.Application app = com.macapk.loader.app.Apps.current();
            if (app == null) return;
            intent.setPackage(app.getPackageName());
            app.sendBroadcast(intent);
        }
    };

    /** Discovery's inquiries and the length of each, in 1.28 s units (5 x 2:
     *  AOSP's 12.8 s), and how long a UUID request waits for SDP before
     *  ACTION_UUID reports what is cached (AOSP's UUID_INTENT_DELAY). Tests
     *  shorten them. */
    static int sInquiries = 5, sInquiryUnits = 2;
    static long sUuidWaitMs = 6000;

    /** How long Windows' paired list is reused, in ms; tests set 0. */
    static long sBondedTtlMs = 1000;

    /** What is known of a remote device: AOSP's DeviceProperties. */
    private static final class Remote {
        String name;
        int classOfDevice;
        int type = BluetoothDevice.DEVICE_TYPE_UNKNOWN;
        ParcelUuid[] uuids;
        boolean installedAsked;  // Windows' installed services were read while it was paired
    }

    private static final Object sLock = new Object();
    private static final Object sInquiryLock = new Object();  // one inquiry at a time, a cancelled one's too
    private static final Map<String, Remote> sRemotes = new HashMap<>();
    private static final Set<String> sBonding = new HashSet<>();
    private static final Set<String> sFetching = new HashSet<>();  // AOSP's mSdpTracker
    private static boolean sDiscovering;
    private static String[] sBonded;  // Windows' paired list as last read; null when unread or unknown
    private static long sBondedAt;    // System.nanoTime() of that read
    private static int sDiscovery;  // the current discovery's number; a cancel moves it on

    // ---- discovery --------------------------------------------------------------

    /** AOSP startDiscovery: false with the adapter off or, unless the scan is
     *  neverForLocation, without the location permission the target asks
     *  for; SecurityException without BLUETOOTH_SCAN. */
    static boolean startDiscovery() {
        if (!sHost.enabled()) return false;
        if (!sHost.canScan()) throw HostBluetooth.denied(HostBluetooth.PERM_SCAN, "startDiscovery");
        if (!sHost.scanResultsAllowed()) return false;
        final int discovery;
        synchronized (sLock) {
            if (sDiscovering) return true;
            sDiscovering = true;
            discovery = ++sDiscovery;
            sHost.sendBroadcast(new Intent(BluetoothAdapter.ACTION_DISCOVERY_STARTED));
        }
        android.util.Log.i(TAG, "discovery started");
        start("bt-discovery", () -> discover(discovery));
        return true;
    }

    /** AOSP cancelDiscovery: true when the adapter is on (whether or not
     *  discovery was running); a running one ends with DISCOVERY_FINISHED.
     *  Without BLUETOOTH_SCAN no discovery can have been started: false, as
     *  before this service, not AOSP's SecurityException (apps call it before
     *  an RFCOMM connect holding BLUETOOTH_CONNECT only). */
    static boolean cancelDiscovery() {
        if (!sHost.enabled()) return false;
        if (!sHost.canScan()) return false;
        stopDiscovery();
        return true;
    }

    /** AOSP isDiscovering; false without BLUETOOTH_SCAN, as before this service. */
    static boolean isDiscovering() {
        if (!sHost.enabled()) return false;
        if (!sHost.canScan()) return false;
        synchronized (sLock) {
            return sDiscovering;
        }
    }

    /** Ends a running discovery at once; the inquiry in progress finishes on
     *  its thread and is dropped. */
    private static void stopDiscovery() {
        synchronized (sLock) {
            if (!sDiscovering) return;
            sDiscovering = false;
            sDiscovery++;
            sHost.sendBroadcast(new Intent(BluetoothAdapter.ACTION_DISCOVERY_FINISHED));
        }
        android.util.Log.i(TAG, "discovery cancelled");
    }

    private static boolean current(int discovery) {
        synchronized (sLock) {
            return sDiscovering && sDiscovery == discovery;
        }
    }

    private static void discover(int discovery) {
        Set<String> reported = new HashSet<>();
        for (int i = 0; i < sInquiries && current(discovery); i++) {
            String[] heard;
            synchronized (sInquiryLock) {
                heard = current(discovery) ? sHost.inquiry(sInquiryUnits) : new String[0];
            }
            if (heard == null) break;  // the radio could not inquire: discovery is over
            for (int d = 0; d + 2 < heard.length; d += 3) {
                report(discovery, heard[d], heard[d + 1], parseInt(heard[d + 2]), reported);
            }
        }
        synchronized (sLock) {
            if (!current(discovery)) return;
            sDiscovering = false;
            sHost.sendBroadcast(new Intent(BluetoothAdapter.ACTION_DISCOVERY_FINISHED));
        }
        android.util.Log.i(TAG, "discovery finished: " + reported.size() + " device(s) found");
    }

    /** One device an inquiry heard: ACTION_FOUND the first time this
     *  discovery hears it (RemoteDevices.deviceFoundCallback), then
     *  ACTION_NAME_CHANGED when its name became known or changed. */
    private static void report(int discovery, String address, String name, int classOfDevice,
            Set<String> reported) {
        if (name != null && name.isEmpty()) name = null;
        BluetoothDevice device = new BluetoothDevice(address);
        synchronized (sLock) {
            if (!current(discovery)) return;
            Remote r = remote(address);
            boolean renamed = name != null && !name.equals(r.name);
            if (name != null) r.name = name;
            r.classOfDevice = classOfDevice;
            if (r.type == BluetoothDevice.DEVICE_TYPE_UNKNOWN) r.type = BluetoothDevice.DEVICE_TYPE_CLASSIC;
            if (reported.add(address)) {
                Intent found = new Intent(BluetoothDevice.ACTION_FOUND);
                found.putExtra(BluetoothDevice.EXTRA_DEVICE, device);
                found.putExtra(BluetoothDevice.EXTRA_CLASS, new BluetoothClass(classOfDevice));
                found.putExtra(BluetoothDevice.EXTRA_NAME, r.name);
                sHost.sendBroadcast(found);
            } else if (renamed) {
                Intent changed = new Intent(BluetoothDevice.ACTION_NAME_CHANGED);
                changed.putExtra(BluetoothDevice.EXTRA_DEVICE, device);
                changed.putExtra(BluetoothDevice.EXTRA_NAME, r.name);
                sHost.sendBroadcast(changed);
            }
        }
    }

    // ---- bonding ----------------------------------------------------------------

    /** AOSP getBondState: BONDING while a pairing this process began runs,
     *  else whether Windows has the device paired; `fallback` when Windows
     *  cannot say. Without BLUETOOTH_CONNECT `fallback`, as before this
     *  service. */
    static int bondState(BluetoothDevice device, int fallback) {
        if (!sHost.canConnect()) return fallback;
        return liveBondState(device, fallback);
    }

    private static int liveBondState(BluetoothDevice device, int fallback) {
        String address = device.getAddress();
        synchronized (sLock) {
            if (sBonding.contains(address)) return BluetoothDevice.BOND_BONDING;
        }
        String[] bonded = bonded(false);
        if (bonded == null) return fallback;
        for (String b : bonded) {
            if (b.equalsIgnoreCase(address)) return BluetoothDevice.BOND_BONDED;
        }
        return BluetoothDevice.BOND_NONE;
    }

    /** Windows' paired addresses: read again after sBondedTtlMs, or now when
     *  `fresh`; null when Windows cannot say. */
    private static String[] bonded(boolean fresh) {
        long now = System.nanoTime();
        synchronized (sLock) {
            if (!fresh && sBonded != null && now - sBondedAt < sBondedTtlMs * 1_000_000L) return sBonded;
        }
        String[] b = sHost.bonded();
        synchronized (sLock) {
            sBonded = b;
            sBondedAt = now;
        }
        return b;
    }

    /** AOSP createBond: false with the adapter off or the device already
     *  bonded, true while it is bonding; else discovery is cancelled
     *  (pairing is unreliable while scanning), BOND_BONDING is broadcast and
     *  Windows' pairing UI asks the user. A bond is followed by SDP and its
     *  ACTION_UUID, then BOND_BONDED; a failure by BOND_NONE with the reason. */
    static boolean createBond(final BluetoothDevice device) {
        if (!sHost.enabled()) return false;
        enforceConnect("createBond");
        // A device an LE scan found (and classic discovery did not): Windows'
        // classic pairing cannot bond it, and LE pairing is not offered. False,
        // as before this service, so an app goes on to connect GATT instead of
        // waiting for a pairing that would fail.
        if (device.getType() == BluetoothDevice.DEVICE_TYPE_LE) {
            android.util.Log.i(TAG, "createBond: LE-only device, LE pairing not offered");
            return false;
        }
        int state = liveBondState(device, BluetoothDevice.BOND_NONE);
        if (state != BluetoothDevice.BOND_NONE) return state == BluetoothDevice.BOND_BONDING;
        final String address = device.getAddress();
        synchronized (sLock) {
            if (!sBonding.add(address)) return true;
        }
        stopDiscovery();
        start("bt-bond", () -> {
            sendBondState(device, BluetoothDevice.BOND_BONDING, BluetoothDevice.BOND_NONE, 0);
            // Whatever happens, the bond ends with a broadcast (BONDED, or NONE
            // with a reason) and leaves BONDING: the app waits for it.
            int reason = BluetoothDevice.UNBOND_REASON_AUTH_FAILED;
            try {
                reason = sHost.pair(address);
            } catch (RuntimeException | LinkageError e) {
                android.util.Log.w(TAG, "pairing failed", e);
            }
            android.util.Log.i(TAG, "pairing " + (reason == 0 ? "done" : "failed, reason " + reason));
            try {
                bonded(true);  // Windows' list has the device now, or still has not
            } catch (RuntimeException | LinkageError e) {
                android.util.Log.w(TAG, "paired list", e);
            }
            if (reason == 0) {
                synchronized (sLock) {
                    remote(address).installedAsked = false;  // Windows keeps its services now
                }
                fetchUuids(device);
            }
            synchronized (sLock) {
                sBonding.remove(address);
            }
            if (reason == 0) {
                sendBondState(device, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_BONDING, 0);
            } else {
                sendBondState(device, BluetoothDevice.BOND_NONE, BluetoothDevice.BOND_BONDING, reason);
            }
        });
        return true;
    }

    /** AOSP 14 removeBond: a system API that needs BLUETOOTH_PRIVILEGED,
     *  which no app here holds. False, and nothing is unpaired: a Windows
     *  pairing (the user's headphones, keyboard...) is the user's, for every
     *  program on the PC. As on AOSP, a request refused at the call sends no
     *  ACTION_BOND_STATE_CHANGED: the bond did not change. */
    static boolean removeBond(BluetoothDevice device) {
        android.util.Log.w(TAG, "removeBond refused (needs BLUETOOTH_PRIVILEGED): the device stays paired in Windows");
        return false;
    }

    private static void sendBondState(BluetoothDevice device, int state, int previous, int reason) {
        Intent intent = new Intent(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        intent.putExtra(BluetoothDevice.EXTRA_DEVICE, device);
        intent.putExtra(BluetoothDevice.EXTRA_BOND_STATE, state);
        intent.putExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, previous);
        if (state == BluetoothDevice.BOND_NONE) intent.putExtra(BluetoothDevice.EXTRA_UNBOND_REASON, reason);
        sHost.sendBroadcast(intent);
    }

    // ---- service UUIDs (SDP) ------------------------------------------------------

    /** AOSP getUuids: the UUIDs the last SDP found, or for a paired device the
     *  services Windows keeps for it; null when none are known or the adapter
     *  is off or, as before this service, without BLUETOOTH_CONNECT.
     *  Windows is asked once per device, and only for a paired one (it
     *  keeps services for no other). */
    static ParcelUuid[] uuids(BluetoothDevice device) {
        if (!sHost.enabled()) return null;
        if (!sHost.canConnect()) return null;
        String address = device.getAddress();
        synchronized (sLock) {
            Remote r = sRemotes.get(address);
            if (r != null && r.uuids != null) return r.uuids.clone();
            if (r != null && r.installedAsked) return null;
        }
        if (liveBondState(device, BluetoothDevice.BOND_NONE) != BluetoothDevice.BOND_BONDED) return null;
        ParcelUuid[] installed = parseUuids(sHost.installedServices(address));
        synchronized (sLock) {
            remote(address).installedAsked = true;
        }
        if (installed == null) return null;
        synchronized (sLock) {
            Remote r = remote(address);
            if (r.uuids == null) r.uuids = installed;
            return r.uuids.clone();
        }
    }

    /** AOSP fetchUuidsWithSdp: true when the request was taken (the adapter
     *  is on); ACTION_UUID follows. A request already running is not
     *  repeated, and one for a device that is bonding waits for the bond's
     *  own SDP. */
    static boolean fetchUuidsWithSdp(final BluetoothDevice device) {
        if (!sHost.enabled()) return false;
        enforceConnect("fetchUuidsWithSdp");
        String address = device.getAddress();
        synchronized (sLock) {
            if (sFetching.contains(address) || sBonding.contains(address)) return true;
        }
        start("bt-sdp", () -> fetchUuids(device));
        return true;
    }

    /** SDP of the device, then ACTION_UUID with what it found; at most
     *  sUuidWaitMs after the request ACTION_UUID reports what is cached
     *  (RemoteDevices' UUID_INTENT_DELAY), and an SDP that ends after that
     *  reports again when it changed the UUIDs. Blocks until SDP ends. */
    private static void fetchUuids(BluetoothDevice device) {
        final String address = device.getAddress();
        synchronized (sLock) {
            if (!sFetching.add(address)) return;
        }
        try {
            FutureTask<String[]> sdp = new FutureTask<>(() -> sHost.sdpServices(address));
            start("bt-sdp-query", sdp);
            String[] found;
            boolean announced = false;
            try {
                found = sdp.get(sUuidWaitMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException late) {
                sendUuids(device, cachedUuids(address));
                announced = true;
                found = sdp.get();
            }
            ParcelUuid[] uuids = parseUuids(found);
            boolean changed = false;
            synchronized (sLock) {
                Remote r = remote(address);
                if (uuids != null && !Arrays.equals(uuids, r.uuids)) {
                    r.uuids = uuids;
                    changed = true;
                }
                uuids = r.uuids;
            }
            if (!announced || changed) sendUuids(device, uuids);
        } catch (Exception e) {
            android.util.Log.w(TAG, "SDP failed", e);
            sendUuids(device, cachedUuids(address));
        } finally {
            synchronized (sLock) {
                sFetching.remove(address);
            }
        }
    }

    private static ParcelUuid[] cachedUuids(String address) {
        synchronized (sLock) {
            Remote r = sRemotes.get(address);
            return r != null ? r.uuids : null;
        }
    }

    private static void sendUuids(BluetoothDevice device, ParcelUuid[] uuids) {
        Intent intent = new Intent(BluetoothDevice.ACTION_UUID);
        intent.putExtra(BluetoothDevice.EXTRA_DEVICE, device);
        intent.putExtra(BluetoothDevice.EXTRA_UUID, uuids);
        sHost.sendBroadcast(intent);
    }

    // ---- what is known of a device ----------------------------------------------------

    /** AOSP getName: the name discovery learned, else `fallback` (the name
     *  the device object came with); SecurityException without
     *  BLUETOOTH_CONNECT. */
    static String name(BluetoothDevice device, String fallback) {
        enforceConnect("getName");
        synchronized (sLock) {
            Remote r = sRemotes.get(device.getAddress());
            return r != null && r.name != null ? r.name : fallback;
        }
    }

    /** AOSP getBluetoothClass: the class discovery learned, else `fallback`. */
    static BluetoothClass bluetoothClass(BluetoothDevice device, BluetoothClass fallback) {
        if (!sHost.canConnect()) return fallback;  // as before this service
        synchronized (sLock) {
            Remote r = sRemotes.get(device.getAddress());
            return r != null && r.type != BluetoothDevice.DEVICE_TYPE_UNKNOWN
                    ? new BluetoothClass(r.classOfDevice) : fallback;
        }
    }

    /** AOSP getType: CLASSIC for a device discovery found, else `fallback`. */
    static int type(BluetoothDevice device, int fallback) {
        if (!sHost.canConnect()) return fallback;  // as before this service
        synchronized (sLock) {
            Remote r = sRemotes.get(device.getAddress());
            return r != null && r.type != BluetoothDevice.DEVICE_TYPE_UNKNOWN ? r.type : fallback;
        }
    }

    // ---- helpers ----------------------------------------------------------------

    private static void enforceConnect(String what) {
        if (!sHost.canConnect()) throw HostBluetooth.denied(HostBluetooth.PERM_CONNECT, what);
    }

    /** The record of `address`, made when there is none; under sLock. */
    private static Remote remote(String address) {
        Remote r = sRemotes.get(address);
        if (r == null) {
            r = new Remote();
            sRemotes.put(address, r);
        }
        return r;
    }

    private static ParcelUuid[] parseUuids(String[] text) {
        if (text == null) return null;
        ParcelUuid[] out = new ParcelUuid[text.length];
        for (int i = 0; i < text.length; i++) out[i] = ParcelUuid.fromString(text[i]);
        return out;
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static void start(String name, Runnable work) {
        Thread t = new Thread(work, name);
        t.setDaemon(true);
        t.start();
    }
}
