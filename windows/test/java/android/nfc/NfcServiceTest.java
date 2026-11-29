// NfcServiceTest -- NFC over a contactless card reader on the PC (NfcService, through NfcAdapter, Tag and
// android.nfc.tech) over a stand-in for PC/SC and the app's activities (NfcService.Host), on a plain JVM:
// which readers are contactless (HostNfc.isContactless), what an ATR makes a card (NfcB + IsoDep for a
// Calypso card such as Rav-Kav, NfcA + IsoDep, a MIFARE storage card, a contact card that is no tag), the
// adapter only while a reader is plugged in, reader mode (its callback, the technology flags, only the
// resumed activity), IsoDep's APDUs through the reader (UID by GET DATA, connect first, TagLostException
// once the card left), foreground dispatch (TECH then TAG, the catch-all) and the manifest's activities
// (its tech lists, nothing while the app is not on screen). No reader is touched.
package android.nfc;

import android.app.PendingIntent;
import android.content.Intent;
import android.content.IntentFilter;
import android.nfc.tech.IsoDep;
import android.nfc.tech.NfcA;
import android.nfc.tech.NfcB;

import com.macapk.loader.HostNfc;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

public class NfcServiceTest {
    static int failures;

    static void check(String what, Object got, Object want) {
        boolean ok = want == null ? got == null : want.equals(got);
        System.out.println((ok ? "  ok   " : "  FAIL ") + what + ": " + got + (ok ? "" : " (want " + want + ")"));
        if (!ok) failures++;
    }

    static String hex(byte[] b) {
        if (b == null) return "null";
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02X", x & 0xFF));
        return s.toString();
    }

    static byte[] bytes(String hex) {
        hex = hex.replace(" ", "");
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        return out;
    }

    // A Calypso card (ISO 14443-B) as an ACR122U reports it: PC/SC part 3, ATQB's application data
    // 00 00 00 00, protocol info 33 81 81, MBLI 0.
    static final String CALYPSO_ATR = "3B 88 80 01 00 00 00 00 33 81 81 00 3A";
    static final String DESFIRE_ATR = "3B 81 80 01 80 80";  // ISO 14443-4 type A, historical byte 80
    static final String MIFARE_1K_ATR = "3B 8F 80 01 80 4F 0C A0 00 00 03 06 03 00 01 00 00 00 00 6A";
    static final String CONTACT_ATR = "3B 9F 95 81 31 FE 9F 00 66 46 53 05 10 00 11 71 DF 00 00 00 00 00 02";
    static final String READER = "ACS ACR122 0";
    static final String SELECT = "00 A4 04 00 08 31 54 49 43 2E 49 43 41";  // Calypso's 1TIC.ICA
    static final String SELECT_RESPONSE = "6F 22 84 08 31 54 49 43 2E 49 43 41 90 00";
    static final String UID = "1A2B3C4D";

    /** PC/SC and the app's side. */
    static final class FakeHost implements NfcService.Host {
        final Object lock = new Object();
        final List<String> readers = new ArrayList<>();
        final Map<String, String> atrs = new HashMap<>();  // reader -> ATR of the card in it
        final Map<String, String> apdus = new HashMap<>();
        final Map<Long, String> handles = new HashMap<>();
        long nextHandle = 100;
        int connects;
        int protocol = 2;                                    // SCARD_PROTOCOL_T1; T0 is 1
        final List<String> sentApdus = Collections.synchronizedList(new ArrayList<>());
        Object resumed;
        final LinkedBlockingQueue<Intent> sent = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<String> started = new LinkedBlockingQueue<>();
        final Map<String, List<Object[]>> manifest = new HashMap<>();

        void insert(String reader, String atr) {
            synchronized (lock) {
                atrs.put(reader, atr);
                lock.notifyAll();
            }
        }

        void remove(String reader) {
            synchronized (lock) {
                atrs.remove(reader);
                lock.notifyAll();
            }
        }

        int state(String reader) {
            return atrs.containsKey(reader) ? NfcService.STATE_PRESENT : NfcService.STATE_EMPTY;
        }

