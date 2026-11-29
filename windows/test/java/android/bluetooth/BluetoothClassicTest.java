// BluetoothClassicTest -- classic discovery, bonding and SDP (BluetoothClassicService, through
// BluetoothAdapter and BluetoothDevice) over a stand-in for Windows' Bluetooth and the app's permissions
// (BluetoothClassicService.Host), on a plain JVM: the broadcasts in a device's order with their extras
// (DISCOVERY_STARTED, FOUND, NAME_CHANGED, DISCOVERY_FINISHED; BOND_STATE_CHANGED BONDING -> BONDED or
// NONE with the reason; UUID), cancel, the permission and location rules, what a found device reports,
// a live bond state, cached and fresh service UUIDs. removeBond is refused (BLUETOOTH_PRIVILEGED) and
// unpairs nothing: the Host has no way to unpair at all. A pairing call that throws still ends in
// BOND_NONE with a reason. The queries that answered before the service (getBondState, getType,
// getUuids, isDiscovering, cancelDiscovery) answer as before without the permission. Windows' paired
// list is read at most once per sBondedTtlMs. No radio is touched: nothing here pairs.
package android.bluetooth;

import android.content.Intent;
import android.os.ParcelUuid;
import android.os.Parcelable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class BluetoothClassicTest {
    static int failures;

    static void check(String what, Object got, Object want) {
        boolean ok = want == null ? got == null : want.equals(got);
        System.out.println((ok ? "  ok   " : "  FAIL ") + what + ": " + got + (ok ? "" : " (want " + want + ")"));
        if (!ok) failures++;
    }

    static final String DONGLE = "00:1D:A5:00:00:01", SPEAKER = "11:22:33:44:55:66", PAIRED = "AA:BB:CC:DD:EE:FF";
    static final String SPP = "00001101-0000-1000-8000-00805f9b34fb", A2DP = "0000110b-0000-1000-8000-00805f9b34fb";

    /** The world outside the process. */
    static final class FakeHost implements BluetoothClassicService.Host {
        boolean enabled = true, scan = true, connect = true, location = true;
        final List<String[]> inquiries = new ArrayList<>();  // each call's answer, in turn; then nothing
        int inquiryCalls, lastUnits;
        CountDownLatch inquiryGate;                         // when set, an inquiry waits for it
        final List<String> bonded = Collections.synchronizedList(new ArrayList<>(List.of(PAIRED)));
        int pairResult;
        boolean pairThrows;
        CountDownLatch pairGate;
        int bondedCalls, installedCalls;
        String[] installed = {SPP};
        String[] sdp = {SPP, A2DP};
        long sdpDelayMs;
        final List<Intent> sent = Collections.synchronizedList(new ArrayList<>());

        @Override public boolean enabled() { return enabled; }
        @Override public boolean canScan() { return scan; }
        @Override public boolean canConnect() { return connect; }
        @Override public boolean scanResultsAllowed() { return location; }
        @Override public String[] inquiry(int units) {
            lastUnits = units;
            await(inquiryGate);
            int i = inquiryCalls++;
            return i < inquiries.size() ? inquiries.get(i) : new String[0];
        }
        @Override public String[] bonded() {
            bondedCalls++;
            return bonded.toArray(new String[0]);
        }
        @Override public int pair(String address) {
            await(pairGate);
            if (pairThrows) throw new IllegalStateException("the pairing call failed");
            if (pairResult == 0) bonded.add(address);
            return pairResult;
        }
        @Override public String[] installedServices(String address) {
            installedCalls++;
            return bonded.contains(address) ? installed : null;
        }
        @Override public String[] sdpServices(String address) {
            if (sdpDelayMs > 0) {
                try { Thread.sleep(sdpDelayMs); } catch (InterruptedException ignored) {}
            }
            return sdp;
        }
        @Override public void sendBroadcast(Intent intent) {
            synchronized (sent) {
                sent.add(intent);
                sent.notifyAll();
            }
        }

        static void await(CountDownLatch gate) {
            try {
                if (gate != null) gate.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
        }

        /** Waits until a broadcast of `action` has been sent `count` times. */
        boolean waitFor(String action, int count) throws InterruptedException {
            long end = System.currentTimeMillis() + 10000;
            synchronized (sent) {
                while (count(action) < count) {
                    long left = end - System.currentTimeMillis();
                    if (left <= 0) return false;
                    sent.wait(left);
                }
            }
            return true;
        }

        int count(String action) {
            synchronized (sent) {
                int n = 0;
                for (Intent i : sent) if (action.equals(i.getAction())) n++;
                return n;
            }
        }

        /** The broadcasts' actions, short ("FOUND", "BOND_STATE_CHANGED 11"...). */
        String actions() {
            StringBuilder sb = new StringBuilder();
            synchronized (sent) {
                for (Intent i : sent) {
                    if (sb.length() > 0) sb.append(", ");
                    String a = i.getAction();
                    sb.append(a.substring(a.lastIndexOf('.') + 1));
                    if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(a)) {
                        sb.append(' ').append(i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, 0));
                    }
                }
            }
            return sb.toString();
        }

        List<Intent> of(String action) {
            List<Intent> out = new ArrayList<>();
            synchronized (sent) {
                for (Intent i : sent) if (action.equals(i.getAction())) out.add(i);
            }
            return out;
        }
    }

    static String address(Intent i) {
        BluetoothDevice d = (BluetoothDevice) i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
        return d == null ? null : d.getAddress();
    }

    static String uuids(Parcelable[] p) {
        if (p == null) return "null";
        StringBuilder sb = new StringBuilder();
        for (Parcelable u : p) sb.append(sb.length() > 0 ? " " : "").append(((ParcelUuid) u).getUuid());
        return sb.toString();
    }

    static FakeHost fresh() {
        FakeHost h = new FakeHost();
        BluetoothClassicService.sHost = h;
        return h;
    }

    public static void main(String[] args) throws Exception {
        BluetoothClassicService.sInquiries = 3;
        BluetoothClassicService.sInquiryUnits = 2;
        BluetoothClassicService.sUuidWaitMs = 300;
        BluetoothClassicService.sBondedTtlMs = 0;  // every check reads the stand-in's paired list
        BluetoothAdapter adapter = new BluetoothAdapter();

        System.out.println("discovery");
        FakeHost h = fresh();
        h.inquiries.add(new String[] {DONGLE, "", "7936"});                       // heard, its name not yet
        h.inquiries.add(new String[] {DONGLE, "OBDII", "7936", SPEAKER, "Speaker", "2360344"});
        h.inquiries.add(new String[] {SPEAKER, "Speaker", "2360344"});
        h.inquiryGate = new CountDownLatch(1);
        check("startDiscovery", adapter.startDiscovery(), true);
        check("isDiscovering while it runs", adapter.isDiscovering(), true);
        check("a second start while running", adapter.startDiscovery(), true);
        h.inquiryGate.countDown();
        check("finished", h.waitFor(BluetoothAdapter.ACTION_DISCOVERY_FINISHED, 1), true);
        check("broadcasts in order", h.actions(), "DISCOVERY_STARTED, FOUND, NAME_CHANGED, FOUND, DISCOVERY_FINISHED");
        check("one inquiry per round, of the round's length", h.inquiryCalls + " x " + h.lastUnits, "3 x 2");
        check("isDiscovering after", adapter.isDiscovering(), false);
        Intent found = h.of(BluetoothDevice.ACTION_FOUND).get(0);
        check("FOUND's device", address(found), DONGLE);
        check("FOUND's class", found.getParcelableExtra(BluetoothDevice.EXTRA_CLASS), new BluetoothClass(7936));
        check("FOUND before the name is known has none", found.getStringExtra(BluetoothDevice.EXTRA_NAME), null);
        Intent named = h.of(BluetoothDevice.ACTION_NAME_CHANGED).get(0);
        check("NAME_CHANGED", address(named) + " " + named.getStringExtra(BluetoothDevice.EXTRA_NAME),
                DONGLE + " OBDII");
        check("the second FOUND has its name",
                h.of(BluetoothDevice.ACTION_FOUND).get(1).getStringExtra(BluetoothDevice.EXTRA_NAME), "Speaker");
        BluetoothDevice dongle = adapter.getRemoteDevice(DONGLE);
        check("a found device's name, by address", dongle.getName(), "OBDII");
        check("its class", dongle.getBluetoothClass(), new BluetoothClass(7936));
        check("its type", dongle.getType(), BluetoothDevice.DEVICE_TYPE_CLASSIC);
        check("an unknown device has no name", adapter.getRemoteDevice("01:02:03:04:05:06").getName(), null);

        System.out.println("cancel");
        h = fresh();
        h.inquiries.add(new String[] {DONGLE, "OBDII", "7936"});
        h.inquiryGate = new CountDownLatch(1);
        adapter.startDiscovery();
        check("STARTED", h.waitFor(BluetoothAdapter.ACTION_DISCOVERY_STARTED, 1), true);
        check("cancelDiscovery", adapter.cancelDiscovery(), true);
        check("FINISHED at once", h.count(BluetoothAdapter.ACTION_DISCOVERY_FINISHED), 1);
        check("not discovering", adapter.isDiscovering(), false);
        h.inquiryGate.countDown();
        Thread.sleep(200);
        check("the cancelled inquiry's devices are dropped", h.actions(), "DISCOVERY_STARTED, DISCOVERY_FINISHED");
        check("cancel when not discovering", adapter.cancelDiscovery(), true);
        check("no second FINISHED", h.count(BluetoothAdapter.ACTION_DISCOVERY_FINISHED), 1);

        System.out.println("a radio that cannot inquire");
        h = fresh();
        h.inquiries.add(null);
        adapter.startDiscovery();
        check("FINISHED after the failed inquiry", h.waitFor(BluetoothAdapter.ACTION_DISCOVERY_FINISHED, 1), true);
        check("one inquiry tried", h.inquiryCalls, 1);

        System.out.println("permissions");
        h = fresh();
        h.location = false;
        check("no location: false, nothing sent", adapter.startDiscovery() + " " + h.sent.size(), "false 0");
        h.scan = false;
        check("no BLUETOOTH_SCAN", threw(adapter::startDiscovery), "SecurityException");
        check("no BLUETOOTH_SCAN: cancel answers false, as before", threw(adapter::cancelDiscovery), "false");
        check("no BLUETOOTH_SCAN: isDiscovering false, as before", threw(adapter::isDiscovering), "false");
        h.connect = false;
        check("no BLUETOOTH_CONNECT: getName", threw(() -> adapter.getRemoteDevice(DONGLE).getName()),
                "SecurityException");
        check("no BLUETOOTH_CONNECT: createBond", threw(() -> adapter.getRemoteDevice(DONGLE).createBond()),
                "SecurityException");
        check("no BLUETOOTH_CONNECT: fetchUuidsWithSdp",
                threw(() -> adapter.getRemoteDevice(DONGLE).fetchUuidsWithSdp()), "SecurityException");
        // What answered before the service answers as before, and nothing learned is passed on.
        check("no BLUETOOTH_CONNECT: getBondState as before",
                threw(() -> adapter.getRemoteDevice(PAIRED).getBondState()), "" + BluetoothDevice.BOND_NONE);
        check("no BLUETOOTH_CONNECT: getType as before",
                threw(() -> adapter.getRemoteDevice(DONGLE).getType()), "" + BluetoothDevice.DEVICE_TYPE_UNKNOWN);
        check("no BLUETOOTH_CONNECT: getBluetoothClass as before",
                threw(() -> adapter.getRemoteDevice(DONGLE).getBluetoothClass()), "null");
        check("no BLUETOOTH_CONNECT: getUuids as before", threw(() -> adapter.getRemoteDevice(PAIRED).getUuids()),
                "null");
        check("  and Windows was not asked", h.bondedCalls + " " + h.installedCalls, "0 0");
        h.enabled = false;
        h.scan = h.connect = true;
        check("adapter off: startDiscovery", adapter.startDiscovery(), false);
        check("adapter off: createBond", adapter.getRemoteDevice(DONGLE).createBond(), false);
        check("adapter off: getUuids", adapter.getRemoteDevice(PAIRED).getUuids(), null);

        System.out.println("bonding");
        h = fresh();
        h.pairGate = new CountDownLatch(1);
        h.inquiryGate = new CountDownLatch(1);
        adapter.startDiscovery();
        check("bond state before", dongle.getBondState(), BluetoothDevice.BOND_NONE);
        check("createBond", dongle.createBond(), true);
        check("discovery cancelled by it", adapter.isDiscovering(), false);
        check("BONDING sent", h.waitFor(BluetoothDevice.ACTION_BOND_STATE_CHANGED, 1), true);
        check("getBondState while Windows asks the user", dongle.getBondState(), BluetoothDevice.BOND_BONDING);
        check("createBond while bonding", dongle.createBond(), true);
        check("fetchUuidsWithSdp while bonding waits for the bond's", dongle.fetchUuidsWithSdp(), true);
        h.pairGate.countDown();
        h.inquiryGate.countDown();
        check("BONDED sent", h.waitFor(BluetoothDevice.ACTION_BOND_STATE_CHANGED, 2), true);
        check("bond order: BONDING, SDP's UUID, BONDED", h.actions().replaceAll("DISCOVERY_\\w+, ", ""),
                "BOND_STATE_CHANGED 11, UUID, BOND_STATE_CHANGED 12");
        Intent bonded = h.of(BluetoothDevice.ACTION_BOND_STATE_CHANGED).get(1);
        check("BONDED's previous state", bonded.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, 0),
                BluetoothDevice.BOND_BONDING);
        check("BONDED's device", address(bonded), DONGLE);
        check("the bond's UUIDs", uuids(h.of(BluetoothDevice.ACTION_UUID).get(0)
                .getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID)), SPP + " " + A2DP);
        check("getBondState after", dongle.getBondState(), BluetoothDevice.BOND_BONDED);
        check("getUuids after", uuids(dongle.getUuids()), SPP + " " + A2DP);
        check("createBond on a bonded device", dongle.createBond(), false);

        h = fresh();
        h.pairResult = BluetoothDevice.UNBOND_REASON_AUTH_CANCELED;
        BluetoothDevice speaker = adapter.getRemoteDevice(SPEAKER);
        check("createBond (the user cancels)", speaker.createBond(1), true);
        check("BOND_NONE sent", h.waitFor(BluetoothDevice.ACTION_BOND_STATE_CHANGED, 2), true);
        Intent none = h.of(BluetoothDevice.ACTION_BOND_STATE_CHANGED).get(1);
        check("BOND_NONE, previous, reason", none.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, 0) + " "
                + none.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, 0) + " "
                + none.getIntExtra(BluetoothDevice.EXTRA_UNBOND_REASON, 0), "10 11 3");
        check("no UUID after a failed bond", h.count(BluetoothDevice.ACTION_UUID), 0);
        check("not bonded", speaker.getBondState(), BluetoothDevice.BOND_NONE);

        System.out.println("an LE scan's device");
        h = fresh();
        BluetoothDevice le = new BluetoothDevice("C0:11:22:33:44:55", "Band", BluetoothDevice.DEVICE_TYPE_LE, false);
        check("createBond of an LE-only device: false, as before", le.createBond(), false);
        Thread.sleep(100);
        check("  nothing sent, nothing paired", h.sent.size() + " " + h.bonded.size(), "0 1");

        System.out.println("a pairing call that throws");
        h = fresh();
        h.pairThrows = true;
        BluetoothDevice flaky = adapter.getRemoteDevice("01:02:03:04:05:08");
        check("createBond", flaky.createBond(), true);
        check("BONDING then NONE sent", h.waitFor(BluetoothDevice.ACTION_BOND_STATE_CHANGED, 2), true);
        Intent failed = h.of(BluetoothDevice.ACTION_BOND_STATE_CHANGED).get(1);
        check("BONDING -> NONE, AUTH_FAILED", failed.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, 0) + " "
                + failed.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, 0) + " "
                + failed.getIntExtra(BluetoothDevice.EXTRA_UNBOND_REASON, 0), "11 10 1");
        Thread.sleep(100);
        check("not left BONDING", flaky.getBondState(), BluetoothDevice.BOND_NONE);
        check("a new createBond is taken", flaky.createBond(), true);
        check("  and ends too", h.waitFor(BluetoothDevice.ACTION_BOND_STATE_CHANGED, 4), true);

        System.out.println("removeBond (BLUETOOTH_PRIVILEGED: never unpairs)");
        h = fresh();
        BluetoothDevice paired = adapter.getRemoteDevice(PAIRED);
        check("removeBond of a device not bonded", speaker.removeBond(), false);
        check("removeBond of a device Windows has paired", paired.removeBond(), false);
        check("removeBond of the device the app paired", dongle.removeBond(), false);
        Thread.sleep(200);
        check("no broadcast: nothing changed", h.sent.size(), 0);
        check("still paired in Windows", h.bonded.contains(PAIRED) + " " + paired.getBondState(),
                "true " + BluetoothDevice.BOND_BONDED);
        h.enabled = false;
        check("removeBond without the adapter on", paired.removeBond(), false);
        h.enabled = true;

        System.out.println("the paired list is read at most once per TTL");
        h = fresh();
        BluetoothClassicService.sBondedTtlMs = 60000;
        paired.getBondState();  // may reuse what an earlier check read; read again below
        int before = h.bondedCalls;
        for (int i = 0; i < 100; i++) paired.getBondState();
        check("100 getBondState calls, at most one read", h.bondedCalls - before <= 1, true);
        h.installedCalls = 0;
        BluetoothDevice stranger = adapter.getRemoteDevice("01:02:03:04:05:09");
        for (int i = 0; i < 10; i++) stranger.getUuids();
        check("getUuids of an unpaired device does not ask Windows", h.installedCalls, 0);
        BluetoothClassicService.sBondedTtlMs = 0;

        System.out.println("service UUIDs");
        h = fresh();
        BluetoothDevice other = adapter.getRemoteDevice("AA:BB:CC:DD:EE:00");
        h.bonded.add(other.getAddress());
        check("a paired device's installed services", uuids(other.getUuids()), SPP);
        check("an unpaired, never queried device", adapter.getRemoteDevice("01:02:03:04:05:07").getUuids(), null);
        check("fetchUuidsWithSdp", other.fetchUuidsWithSdp(), true);
        check("UUID sent", h.waitFor(BluetoothDevice.ACTION_UUID, 1), true);
        Intent uuid = h.of(BluetoothDevice.ACTION_UUID).get(0);
        check("UUID's device and UUIDs", address(uuid) + " "
                + uuids(uuid.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID)), other.getAddress() + " " + SPP
                + " " + A2DP);
        check("cached after", uuids(other.getUuids()), SPP + " " + A2DP);

        h = fresh();
        h.sdpDelayMs = 700;
        h.sdp = new String[] {SPP};
        BluetoothDevice slow = adapter.getRemoteDevice("AA:BB:CC:DD:EE:01");
        slow.fetchUuidsWithSdp();
        check("a slow SDP: UUID with the cache first", h.waitFor(BluetoothDevice.ACTION_UUID, 1), true);
        check("  nothing cached", h.of(BluetoothDevice.ACTION_UUID).get(0)
                .getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID), null);
        check("  then again with what SDP found", h.waitFor(BluetoothDevice.ACTION_UUID, 2)
                && uuids(h.of(BluetoothDevice.ACTION_UUID).get(1)
                        .getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID)).equals(SPP), true);

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    interface Call { Object run() throws Exception; }

    static String threw(Call c) {
        try {
            return String.valueOf(c.run());  // what it answered
        } catch (Exception e) {
            return e.getClass().getSimpleName();
        }
    }
}
