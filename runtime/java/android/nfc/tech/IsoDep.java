// android.nfc.tech.IsoDep -- ISO-DEP (ISO 14443-4): APDUs to a smart card.
//
// On Win.apk the card is in a contactless reader on the PC (PC/SC), and each
// transceive is one SCardTransmit (android.nfc.NfcService): the APDU in, the
// card's response with its status word out. The reader's own timeouts apply;
// setTimeout is kept and reported, as AOSP reports it. Extended-length APDUs
// are not offered: most PC/SC readers take short ones.
// Mirrors packages/modules/Nfc framework/java/android/nfc/tech/IsoDep.java.
package android.nfc.tech;

import android.nfc.Tag;

import java.io.IOException;

public final class IsoDep extends BasicTagTechnology {

    static final String NAME = "android.nfc.tech.IsoDep";

    private final byte[] mHistBytes;
    private final byte[] mHiLayerResponse;

    IsoDep(Tag tag) {
        super(tag);
        android.os.Bundle extras = tag.macapkTechExtras(NAME);
        mHistBytes = extras.getByteArray("histbytes");
        mHiLayerResponse = extras.getByteArray("hiresp");
    }

    /** The tag as IsoDep; null when it does not support it (AOSP). */
    public static IsoDep get(Tag tag) {
        if (tag == null || !tag.macapkHasTech(NAME)) return null;
        return new IsoDep(tag);
    }

    public byte[] transceive(byte[] data) throws IOException {
        return transceive(data, false);
    }

    public void setTimeout(int timeout) { mTag.macapkSetTimeout(timeout); }

    public int getTimeout() { return mTag.macapkGetTimeout(); }

    /** AOSP: the historical bytes of an NfcA card's ATS; null for NfcB. */
    public byte[] getHistoricalBytes() { return mHistBytes; }

    /** AOSP: the higher-layer response of an NfcB card's ATTRIB; null for NfcA. */
    public byte[] getHiLayerResponse() { return mHiLayerResponse; }

    public boolean isExtendedLengthApduSupported() { return false; }
}