        @Override public String[] readers() {
            synchronized (lock) {
                return readers.toArray(new String[0]);
            }
        }
        @Override public int[] waitChange(String[] rs, int[] known, int timeoutMs) {
            long end = System.currentTimeMillis() + timeoutMs;
            synchronized (lock) {
                for (;;) {
                    int[] now = new int[rs.length];
                    boolean changed = false;
                    for (int i = 0; i < rs.length; i++) {
                        if (!readers.contains(rs[i])) return null;
                        now[i] = state(rs[i]);
                        if (now[i] != known[i]) {
                            changed = true;
                            now[i] |= NfcService.STATE_CHANGED;
                        }
                    }
                    long left = end - System.currentTimeMillis();
                    if (changed || left <= 0) return now;
                    try { lock.wait(left); } catch (InterruptedException e) { return null; }
                }
            }
        }
        @Override public long[] connect(String reader) {
            synchronized (lock) {
                if (!atrs.containsKey(reader)) return null;
                connects++;
                long h = nextHandle++;
                handles.put(h, reader);
                return new long[] {h, protocol};
            }
        }
        @Override public byte[] status(long handle) {
            synchronized (lock) {
                String reader = handles.get(handle);
                String atr = reader != null ? atrs.get(reader) : null;
                if (atr == null) return null;
                byte[] a = bytes(atr);
                byte[] out = new byte[a.length + 1];
                out[0] = 6;
                System.arraycopy(a, 0, out, 1, a.length);
                return out;
            }
        }
        @Override public byte[] transmit(long handle, int protocol, byte[] apdu) {
            synchronized (lock) {
                String reader = handles.get(handle);
                if (reader == null || !atrs.containsKey(reader)) return null;
            }
            String key = hex(apdu);
            sentApdus.add(key);
            if (key.equals("FFCA000000")) return bytes(UID + "9000");
            String r = apdus.get(key);
            return bytes(r != null ? r : "6D00");
        }
        @Override public void disconnect(long handle) {
            synchronized (lock) {
                handles.remove(handle);
            }
        }
        @Override public Object resumedActivity() { return resumed; }
        @Override public void send(PendingIntent pi, Intent fillIn) { sent.add(fillIn); }
        @Override public List<Object[]> manifestActivities(String action) {
            List<Object[]> l = manifest.get(action);
            return l != null ? l : new ArrayList<>();
        }
        @Override public void startActivity(String className, Intent intent) {
            started.add(className + " " + intent.getAction());
        }
    }

    static FakeHost fresh() {
        NfcService.reset();
        FakeHost h = new FakeHost();
        NfcService.sHost = h;
        NfcService.sWaitMs = 50;
        NfcService.sIdleMs = 50;
        NfcService.sReaderTtlMs = 0;
        return h;
    }

