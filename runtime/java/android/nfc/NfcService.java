// android.nfc.NfcService
//
// The device's NFC controller, in the app's process, over a contactless card
// reader on the PC (PC/SC: an ACR122U, an OMNIKEY 5x22...). What AOSP's NFC
// service (packages/modules/Nfc, NfcService and NfcDispatcher) does for an
// app reading cards:
// - polls for a card (a PC/SC reader's state, SCardGetStatusChange) and, when
//   one arrives, connects to it and works out its technologies from its ATR;
// - dispatches the Tag as AOSP does: to the resumed activity's reader mode
//   (NfcAdapter.enableReaderMode) when it has one; else to its foreground
//   dispatch (enableForegroundDispatch: TECH_DISCOVERED then TAG_DISCOVERED,
//   matched against its filters and tech lists); else to the app's own
//   activity whose manifest takes TECH_DISCOVERED (its tech-list meta-data)
//   or TAG_DISCOVERED -- only while the app is on screen;
// - carries a technology's exchanges with the card (IsoDep.transceive: an
//   APDU through SCardTransmit, its status word last), TagLostException once
//   the card has left.
// Not public API: NfcAdapter, Tag and android.nfc.tech call it.
//
// Where it differs from a phone:
// - Only cards whose ATR is a PC/SC contactless one (PC/SC part 3: 3B 8n 80
//   01...) are tags; a contact card in a dual reader is not NFC.
// - NFC-A or NFC-B is read off that ATR: an ISO 14443-4 card's historical
//   bytes are, for type B, ATQB's application data and protocol info
//   (8 bytes, a protocol type of 14443-4, MBLI in the high nibble of the last);
//   any other is type A. ATQA and SAK are not in the ATR: a type A card
//   reports ATQA 00 04 and SAK 0x20 (ISO-DEP) as most such cards answer. The
//   UID is the reader's GET DATA (FF CA 00 00 00).
// - IsoDep is the technology that works: its APDUs are what PC/SC carries. A
//   raw frame (NfcA/NfcB.transceive) needs the reader's own escape commands
//   and answers IOException. Storage cards (MIFARE Classic, Ultralight) are
//   reported as NfcA alone; no NDEF is read.
// - A reader is NFC when its name says it is contactless (HostNfc
//   .isContactless): a contact-only smart card reader in a laptop, or the
//   virtual one of Windows Hello, is not an NFC controller. One the user
//   names in WINAPK_NFC_READERS is, a contact reader too: its card is offered
//   as IsoDep (parseContactAtr) and T=0's exchanges are completed for the app
//   (transmitT0). A dual-interface card does not always offer the same
//   application through its contacts: Rav-Kav's card answers its transit
//   commands with 6D 00 there.
// - A card already in a reader when an app turns on reader mode or
//   foreground dispatch is discovered then (offerPresent).
// - Reader mode's presence-check delay, sounds and NDEF check flags have
//   nothing to act on; the technology flags (FLAG_READER_NFC_A/B) do filter.
package android.nfc;

import android.app.Activity;
import android.app.Application;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.XmlResourceParser;
import android.os.Bundle;

