// android.nfc.tech.BasicTagTechnology -- what the technologies share: a Tag,
// connect/close, and the exchange with the card through it (Tag's macapk*
// calls into android.nfc.NfcService). AOSP's class of the same name
// (packages/modules/Nfc framework/java/android/nfc/tech/BasicTagTechnology.java)
// does the same over INfcTag.
package android.nfc.tech;

import android.nfc.Tag;

import java.io.IOException;

abstract class BasicTagTechnology implements TagTechnology {
    final Tag mTag;
    private boolean mConnected;

    BasicTagTechnology(Tag tag) {
        mTag = tag;
    }

    @Override public Tag getTag() { return mTag; }

    @Override public synchronized boolean isConnected() {
        return mConnected && mTag.macapkPresent();
    }

    @Override public synchronized void connect() throws IOException {
        mTag.macapkConnect();
        mConnected = true;
    }

    @Override public synchronized void close() throws IOException {
        mConnected = false;
    }

    /** AOSP checkConnected: IllegalStateException("Call connect() first!"). */
    synchronized void checkConnected() {
        if (!mConnected) throw new IllegalStateException("Call connect() first!");
    }

    byte[] transceive(byte[] data, boolean raw) throws IOException {
        checkConnected();
        return mTag.macapkTransceive(data, raw);
    }

    public int getMaxTransceiveLength() { return mTag.macapkMaxTransceiveLength(); }
}
