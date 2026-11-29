// android.nfc.tech.NfcB -- an ISO 14443-3B card (Calypso cards such as
// Rav-Kav are ones).
//
// On Win.apk the card is in a contactless reader on the PC (PC/SC). ATQB's
// application data and protocol info are the ATR's historical bytes (PC/SC
// part 3, android.nfc.NfcService); a raw frame (transceive) would need the
// reader's own escape commands, so it answers IOException -- IsoDep carries
// APDUs.
// Mirrors packages/modules/Nfc framework/java/android/nfc/tech/NfcB.java.
package android.nfc.tech;

import android.nfc.Tag;

import java.io.IOException;

public final class NfcB extends BasicTagTechnology {

    static final String NAME = "android.nfc.tech.NfcB";

    private final byte[] mAppData;
    private final byte[] mProtInfo;

    NfcB(Tag tag) {
        super(tag);
        android.os.Bundle extras = tag.macapkTechExtras(NAME);
        byte[] a = extras.getByteArray("appdata"), p = extras.getByteArray("protinfo");
        mAppData = a != null ? a : new byte[0];
        mProtInfo = p != null ? p : new byte[0];
    }

    /** The tag as NfcB; null when it does not support it (AOSP). */
    public static NfcB get(Tag tag) {
        if (tag == null || !tag.macapkHasTech(NAME)) return null;
        return new NfcB(tag);
    }

    public byte[] transceive(byte[] data) throws IOException {
        return transceive(data, true);
    }

    public byte[] getApplicationData() { return mAppData; }

    public byte[] getProtocolInfo() { return mProtInfo; }
}
