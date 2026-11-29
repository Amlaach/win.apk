// android.nfc.NfcManager
//
// AOSP's high-level NFC service. Apps fetch it via getSystemService(NFC_SERVICE)
// then call getDefaultAdapter(): the adapter while a contactless reader is
// plugged in, null otherwise (NfcAdapter.getDefaultAdapter).
// Mirrors frameworks/base/core/java/android/nfc/NfcManager.java.
package android.nfc;

import android.content.Context;

public final class NfcManager {

    public NfcManager() {}
    public NfcManager(Context context) {}

    /** AOSP getDefaultAdapter(): null when the device has no NFC. */
    public NfcAdapter getDefaultAdapter() {
        return NfcAdapter.getDefaultAdapter(null);
    }
}
