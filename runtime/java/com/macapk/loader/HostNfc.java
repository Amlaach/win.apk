// HostNfc -- a contactless card reader on the PC (PC/SC) as the device's NFC
// controller, for android.nfc.NfcService. Win.apk binds the natives
// (windows/host/native_nfc.cpp, on winscard). Every call but cancel() may
// block: the service makes them on threads of its own.
//
// A host without the natives (the Mac, which binds none of these) throws
// UnsatisfiedLinkError; every call then answers as a device without an NFC
// controller: no readers, no card. Not remembered: a call made before the
// host has bound its natives must not disable them for the run.
package com.macapk.loader;

public final class HostNfc {
    private HostNfc() {}

    /** The PC/SC readers' names, an empty array when there are none; null when
     *  the host has no smart card service (or no natives). */
    public static String[] readers() {
        try {
            return nativeReaders();
        } catch (UnsatisfiedLinkError e) {
            return null;
        }
    }

    /** Name fragments of contactless (PICC) readers, lower case: PC/SC gives
     *  no attribute that says a reader has a contactless interface, so the
     *  names the makers give them. A contact-only reader (a laptop's, an
     *  ID-card reader) or Windows' virtual smart cards (Windows Hello, TPM)
     *  must not make the device claim NFC. WINAPK_NFC_READERS (fragments,
     *  ';'-separated) adds a reader this list does not know, a contact reader
     *  too (isNamedByUser). */
    private static final String[] CONTACTLESS = {
        "picc", "contactless", "nfc", " cl ", " cl reader", "acr122", "acr1251", "acr1252", "acr1255",
        "acr1281", "acr1311", "acr1552", "acr1555", "omnikey 5022", "omnikey 5x22", "omnikey 5422",
        "omnikey 5427", "omnikey 5122", "omnikey 5321", "omnikey 5421", "utrust 3700", "utrust 3720",
        "cloud 3700", "cloud 3720", "cloud 4700", "cloud 4710", "scl01", "scl3711", "pn533", "pn532",
        "r502", "identiv 3700",
    };

    /** Whether the reader's name is that of a contactless reader. */
    public static boolean isContactless(String reader) {
        if (reader == null) return false;
        if (isNamedByUser(reader)) return true;
        String name = " " + reader.toLowerCase(java.util.Locale.ROOT) + " ";
        // A dual reader's contact slot ("... SAM 0", "... ICC 0") is listed as a reader of its own.
        if (name.contains("microsoft") || name.contains("windows hello") || name.contains("virtual")
                || name.contains(" sam ") || name.contains(" icc ")) return false;
        for (String f : CONTACTLESS) if (name.contains(f)) return true;
        return false;
    }

    /** Whether the user named the reader as NFC (WINAPK_NFC_READERS): then
     *  even a contact reader is used, and a contact card in it is a tag. */
    public static boolean isNamedByUser(String reader) {
        String extra = System.getenv("WINAPK_NFC_READERS");
        if (reader == null || extra == null) return false;
        String name = reader.toLowerCase(java.util.Locale.ROOT);
        for (String f : extra.split(";")) {
            f = f.trim().toLowerCase(java.util.Locale.ROOT);
            if (!f.isEmpty() && name.contains(f)) return true;
        }
        return false;
    }

    /** Blocks until a reader's state differs from `known` (SCARD_STATE_*, as a
     *  previous call returned it; 0 when not yet known) or `timeoutMs` passes;
     *  the readers' states then. Null on an error (a reader unplugged). */
    public static int[] waitChange(String[] readers, int[] known, int timeoutMs) {
        try {
            return nativeWaitChange(readers, known, timeoutMs);
        } catch (UnsatisfiedLinkError e) {
            return null;
        }
    }

    /** Ends a pending waitChange. */
    public static void cancel() {
        try {
            nativeCancel();
        } catch (UnsatisfiedLinkError ignored) {
        }
    }

    /** {handle, protocol} of a connection to the card in the reader, null when none. */
    public static long[] connect(String reader) {
        try {
            return nativeConnect(reader);
        } catch (UnsatisfiedLinkError e) {
            return null;
        }
    }

    /** {state, ATR...} of the connected card, null when it is gone. */
    public static byte[] status(long handle) {
        try {
            return nativeStatus(handle);
        } catch (UnsatisfiedLinkError e) {
            return null;
        }
    }

    /** The card's response to the APDU, its status word last; null when the
     *  exchange failed. */
    public static byte[] transmit(long handle, int protocol, byte[] apdu) {
        try {
            return nativeTransmit(handle, protocol, apdu);
        } catch (UnsatisfiedLinkError e) {
            return null;
        }
    }

    public static void disconnect(long handle) {
        try {
            nativeDisconnect(handle);
        } catch (UnsatisfiedLinkError ignored) {
        }
    }

    private static native String[] nativeReaders();
    private static native int[] nativeWaitChange(String[] readers, int[] known, int timeoutMs);
    private static native void nativeCancel();
    private static native long[] nativeConnect(String reader);
    private static native byte[] nativeStatus(long handle);
    private static native byte[] nativeTransmit(long handle, int protocol, byte[] apdu);
    private static native void nativeDisconnect(long handle);
}