import com.macapk.loader.HostNfc;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class NfcService {
    private NfcService() {}

    private static final String TAG = "NfcService";

    static final String NFC_A = "android.nfc.tech.NfcA";
    static final String NFC_B = "android.nfc.tech.NfcB";
    static final String ISO_DEP = "android.nfc.tech.IsoDep";

    /** IsoDep's limit: a short APDU (5 + 255 + 1) as most PC/SC readers take it. */
    static final int MAX_TRANSCEIVE = 261;

    // SCARD_STATE_* (winscard.h)
    static final int STATE_CHANGED = 0x2, STATE_EMPTY = 0x10, STATE_PRESENT = 0x20, STATE_MUTE = 0x200;

    /** What lies outside the app's process: the PC's readers (HostNfc), the
     *  app's activities and the delivery of intents to them; or a test's
     *  stand-in (NfcServiceTest). */
    interface Host {
        /** The reader names, null when there is no smart card service. */
        String[] readers();
        int[] waitChange(String[] readers, int[] known, int timeoutMs);
        long[] connect(String reader);
        /** {state, ATR...}, null when the card is gone. */
        byte[] status(long handle);
        byte[] transmit(long handle, int protocol, byte[] apdu);
        void disconnect(long handle);
        /** The app's activity on screen (resumed) now, or null. */
        Object resumedActivity();
        void send(PendingIntent pi, Intent fillIn) throws Exception;
        /** The app's activities whose manifest filters take the action: each
         *  {class name, its tech lists or null}, the tech lists from the
         *  TECH_DISCOVERED meta-data. */
        List<Object[]> manifestActivities(String action);
        void startActivity(String className, Intent intent);
    }

    private static final Host DEFAULT_HOST = new Host() {
        @Override public String[] readers() {
            String[] all = HostNfc.readers();
            if (all == null) return null;
            List<String> out = new ArrayList<>();
            for (String r : all) if (HostNfc.isContactless(r)) out.add(r);
            return out.toArray(new String[0]);
        }
        @Override public int[] waitChange(String[] readers, int[] known, int timeoutMs) {
            return HostNfc.waitChange(readers, known, timeoutMs);
        }
        @Override public long[] connect(String reader) { return HostNfc.connect(reader); }
        @Override public byte[] status(long handle) { return HostNfc.status(handle); }
        @Override public byte[] transmit(long handle, int protocol, byte[] apdu) {
            return HostNfc.transmit(handle, protocol, apdu);
        }
        @Override public void disconnect(long handle) { HostNfc.disconnect(handle); }
        @Override public Object resumedActivity() { return Lifecycle.resumed(); }
        @Override public void send(PendingIntent pi, Intent fillIn) throws Exception {
            Application app = com.macapk.loader.app.Apps.current();
            pi.send(app, 0, fillIn);
        }
        @Override public List<Object[]> manifestActivities(String action) {
            List<Object[]> out = new ArrayList<>();
            Application app = com.macapk.loader.app.Apps.current();
            if (app == null) return out;
            PackageManager pm = app.getPackageManager();
            Intent query = new Intent(action).setPackage(app.getPackageName());
            List<ResolveInfo> found = pm.queryIntentActivities(query, PackageManager.GET_META_DATA);
            if (found == null) return out;
            for (ResolveInfo ri : found) {
                ActivityInfo ai = ri.activityInfo;
                if (ai == null) continue;
                String[][] techLists = null;
                if (NfcAdapter.ACTION_TECH_DISCOVERED.equals(action)) {
                    techLists = readTechLists(ai, pm);
                    if (techLists == null) continue;  // AOSP skips a TECH filter without its list
                }
                out.add(new Object[] {ai.name, techLists});
            }
            return out;
        }
        @Override public void startActivity(String className, Intent intent) {
            Application app = com.macapk.loader.app.Apps.current();
            if (app == null) return;
            intent.setClassName(app.getPackageName(), className);
            Object top = Lifecycle.resumed();
            if (top instanceof Activity) {
                ((Activity) top).startActivity(intent);
            } else {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                app.startActivity(intent);
            }
        }
    };

    static Host sHost = DEFAULT_HOST;

    /** The <tech-list> elements of an activity's TECH_DISCOVERED meta-data
     *  (AOSP RegisteredComponentCache), null when it has none. */
    static String[][] readTechLists(ActivityInfo ai, PackageManager pm) {
        List<String[]> lists = new ArrayList<>();
        try (XmlResourceParser p = ai.loadXmlMetaData(pm, NfcAdapter.ACTION_TECH_DISCOVERED)) {
            if (p == null) return null;
            List<String> current = null;
            int event;
            while ((event = p.next()) != XmlResourceParser.END_DOCUMENT) {
                String name = p.getName();
                if (event == XmlResourceParser.START_TAG && "tech-list".equals(name)) {
                    current = new ArrayList<>();
                } else if (event == XmlResourceParser.TEXT && current != null) {
                    String t = p.getText().trim();
                    if (!t.isEmpty()) current.add(t);
                } else if (event == XmlResourceParser.END_TAG && "tech-list".equals(name) && current != null) {
                    if (!current.isEmpty()) lists.add(current.toArray(new String[0]));
                    current = null;
                }
            }
        } catch (Exception e) {
            android.util.Log.w(TAG, "tech-list of " + ai.name + " unreadable: " + e);
            return null;
        }
        return lists.isEmpty() ? null : lists.toArray(new String[0][]);
    }

    /** Which activity is resumed, from the application's lifecycle callbacks
     *  (registered when the adapter is first handed out). Before the first
     *  callback, the task's top activity. */
    static final class Lifecycle implements Application.ActivityLifecycleCallbacks {
        private static Object sResumed;
        private static boolean sTracking, sHeard;

        static synchronized void start() {
            if (sTracking) return;
            Application app = com.macapk.loader.app.Apps.current();
            if (app == null) return;
            app.registerActivityLifecycleCallbacks(new Lifecycle());
            sTracking = true;
        }

        static synchronized Object resumed() {
            return sHeard ? sResumed : com.macapk.loader.ActivityHost.peek();
        }

        /** An activity that registers reader mode or foreground dispatch is
         *  resumed (AOSP requires it to be), even before a callback was heard. */
        static synchronized void registering(Activity a) {
            if (!sHeard) {
                sHeard = true;
                sResumed = a;
            }
        }

        @Override public void onActivityResumed(Activity a) {
            synchronized (Lifecycle.class) { sHeard = true; sResumed = a; }
        }
        @Override public void onActivityPaused(Activity a) {
            synchronized (Lifecycle.class) { sHeard = true; if (sResumed == a) sResumed = null; }
        }
        @Override public void onActivityDestroyed(Activity a) {
            NfcService.forget(a);
        }
        @Override public void onActivityCreated(Activity a, Bundle b) {}
        @Override public void onActivityStarted(Activity a) {}
        @Override public void onActivityStopped(Activity a) {}
        @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
    }

    // ---- the card ----

    /** A card in a reader, connected. */
    static final class Card {
        final int id;
        final String reader;
        final long handle;
        final int protocol;
        volatile boolean present = true;
        volatile int timeout = 1000;
        volatile Tag tag;  // null when the card is no tag
        volatile Atr atr;

        Card(int id, String reader, long handle, int protocol) {
            this.id = id;
            this.reader = reader;
            this.handle = handle;
            this.protocol = protocol;
        }
    }

    /** What an ATR says of the card: its technologies, their extras, its kind. */
    static final class Atr {
        boolean typeB;
        boolean isoDep;
        String[] techs;
        Bundle[] extras;
    }

    private static final byte[] PART3_RID = {(byte) 0xA0, 0x00, 0x00, 0x03, 0x06};

    /** The NFC technologies of a card with this ATR; null when it is not a
     *  contactless card (PC/SC part 3: 3B 8n 80 01, n historical bytes). */
    static Atr parseAtr(byte[] atr) {
        if (atr == null || atr.length < 4) return null;
        if ((atr[0] & 0xFF) != 0x3B || (atr[1] & 0xF0) != 0x80 || (atr[2] & 0xFF) != 0x80
                || (atr[3] & 0xFF) != 0x01) return null;
        int n = atr[1] & 0x0F;
        if (atr.length < 4 + n) return null;
        byte[] hist = Arrays.copyOfRange(atr, 4, 4 + n);
        Atr out = new Atr();
        // A storage card: 80 4F 0C A0 00 00 03 06 SS NN NN 00 00 00 00.
        if (n >= 11 && (hist[0] & 0xFF) == 0x80 && (hist[1] & 0xFF) == 0x4F
                && Arrays.equals(Arrays.copyOfRange(hist, 3, 8), PART3_RID)) {
            int ss = hist[8] & 0xFF;
            if (ss >= 0x01 && ss <= 0x04) {
                out.techs = new String[] {NFC_A};
                out.extras = new Bundle[] {nfcA((short) storageSak(hist[9], hist[10]))};
            } else if (ss >= 0x05 && ss <= 0x08) {
                out.typeB = true;
                out.techs = new String[] {NFC_B};
                out.extras = new Bundle[] {nfcB(new byte[4], new byte[3])};
            } else {
                return null;  // ISO 15693, FeliCa...: not what PC/SC readers report alike
            }
            return out;
        }
        out.isoDep = true;
        if (looksLikeAtqb(hist)) {
            out.typeB = true;
            Bundle iso = new Bundle();
            iso.putByteArray("hiresp", new byte[0]);
            out.techs = new String[] {NFC_B, ISO_DEP};
            out.extras = new Bundle[] {nfcB(Arrays.copyOfRange(hist, 0, 4), Arrays.copyOfRange(hist, 4, 7)), iso};
        } else {
            Bundle iso = new Bundle();
            iso.putByteArray("histbytes", hist);
            out.techs = new String[] {NFC_A, ISO_DEP};
            out.extras = new Bundle[] {nfcA((short) 0x20), iso};
        }
        return out;
    }

    /** A card in a contact reader the user named as NFC (WINAPK_NFC_READERS):
     *  an ISO 7816 smart card, offered as IsoDep -- the same applications as
     *  over its antenna on dual-interface cards (bank cards, Rav-Kav). A
     *  Calypso card (historical bytes 80 5A..., Calypso's startup information)
     *  is NfcB, as a phone sees it; any other NfcA with the ATR's historical
     *  bytes. Null when the ATR is malformed. */
    static Atr parseContactAtr(byte[] atr) {
        byte[] hist = historicalBytes(atr);
        if (hist == null) return null;
        Atr out = new Atr();
        out.isoDep = true;
        Bundle iso = new Bundle();
        if (hist.length >= 2 && (hist[0] & 0xFF) == 0x80 && (hist[1] & 0xFF) == 0x5A) {
            out.typeB = true;
            iso.putByteArray("hiresp", new byte[0]);
            out.techs = new String[] {NFC_B, ISO_DEP};
            out.extras = new Bundle[] {nfcB(new byte[4], new byte[] {0x00, (byte) 0x81, (byte) 0x81}), iso};
        } else {
            iso.putByteArray("histbytes", hist);
            out.techs = new String[] {NFC_A, ISO_DEP};
            out.extras = new Bundle[] {nfcA((short) 0x20), iso};
        }
        return out;
    }

    /** An ATR's historical bytes (ISO 7816-3: T0's low nibble counts them, after
     *  the interface bytes TD chains to); null when the ATR is too short. */
    static byte[] historicalBytes(byte[] atr) {
        if (atr == null || atr.length < 2) return null;
        int k = atr[1] & 0x0F;
        int y = (atr[1] >> 4) & 0x0F;
        int i = 2;
        for (;;) {
            int td = -1;
            if ((y & 0x1) != 0) i++;
            if ((y & 0x2) != 0) i++;
            if ((y & 0x4) != 0) i++;
            if ((y & 0x8) != 0) {
                if (i >= atr.length) return null;
                td = atr[i++] & 0xFF;
            }
            if (td < 0) break;
            y = (td >> 4) & 0x0F;
        }
        if (i + k > atr.length) return null;
        return Arrays.copyOfRange(atr, i, i + k);
    }

    /** PC/SC part 3's historical bytes of a type B card: ATQB's application
     *  data (4) and protocol info (3), then MBLI | 0. Protocol info's second
     *  byte is max frame size (<= 0xC) | protocol type (0001: ISO 14443-4). */
    static boolean looksLikeAtqb(byte[] hist) {
        if (hist.length != 8) return false;
        int frame = (hist[5] >> 4) & 0x0F, type = hist[5] & 0x0F;
        return type == 0x1 && frame <= 0x0C && (hist[7] & 0x0F) == 0;
    }

    /** The SAK a storage card answers, by PC/SC's card name (NN NN). */
    static int storageSak(byte hi, byte lo) {
        int nn = ((hi & 0xFF) << 8) | (lo & 0xFF);
        switch (nn) {
            case 0x0001: return 0x08;  // MIFARE Classic 1K
            case 0x0002: return 0x18;  // MIFARE Classic 4K
            case 0x0026: return 0x09;  // MIFARE Mini
            default: return 0x00;      // Ultralight and other type 2
        }
    }

    private static Bundle nfcA(short sak) {
        Bundle b = new Bundle();
        b.putShort("sak", sak);
        b.putByteArray("atqa", new byte[] {0x04, 0x00});
        return b;
    }

    private static Bundle nfcB(byte[] appData, byte[] protInfo) {
        Bundle b = new Bundle();
        b.putByteArray("appdata", appData);
        b.putByteArray("protinfo", protInfo);
        return b;
    }

    // ---- registrations ----

    private static final class ReaderMode {
        final Object activity;
        final NfcAdapter.ReaderCallback callback;
        final int flags;
        ReaderMode(Object activity, NfcAdapter.ReaderCallback callback, int flags) {
            this.activity = activity;
            this.callback = callback;
            this.flags = flags;
        }
    }

    private static final class Dispatch {
        final Object activity;
        final PendingIntent intent;
        final IntentFilter[] filters;
        final String[][] techLists;
        Dispatch(Object activity, PendingIntent intent, IntentFilter[] filters, String[][] techLists) {
            this.activity = activity;
            this.intent = intent;
            this.filters = filters;
            this.techLists = techLists;
        }
    }

    private static final Object sLock = new Object();
    private static final Map<Object, ReaderMode> sReaderModes = new HashMap<>();
    private static final Map<Object, Dispatch> sDispatches = new HashMap<>();
    private static final Map<Integer, Card> sCards = new HashMap<>();
    private static int sNextCard = 1;
    private static Thread sPoller;
    private static ExecutorService sDispatcher;
    private static volatile boolean sStop;

    /** How long a poll waits for a change, ms; and the pause when no reader is
     *  there. Tests shorten them. */
    static int sWaitMs = 2000, sIdleMs = 2000;

    /** Whether there is an NFC controller now: a contactless reader. Read at
     *  most once a second. */
    private static boolean sHasReader;
    private static long sHasReaderAt;
    static long sReaderTtlMs = 1000;

    static boolean hasReader() {
        long now = System.nanoTime();
        synchronized (sLock) {
            if (sHasReaderAt != 0 && now - sHasReaderAt < sReaderTtlMs * 1_000_000L) return sHasReader;
        }
        String[] r = sHost.readers();
        boolean has = r != null && r.length > 0;
        synchronized (sLock) {
            sHasReader = has;
            sHasReaderAt = now;
        }
        return has;
    }

    /** The adapter is handed out: start watching the readers. */
    static void start() {
        synchronized (sLock) {
            if (sPoller != null) return;
            sStop = false;
            sDispatcher = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "NfcDispatch");
                t.setDaemon(true);
                return t;
            });
            sPoller = new Thread(NfcService::poll, "NfcPoller");
            sPoller.setDaemon(true);
            sPoller.start();
        }
        if (sHost == DEFAULT_HOST) Lifecycle.start();
    }

    /** Tests: stop the poller, forget every card and registration. */
    static void reset() {
        Thread poller;
        ExecutorService dispatcher;
        synchronized (sLock) {
            sStop = true;
            poller = sPoller;
            dispatcher = sDispatcher;
            sPoller = null;
            sDispatcher = null;
            sReaderModes.clear();
            sDispatches.clear();
            sCards.clear();
            sHasReaderAt = 0;
        }
        try {
            if (poller != null) poller.join(5000);
        } catch (InterruptedException ignored) {
        }
        if (dispatcher != null) dispatcher.shutdownNow();
    }

    /** A card already in a reader when an app starts listening is discovered
     *  then, as a phone's controller finds a card already in its field when
     *  polling starts (a card left on a reader; one inserted in a contact
     *  reader). */
    private static void offerPresent() {
        List<Card> present = new ArrayList<>();
        ExecutorService d;
        synchronized (sLock) {
            d = sDispatcher;
            for (Card c : sCards.values()) if (c.present && c.tag != null) present.add(c);
        }
        if (d == null) return;
        for (Card c : present) {
            d.execute(() -> {
                if (c.present) dispatch(c.tag, c.atr);
            });
        }
    }

    static void setReaderMode(Object activity, NfcAdapter.ReaderCallback callback, int flags) {
        registering(activity);
        synchronized (sLock) {
            sReaderModes.put(activity, new ReaderMode(activity, callback, flags));
        }
        android.util.Log.i(TAG, "reader mode on for " + name(activity) + " (flags 0x" + Integer.toHexString(flags) + ")");
        offerPresent();
        start();
    }

    static void clearReaderMode(Object activity) {
        synchronized (sLock) {
            sReaderModes.remove(activity);
        }
    }

    static void setForegroundDispatch(Object activity, PendingIntent intent, IntentFilter[] filters,
            String[][] techLists) {
        registering(activity);
        synchronized (sLock) {
            sDispatches.put(activity, new Dispatch(activity, intent, filters, techLists));
        }
        android.util.Log.i(TAG, "foreground dispatch on for " + name(activity));
        offerPresent();
        start();
    }

    static void clearForegroundDispatch(Object activity) {
        synchronized (sLock) {
            sDispatches.remove(activity);
        }
    }

    private static void registering(Object activity) {
        if (sHost == DEFAULT_HOST && activity instanceof Activity) Lifecycle.registering((Activity) activity);
    }

    private static String name(Object activity) {
        return activity != null ? activity.getClass().getName() : "null";
    }

    static void forget(Object activity) {
        synchronized (sLock) {
            sReaderModes.remove(activity);
            sDispatches.remove(activity);
        }
    }

    // ---- polling ----

    private static void poll() {
        Map<String, Integer> known = new HashMap<>();
        Map<String, Card> cards = new HashMap<>();
        while (!sStop) {
            String[] readers = sHost.readers();
            if (readers == null || readers.length == 0) {
                for (Card c : cards.values()) removed(c);
                cards.clear();
                known.clear();
                sleep(sIdleMs);
                continue;
            }
            int[] states = new int[readers.length];
            for (int i = 0; i < readers.length; i++) {
                Integer k = known.get(readers[i]);
                states[i] = k != null ? k : 0;
            }
            int[] now = sHost.waitChange(readers, states, sWaitMs);
            if (sStop) break;
            if (now == null || now.length != readers.length) {
                sleep(200);
                continue;
            }
            for (int i = 0; i < readers.length; i++) {
                String reader = readers[i];
                int state = now[i] & ~STATE_CHANGED;
                known.put(reader, state);
                boolean here = (state & STATE_PRESENT) != 0 && (state & STATE_MUTE) == 0;
                Card had = cards.get(reader);
                if (here && had == null) {
                    Card c = arrived(reader);
                    if (c != null) cards.put(reader, c);
                } else if (!here && had != null) {
                    cards.remove(reader);
                    removed(had);
                }
            }
            // Readers that went away.
            List<String> gone = new ArrayList<>(cards.keySet());
            gone.removeAll(Arrays.asList(readers));
            for (String r : gone) removed(cards.remove(r));
        }
        for (Card c : cards.values()) removed(c);
    }

    private static void sleep(int ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    /** A card arrived in the reader: connected, and its Tag dispatched when it
     *  is a contactless card. Returned so its leaving is seen; null when it
     *  could not be connected. */
    private static Card arrived(String reader) {
        long[] conn = sHost.connect(reader);
        if (conn == null || conn.length < 2) return null;
        Card card;
        synchronized (sLock) {
            card = new Card(sNextCard++, reader, conn[0], (int) conn[1]);
            sCards.put(card.id, card);
        }
        byte[] status = sHost.status(card.handle);
        byte[] atrBytes = status != null && status.length > 1 ? Arrays.copyOfRange(status, 1, status.length) : null;
        Atr atr = parseAtr(atrBytes);
        boolean contact = false;
        if (atr == null && HostNfc.isNamedByUser(reader)) {
            atr = parseContactAtr(atrBytes);
            contact = true;
        }
        if (atr == null) {
            android.util.Log.i(TAG, "a card that is not contactless in " + reader + "; not a tag");
            return card;
        }
        // The UID is the contactless reader's GET DATA (PC/SC part 3). Never to a
        // contact card: a contact reader passes it to the card, and a Rav-Kav
        // card then answers every command 6D 00 until it is reset. A contact
        // card has no UID; its tag reports none.
        byte[] uid = new byte[0];
        if (!contact) {
            byte[] r = sHost.transmit(card.handle, card.protocol, new byte[] {(byte) 0xFF, (byte) 0xCA, 0, 0, 0});
            if (r != null && r.length >= 2 && (r[r.length - 2] & 0xFF) == 0x90 && r[r.length - 1] == 0) {
                uid = Arrays.copyOf(r, r.length - 2);
            }
        }
        Tag tag = new Tag(uid, atr.techs, atr.extras, card.id);
        card.atr = atr;
        card.tag = tag;
        android.util.Log.i(TAG, "card in " + reader + ": " + tag + (atr.typeB ? " (type B)" : " (type A)"));
        ExecutorService d;
        synchronized (sLock) {
            d = sDispatcher;
        }
        if (d != null) {
            final Atr a = atr;
            d.execute(() -> dispatch(tag, a));
        }
        return card;
    }

    private static void removed(Card card) {
        if (card == null) return;
        card.present = false;
        synchronized (sLock) {
            sCards.remove(card.id);
        }
        sHost.disconnect(card.handle);
    }

    /** AOSP NfcDispatcher.dispatchTag, without NDEF: reader mode, then
     *  foreground dispatch, then the manifest. */
    static void dispatch(Tag tag, Atr atr) {
        Object top = sHost.resumedActivity();
        ReaderMode mode;
        Dispatch fg;
        synchronized (sLock) {
            mode = top != null ? sReaderModes.get(top) : null;
            fg = top != null ? sDispatches.get(top) : null;
        }
        if (mode != null) {
            int techFlags = mode.flags & 0x1F;
            int needed = atr.typeB ? NfcAdapter.FLAG_READER_NFC_B : NfcAdapter.FLAG_READER_NFC_A;
            if (techFlags != 0 && (techFlags & needed) == 0) return;
            try {
                mode.callback.onTagDiscovered(tag);
            } catch (Throwable t) {
                android.util.Log.e(TAG, "onTagDiscovered threw", t);
            }
            return;
        }
        if (top == null) return;  // not on screen: nothing is started for the app
        Intent tech = tagIntent(NfcAdapter.ACTION_TECH_DISCOVERED, tag);
        Intent plain = tagIntent(NfcAdapter.ACTION_TAG_DISCOVERED, tag);
        if (fg != null) {
            Intent chosen = null;
            if (fg.filters == null && fg.techLists == null) {
                chosen = plain;
            } else if (fg.techLists != null && filterMatch(fg.filters, tech.getAction(), true)
                    && techMatch(tag, fg.techLists)) {
                chosen = tech;
            } else if (filterMatch(fg.filters, plain.getAction(), fg.techLists != null)) {
                chosen = plain;
            }
            if (chosen != null) {
                try {
                    sHost.send(fg.intent, chosen);
                } catch (Exception e) {
                    android.util.Log.w(TAG, "foreground dispatch failed: " + e);
                }
            }
            return;
        }
        for (Object[] a : sHost.manifestActivities(NfcAdapter.ACTION_TECH_DISCOVERED)) {
            if (a[1] instanceof String[][] && techMatch(tag, (String[][]) a[1])) {
                sHost.startActivity((String) a[0], tech);
                return;
            }
        }
        List<Object[]> tagActivities = sHost.manifestActivities(NfcAdapter.ACTION_TAG_DISCOVERED);
        if (!tagActivities.isEmpty()) sHost.startActivity((String) tagActivities.get(0)[0], plain);
    }

    private static Intent tagIntent(String action, Tag tag) {
        Intent i = new Intent(action);
        i.putExtra(NfcAdapter.EXTRA_TAG, tag);
        i.putExtra(NfcAdapter.EXTRA_ID, tag.getId());
        return i;
    }

    /** AOSP NfcDispatcher.isFilterMatch. */
    static boolean filterMatch(IntentFilter[] filters, String action, boolean hasTechFilter) {
        if (filters != null) {
            for (IntentFilter f : filters) if (f != null && f.matchAction(action)) return true;
            return false;
        }
        return !hasTechFilter;
    }

    /** AOSP NfcDispatcher.isTechMatch: some list whose every tech the tag has. */
    static boolean techMatch(Tag tag, String[][] techLists) {
        if (techLists == null) return false;
        List<String> have = Arrays.asList(tag.getTechList());
        for (String[] list : techLists) {
            if (list != null && list.length > 0 && have.containsAll(Arrays.asList(list))) return true;
        }
        return false;
    }

    // ---- the technologies' calls ----

    private static Card card(int id) {
        synchronized (sLock) {
            return sCards.get(id);
        }
    }

    static boolean present(int id) {
        Card c = card(id);
        return c != null && c.present;
    }

    static byte[] transceive(int id, byte[] data, boolean raw) throws IOException {
        if (data == null) throw new NullPointerException("data");
        Card c = card(id);
        if (c == null || !c.present) throw new TagLostException("Tag was lost.");
        if (raw) throw new IOException("raw frames are not supported by a PC/SC reader");
        if (data.length > MAX_TRANSCEIVE) throw new IOException("Transceive length exceeds supported maximum");
        byte[] r = c.protocol == PROTOCOL_T0 ? transmitT0(c, data) : sHost.transmit(c.handle, c.protocol, data);
        if (r != null) {
            // The command's header and the status word only: the data is the card's.
            if (data.length >= 4 && r.length >= 2) {
                android.util.Log.d(TAG, String.format("APDU %02X %02X %02X %02X -> %02X %02X (%d bytes)",
                        data[0] & 0xFF, data[1] & 0xFF, data[2] & 0xFF, data[3] & 0xFF,
                        r[r.length - 2] & 0xFF, r[r.length - 1] & 0xFF, r.length - 2));
            }
            return r;
        }
        byte[] status = c.present ? sHost.status(c.handle) : null;
        if (status == null) {
            c.present = false;
            throw new TagLostException("Tag was lost.");
        }
        throw new IOException("Transceive failed");
    }

    static final int PROTOCOL_T0 = 1;

    /** An APDU to a contact card on T=0 (ISO 7816-3/-4), which a phone never
     *  sees: a case 4 command goes without its Le, the response is fetched
     *  with GET RESPONSE while the card answers 61 xx, and a command answered
     *  6C xx is sent again with that Le. The app gets the whole response and
     *  its final status word, as over ISO-DEP. */
    static byte[] transmitT0(Card c, byte[] apdu) {
        byte[] cmd = apdu;
        boolean withData = false;  // case 3 or 4
        int le = 0;
        if (apdu.length > 5) {
            int lc = apdu[4] & 0xFF;
            if (lc != 0 && apdu.length == 5 + lc + 1) {
                cmd = Arrays.copyOf(apdu, 5 + lc);  // case 4: no Le
                withData = true;
                le = apdu[apdu.length - 1] & 0xFF;
            } else if (lc != 0 && apdu.length == 5 + lc) {
                withData = true;
            }
        }
        byte[] r = sHost.transmit(c.handle, c.protocol, cmd);
        if (r == null || r.length < 2) return r;
        // A command with data answered 90 00 and nothing else: some cards
        // (Calypso, Rav-Kav) keep the response for GET RESPONSE instead of
        // saying 61 xx -- over ISO-DEP the same SELECT returns its FCI at once.
        // Rav-Kav's own PC agent asks for it after a SELECT without Le too
        // (00 C0 00 00 00, 6C 24, 00 C0 00 00 24). Asked here; when the card
        // has none (an error status word), the 90 00 stands.
        if (withData && r.length == 2 && (r[0] & 0xFF) == 0x90 && r[1] == 0) {
            byte[] more = sHost.transmit(c.handle, c.protocol,
                    new byte[] {(byte) (apdu[0] & 0x03), (byte) 0xC0, 0, 0, (byte) le});
            if (more != null && more.length >= 2) {
                int sw1 = more[more.length - 2] & 0xFF;
                if (sw1 == 0x6C) {
                    more = sHost.transmit(c.handle, c.protocol,
                            new byte[] {(byte) (apdu[0] & 0x03), (byte) 0xC0, 0, 0, more[more.length - 1]});
                    sw1 = more != null && more.length >= 2 ? more[more.length - 2] & 0xFF : 0;
                }
                if (more != null && more.length > 2 && (sw1 == 0x90 || sw1 == 0x61)) r = more;
            }
        }
        java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
        for (int rounds = 0; rounds < 64; rounds++) {
            int sw1 = r[r.length - 2] & 0xFF, sw2 = r[r.length - 1] & 0xFF;
            if (sw1 == 0x6C && cmd.length >= 4 && cmd.length <= 5) {
                byte[] again = Arrays.copyOf(cmd, 5);
                again[4] = (byte) sw2;
                cmd = again;
                r = sHost.transmit(c.handle, c.protocol, cmd);
            } else if (sw1 == 0x61) {
                body.write(r, 0, r.length - 2);
                r = sHost.transmit(c.handle, c.protocol,
                        new byte[] {(byte) (apdu[0] & 0x03), (byte) 0xC0, 0, 0, (byte) sw2});
            } else {
                break;
            }
            if (r == null || r.length < 2) return r;
        }
        if (body.size() == 0) return r;
        body.write(r, 0, r.length);
        return body.toByteArray();
    }

    static void setTimeout(int id, int ms) {
        Card c = card(id);
        if (c != null) c.timeout = ms;
    }

    static int getTimeout(int id) {
        Card c = card(id);
        return c != null ? c.timeout : 0;
    }
}