    public static void main(String[] args) throws Exception {
        readers();
        atrs();
        adapter();
        readerMode();
        flags();
        foreground();
        manifest();
        alreadyPresent();
        t0();
        contactReader();
        NfcService.reset();
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void readers() {
        System.out.println("contactless readers:");
        check("ACR122U", HostNfc.isContactless("ACS ACR122 0"), true);
        check("ACR1252 PICC", HostNfc.isContactless("ACS ACR1252 1S CL Reader PICC 0"), true);
        check("ACR1252 SAM slot", HostNfc.isContactless("ACS ACR1252 1S CL Reader SAM 0"), false);
        check("OMNIKEY 5422 CL", HostNfc.isContactless("HID Global OMNIKEY 5422CL Smartcard Reader 0"), true);
        check("a laptop's contact reader", HostNfc.isContactless("Alcor Micro USB Smart Card Reader 0"), false);
        check("Windows Hello", HostNfc.isContactless("Windows Hello for Business 1"), false);
        check("TPM virtual smart card", HostNfc.isContactless("Microsoft Virtual Smart Card 0"), false);
        check("null", HostNfc.isContactless(null), false);
    }

    static void atrs() {
        System.out.println("ATRs:");
        NfcService.Atr b = NfcService.parseAtr(bytes(CALYPSO_ATR));
        check("Calypso: techs", b == null ? null : Arrays.toString(b.techs),
                "[android.nfc.tech.NfcB, android.nfc.tech.IsoDep]");
        check("Calypso: protocol info", b == null ? null : hex(b.extras[0].getByteArray("protinfo")), "338181");
        NfcService.Atr a = NfcService.parseAtr(bytes(DESFIRE_ATR));
        check("DESFire: techs", a == null ? null : Arrays.toString(a.techs),
                "[android.nfc.tech.NfcA, android.nfc.tech.IsoDep]");
        check("DESFire: historical bytes", a == null ? null : hex(a.extras[1].getByteArray("histbytes")), "80");
        check("DESFire: SAK", a == null ? null : (int) a.extras[0].getShort("sak"), 0x20);
        NfcService.Atr m = NfcService.parseAtr(bytes(MIFARE_1K_ATR));
        check("MIFARE 1K: techs", m == null ? null : Arrays.toString(m.techs), "[android.nfc.tech.NfcA]");
        check("MIFARE 1K: SAK", m == null ? null : (int) m.extras[0].getShort("sak"), 0x08);
        check("a contact card is no tag", NfcService.parseAtr(bytes(CONTACT_ATR)), null);
        check("a short ATR", NfcService.parseAtr(bytes("3B 88")), null);
    }

    static void adapter() {
        System.out.println("adapter:");
        FakeHost h = fresh();
        check("no reader: no adapter", NfcAdapter.getDefaultAdapter(null), null);
        h.readers.add(READER);
        NfcAdapter adapter = NfcAdapter.getDefaultAdapter(null);
        check("a reader: an adapter", adapter != null, true);
        check("enabled", adapter != null && adapter.isEnabled(), true);
        check("NfcManager answers it", new NfcManager().getDefaultAdapter() == adapter, true);
        h.readers.clear();
        check("unplugged: disabled", adapter != null && adapter.isEnabled(), false);
    }

    static void readerMode() throws Exception {
        System.out.println("reader mode:");
        FakeHost h = fresh();
        h.readers.add(READER);
        h.apdus.put(hex(bytes(SELECT)), hex(bytes(SELECT_RESPONSE)));
        Object activity = new Object();
        h.resumed = activity;
        LinkedBlockingQueue<Tag> tags = new LinkedBlockingQueue<>();
        LinkedBlockingQueue<String> results = new LinkedBlockingQueue<>();
        NfcAdapter adapter = NfcAdapter.getDefaultAdapter(null);
        NfcService.setReaderMode(activity, tag -> {
            tags.add(tag);
            // What an app does inside onTagDiscovered.
            IsoDep iso = IsoDep.get(tag);
            try {
                try {
                    iso.transceive(bytes(SELECT));
                    results.add("no exception before connect");
                } catch (IllegalStateException e) {
                    results.add("connect first");
                }
                iso.connect();
                results.add(hex(iso.transceive(bytes(SELECT))));
            } catch (IOException e) {
                results.add("IOException " + e);
            }
        }, NfcAdapter.FLAG_READER_NFC_A | NfcAdapter.FLAG_READER_NFC_B | NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK);
        h.insert(READER, CALYPSO_ATR);
        Tag tag = tags.poll(5, TimeUnit.SECONDS);
        check("the callback got a tag", tag != null, true);
        if (tag == null) return;
        check("UID by GET DATA", hex(tag.getId()), UID);
        check("tech list", Arrays.toString(tag.getTechList()), "[android.nfc.tech.NfcB, android.nfc.tech.IsoDep]");
        check("transceive before connect", results.poll(5, TimeUnit.SECONDS), "connect first");
        check("SELECT through the reader", results.poll(5, TimeUnit.SECONDS), hex(bytes(SELECT_RESPONSE)));
        check("the APDU reached the reader", h.sentApdus.contains(hex(bytes(SELECT))), true);
        IsoDep iso = IsoDep.get(tag);
        check("IsoDep max transceive", iso.getMaxTransceiveLength(), 261);
        check("IsoDep hi-layer response (B)", iso.getHiLayerResponse() != null, true);
        check("IsoDep historical bytes (B)", iso.getHistoricalBytes(), null);
        NfcB nb = NfcB.get(tag);
        check("NfcB application data", nb == null ? null : hex(nb.getApplicationData()), "00000000");
        check("NfcA.get on a B card", NfcA.get(tag), null);
        iso.connect();
        check("connected", iso.isConnected(), true);
        iso.setTimeout(3000);
        check("timeout kept", iso.getTimeout(), 3000);
        try {
            nb.connect();
            nb.transceive(new byte[] {0x05, 0x00, 0x00});
            check("raw NfcB frame", "no exception", "IOException");
        } catch (TagLostException e) {
            check("raw NfcB frame", "TagLostException", "IOException");
        } catch (IOException e) {
            check("raw NfcB frame", "IOException", "IOException");
        }
        h.remove(READER);
        waitFor(() -> !iso.isConnected());
        check("removed: not connected", iso.isConnected(), false);
        try {
            iso.transceive(bytes(SELECT));
            check("removed: transceive", "no exception", "TagLostException");
        } catch (TagLostException e) {
            check("removed: transceive", "TagLostException", "TagLostException");
        }
        try {
            IsoDep.get(tag).connect();
            check("removed: connect", "no exception", "TagLostException");
        } catch (TagLostException e) {
            check("removed: connect", "TagLostException", "TagLostException");
        }
        // Again: a second tap is a second tag.
        h.insert(READER, CALYPSO_ATR);
        check("a second tap", tags.poll(5, TimeUnit.SECONDS) != null, true);
        results.poll(5, TimeUnit.SECONDS);
        results.poll(5, TimeUnit.SECONDS);
        h.remove(READER);
        // Paused: the callback is the resumed activity's only.
        h.resumed = null;
        Thread.sleep(200);
        h.insert(READER, CALYPSO_ATR);
        check("not resumed: nothing", tags.poll(500, TimeUnit.MILLISECONDS), null);
        h.remove(READER);
        h.resumed = activity;
        NfcService.clearReaderMode(activity);
        Thread.sleep(200);
        h.insert(READER, CALYPSO_ATR);
        check("disabled: nothing", tags.poll(500, TimeUnit.MILLISECONDS), null);
        h.remove(READER);
        // A contact card in the reader is no tag.
        NfcService.setReaderMode(activity, tags::add, NfcAdapter.FLAG_READER_NFC_A | NfcAdapter.FLAG_READER_NFC_B);
        Thread.sleep(200);
        h.insert(READER, CONTACT_ATR);
        check("a contact card: nothing", tags.poll(500, TimeUnit.MILLISECONDS), null);
        h.remove(READER);
        check("adapter still there", adapter != null, true);
    }

    static void flags() throws Exception {
        System.out.println("reader mode flags:");
        FakeHost h = fresh();
        h.readers.add(READER);
        Object activity = new Object();
        h.resumed = activity;
        LinkedBlockingQueue<Tag> tags = new LinkedBlockingQueue<>();
        NfcAdapter.getDefaultAdapter(null);
        NfcService.setReaderMode(activity, tags::add, NfcAdapter.FLAG_READER_NFC_A);
        h.insert(READER, CALYPSO_ATR);
        check("NFC-A only: a B card is not found", tags.poll(500, TimeUnit.MILLISECONDS), null);
        h.remove(READER);
        Thread.sleep(200);
        h.insert(READER, DESFIRE_ATR);
        Tag a = tags.poll(5, TimeUnit.SECONDS);
        check("NFC-A only: an A card is", a == null ? null : Arrays.toString(a.getTechList()),
                "[android.nfc.tech.NfcA, android.nfc.tech.IsoDep]");
        check("its historical bytes", a == null ? null : hex(IsoDep.get(a).getHistoricalBytes()), "80");
        h.remove(READER);
    }

    static void foreground() throws Exception {
        System.out.println("foreground dispatch:");
        FakeHost h = fresh();
        h.readers.add(READER);
        Object activity = new Object();
        h.resumed = activity;
        NfcAdapter.getDefaultAdapter(null);
        NfcService.setForegroundDispatch(activity, null, new IntentFilter[] {
                new IntentFilter(NfcAdapter.ACTION_TECH_DISCOVERED)},
                new String[][] {{"android.nfc.tech.IsoDep"}});
        h.insert(READER, CALYPSO_ATR);
        Intent i = h.sent.poll(5, TimeUnit.SECONDS);
        check("TECH_DISCOVERED", i == null ? null : i.getAction(), NfcAdapter.ACTION_TECH_DISCOVERED);
        Tag t = i == null ? null : (Tag) i.getParcelableExtra(NfcAdapter.EXTRA_TAG);
        check("EXTRA_TAG", t == null ? null : hex(t.getId()), UID);
        check("EXTRA_ID", i == null ? null : hex(i.getByteArrayExtra(NfcAdapter.EXTRA_ID)), UID);
        check("no activity started", h.started.poll(200, TimeUnit.MILLISECONDS), null);
        h.remove(READER);
        // A tech list the card does not meet, and no TAG filter: nothing.
        NfcService.setForegroundDispatch(activity, null, new IntentFilter[] {
                new IntentFilter(NfcAdapter.ACTION_TECH_DISCOVERED)},
                new String[][] {{"android.nfc.tech.MifareClassic"}});
        Thread.sleep(200);
        h.insert(READER, CALYPSO_ATR);
        check("unmatched: nothing", h.sent.poll(500, TimeUnit.MILLISECONDS), null);
        h.remove(READER);
        // The catch-all: no filters, no tech lists.
        NfcService.setForegroundDispatch(activity, null, null, null);
        Thread.sleep(200);
        h.insert(READER, CALYPSO_ATR);
        i = h.sent.poll(5, TimeUnit.SECONDS);
        check("catch-all: TAG_DISCOVERED", i == null ? null : i.getAction(), NfcAdapter.ACTION_TAG_DISCOVERED);
        h.remove(READER);
        NfcService.clearForegroundDispatch(activity);
    }

    static void manifest() throws Exception {
        System.out.println("manifest dispatch:");
        FakeHost h = fresh();
        h.readers.add(READER);
        h.manifest.put(NfcAdapter.ACTION_TECH_DISCOVERED, new ArrayList<>(List.of(
                new Object[] {"app.MifareActivity", new String[][] {{"android.nfc.tech.MifareClassic"}}},
                new Object[] {"app.CardActivity", new String[][] {{"android.nfc.tech.NfcB", "android.nfc.tech.IsoDep"}}})));
        h.manifest.put(NfcAdapter.ACTION_TAG_DISCOVERED, new ArrayList<>(List.<Object[]>of(
                new Object[] {"app.MainActivity", null})));
        NfcAdapter.getDefaultAdapter(null);
        h.resumed = new Object();
        h.insert(READER, CALYPSO_ATR);
        check("the activity whose tech list matches", h.started.poll(5, TimeUnit.SECONDS),
                "app.CardActivity " + NfcAdapter.ACTION_TECH_DISCOVERED);
        h.remove(READER);
        Thread.sleep(200);
        h.insert(READER, DESFIRE_ATR);
        check("no tech list matches: TAG_DISCOVERED", h.started.poll(5, TimeUnit.SECONDS),
                "app.MainActivity " + NfcAdapter.ACTION_TAG_DISCOVERED);
        h.remove(READER);
        h.resumed = null;
        Thread.sleep(200);
        h.insert(READER, CALYPSO_ATR);
        check("the app is not on screen: nothing", h.started.poll(500, TimeUnit.MILLISECONDS), null);
        h.remove(READER);
    }

    static void alreadyPresent() throws Exception {
        System.out.println("a card already in the reader:");
        FakeHost h = fresh();
        h.readers.add(READER);
        Object activity = new Object();
        h.resumed = activity;
        h.insert(READER, CALYPSO_ATR);
        NfcAdapter.getDefaultAdapter(null);
        Thread.sleep(300);  // the poller connects to it before anyone listens
        LinkedBlockingQueue<Tag> tags = new LinkedBlockingQueue<>();
        NfcService.setReaderMode(activity, tags::add, NfcAdapter.FLAG_READER_NFC_B);
        Tag t = tags.poll(5, TimeUnit.SECONDS);
        check("reader mode turned on later gets it", t == null ? null : hex(t.getId()), UID);
        check("once", tags.poll(300, TimeUnit.MILLISECONDS), null);
        h.remove(READER);
    }

    static void t0() throws Exception {
        System.out.println("a contact card (T=0):");
        // Rav-Kav in a contact reader: Calypso's startup information in the historical bytes.
        String ravkav = "3B 6F 00 00 80 5A 0A 07 06 20 04 2D C0 F7 F0 7C 82 90 00";
        check("historical bytes", hex(NfcService.historicalBytes(bytes(ravkav))), "805A0A070620042DC0F7F07C829000");
        NfcService.Atr a = NfcService.parseContactAtr(bytes(ravkav));
        check("Calypso over contact: techs", a == null ? null : Arrays.toString(a.techs),
                "[android.nfc.tech.NfcB, android.nfc.tech.IsoDep]");
        check("not a contactless ATR", NfcService.parseAtr(bytes(ravkav)), null);
        check("TA1 TD1 interface bytes skipped", hex(NfcService.historicalBytes(bytes("3B 92 11 00 AA BB"))), "AABB");
        NfcService.Atr other = NfcService.parseContactAtr(bytes("3B 82 00 00 41 42"));
        check("another contact card: NfcA", other == null ? null : Arrays.toString(other.techs),
                "[android.nfc.tech.NfcA, android.nfc.tech.IsoDep]");

        FakeHost h = fresh();
        h.protocol = 1;
        h.readers.add(READER);
        // Case 4 on T=0: the card takes it without Le, answers 61 04, then GET RESPONSE gives the data.
        h.apdus.put("00A4040002AABB", "6104");
        h.apdus.put("00C0000004", "0102030490 00".replace(" ", ""));
        // Case 2 with the wrong Le: 6C 03, sent again with Le 03.
        h.apdus.put("94B2013C00", "6C03");
        h.apdus.put("94B2013C03", "0A0B0C9000");
        Object activity = new Object();
        h.resumed = activity;
        LinkedBlockingQueue<Tag> tags = new LinkedBlockingQueue<>();
        NfcAdapter.getDefaultAdapter(null);
        NfcService.setReaderMode(activity, tags::add, 0x3);
        h.insert(READER, CALYPSO_ATR);
        Tag t = tags.poll(5, TimeUnit.SECONDS);
        check("a tag", t != null, true);
        if (t == null) return;
        IsoDep iso = IsoDep.get(t);
        iso.connect();
        check("case 4: Le dropped, GET RESPONSE", hex(iso.transceive(bytes("00 A4 04 00 02 AA BB 00"))), "0102030490" + "00");
        check("sent without Le", h.sentApdus.contains("00A4040002AABB"), true);
        check("6C: sent again with the card's Le", hex(iso.transceive(bytes("94 B2 01 3C 00"))), "0A0B0C9000");
        check("an error status word as is", hex(iso.transceive(bytes("00 B0 00 00 10"))), "6D00");
        // Case 4 answered 90 00 with no data (Rav-Kav's SELECT on T=0): GET RESPONSE asked, 6C retried.
        h.apdus.put("00A40400081154494382494341", "9000");
        h.apdus.put("00C0000000", "6C04");
        h.apdus.put("00C0000004", "6F0284009000");
        check("90 00 without data: GET RESPONSE", hex(iso.transceive(bytes("00 A4 04 00 08 11 54 49 43 82 49 43 41 00"))),
                "6F0284009000");
        // The same SELECT without Le (case 3), as Rav-Kav sends it: GET RESPONSE too.
        check("case 3 with 90 00 and no data: GET RESPONSE", hex(iso.transceive(bytes("00 A4 04 00 08 11 54 49 43 82 49 43 41"))),
                "6F0284009000");
        // A case 4 command whose card has nothing more: the 90 00 stands.
        h.apdus.remove("00C0000000");
        h.apdus.put("00DA000001AA", "9000");
        check("90 00 and no GET RESPONSE data", hex(iso.transceive(bytes("00 DA 00 00 01 AA 00"))), "9000");
        h.remove(READER);
    }

    /** A contact reader the user named (WINAPK_NFC_READERS, which the test's command sets to
     *  "Test Contact Reader"): its Rav-Kav card is a tag, and gets no GET DATA -- a contact reader
     *  passes FF CA to the card, which then answers 6D 00 to everything until it is reset. */
    static void contactReader() throws Exception {
        System.out.println("a contact reader the user named:");
        String contact = "Test Contact Reader 0";
        check("WINAPK_NFC_READERS names it", HostNfc.isNamedByUser(contact), true);
        check("a contact reader not named is not NFC", HostNfc.isContactless("Generic Smart Card Reader Interface 0"), false);
        FakeHost h = fresh();
        h.protocol = 1;
        h.readers.add(contact);
        Object activity = new Object();
        h.resumed = activity;
        LinkedBlockingQueue<Tag> tags = new LinkedBlockingQueue<>();
        NfcAdapter.getDefaultAdapter(null);
        NfcService.setReaderMode(activity, tags::add, 0x3);
        h.insert(contact, "3B 6F 00 00 80 5A 0A 07 06 20 04 2D C0 F7 F0 7C 82 90 00");
        Tag t = tags.poll(5, TimeUnit.SECONDS);
        check("its card is a tag", t == null ? null : Arrays.toString(t.getTechList()),
                "[android.nfc.tech.NfcB, android.nfc.tech.IsoDep]");
        check("no GET DATA sent", h.sentApdus.contains("FFCA000000"), false);
        check("no UID", t == null ? null : t.getId().length, 0);
        h.remove(contact);
    }

    interface Cond { boolean ok(); }

    static void waitFor(Cond c) throws InterruptedException {
        for (int i = 0; i < 100 && !c.ok(); i++) Thread.sleep(50);
    }
}
