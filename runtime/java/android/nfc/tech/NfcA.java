// android.nfc.tech.NfcA -- an ISO 14443-3A card.
//
// On Win.apk the card is in a contactless reader on the PC (PC/SC). ATQA and
// SAK are what android.nfc.NfcService read off the ATR (a reader does not
// pass them on); a raw frame (transceive) would need the reader's own escape
// commands, so it answers IOException -- IsoDep carries APDUs.
// Mirrors packages/modules/Nfc framework/java/android/nfc/tech/NfcA.java.
package android.nfc.tech;

import android.nfc.Tag;

import java.io.IOException;

public final class NfcA extends BasicTagTechnology {

    static final String NAME = "android.nfc.tech.NfcA";

    private final short mSak;
    private final byte[] mAtqa;

    NfcA(Tag tag) {
        super(tag);
        android.os.Bundle extras = tag.macapkTechExtras(NAME);
        mSak = extras.getShort("sak");
        byte[] atqa = extras.getByteArray("atqa");
        mAtqa = atqa != null ? atqa : new byte[0];
    }

    /** The tag as NfcA; null when it does not support it (AOSP). */
    public static NfcA get(Tag tag) {
        if (tag == null || !tag.macapkHasTech(NAME)) return null;
        return new NfcA(tag);
    }

    public byte[] transceive(byte[] data) throws IOException {
        return transceive(data, true);
    }

    public void setTimeout(int timeout) { mTag.macapkSetTimeout(timeout); }

    public int getTimeout() { return mTag.macapkGetTimeout(); }

    public byte[] getAtqa() { return mAtqa; }

    public short getSak() { return mSak; }
}
