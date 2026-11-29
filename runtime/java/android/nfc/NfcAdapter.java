// android.nfc.NfcAdapter
//
// The handle to the device's NFC controller. On Win.apk that is a contactless
// card reader on the PC (PC/SC; NfcService): getDefaultAdapter answers an
// adapter while one is plugged in, and null otherwise -- AOSP's answer on a
// device without NFC, which an app already handles. Reader mode, foreground
// dispatch and the manifest's tag intents are NfcService's. Android Beam was
// removed in API 34 and stays unsupported.
// Mirrors packages/modules/Nfc framework/java/android/nfc/NfcAdapter.java.
package android.nfc;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;

public final class NfcAdapter {

    public NfcAdapter() {}

    // Reader-mode polling flags, for use with enableReaderMode(). Values are
    // AOSP's verbatim (packages/modules/Nfc framework NfcAdapter.java lines
    // 323/330/337/344/351/374/382/391); they are compile-time constants that
    // DEX inlines, but apps also read them reflectively and library code
    // re-exports them, so the exact values matter.
    public static final int FLAG_READER_NFC_A = 0x1;
    public static final int FLAG_READER_NFC_B = 0x2;
    public static final int FLAG_READER_NFC_F = 0x4;
    public static final int FLAG_READER_NFC_V = 0x8;
    public static final int FLAG_READER_NFC_BARCODE = 0x10;
    public static final int FLAG_READER_SKIP_NDEF_CHECK = 0x80;
    public static final int FLAG_READER_NO_PLATFORM_SOUNDS = 0x100;
    public static final String EXTRA_READER_PRESENCE_CHECK_DELAY = "presence";

    // The tag-dispatch intent actions and extras. An app declares these in its
    // manifest intent-filters and reads the extras out of the delivered
    // Intent; they are plain strings with no device dependency, so they are
    // mirrored verbatim. NfcService sends TECH_DISCOVERED and TAG_DISCOVERED
    // (no NDEF is read).
    public static final String ACTION_NDEF_DISCOVERED = "android.nfc.action.NDEF_DISCOVERED";
    public static final String ACTION_TECH_DISCOVERED = "android.nfc.action.TECH_DISCOVERED";
    public static final String ACTION_TAG_DISCOVERED = "android.nfc.action.TAG_DISCOVERED";
    public static final String ACTION_ADAPTER_STATE_CHANGED =
            "android.nfc.action.ADAPTER_STATE_CHANGED";
    public static final String ACTION_TRANSACTION_DETECTED =
            "android.nfc.action.TRANSACTION_DETECTED";
    public static final String ACTION_PREFERRED_PAYMENT_CHANGED =
            "android.nfc.action.PREFERRED_PAYMENT_CHANGED";

    public static final String EXTRA_TAG = "android.nfc.extra.TAG";
    public static final String EXTRA_ID = "android.nfc.extra.ID";
    public static final String EXTRA_NDEF_MESSAGES = "android.nfc.extra.NDEF_MESSAGES";
    public static final String EXTRA_ADAPTER_STATE = "android.nfc.extra.ADAPTER_STATE";
    public static final String EXTRA_AID = "android.nfc.extra.AID";
    public static final String EXTRA_DATA = "android.nfc.extra.DATA";
    public static final String EXTRA_SECURE_ELEMENT_NAME =
            "android.nfc.extra.SECURE_ELEMENT_NAME";
    public static final String EXTRA_PREFERRED_PAYMENT_CHANGED_REASON =
            "android.nfc.extra.PREFERRED_PAYMENT_CHANGED_REASON";

    public static final int STATE_OFF = 1;
    public static final int STATE_TURNING_ON = 2;
    public static final int STATE_ON = 3;
    public static final int STATE_TURNING_OFF = 4;

    public static final int PREFERRED_PAYMENT_LOADED = 1;
    public static final int PREFERRED_PAYMENT_CHANGED = 2;
    public static final int PREFERRED_PAYMENT_UPDATED = 3;

    private static NfcAdapter sAdapter;

    /** AOSP getDefaultAdapter(Context): the adapter while a contactless reader
     *  is plugged in, null otherwise (a device without NFC). */
    public static NfcAdapter getDefaultAdapter(Context context) {
        if (!NfcService.hasReader()) return null;
        synchronized (NfcAdapter.class) {
            if (sAdapter == null) sAdapter = new NfcAdapter();
        }
        NfcService.start();
        return sAdapter;
    }

    /** Not API: whether the device has NFC now (a contactless reader), for
     *  PackageManager's android.hardware.nfc; the same answer as getDefaultAdapter. */
    public static boolean macapkHasNfc() { return NfcService.hasReader(); }

    /** Deprecated AOSP overload. */
    public static NfcAdapter getDefaultAdapter() {
        return getDefaultAdapter(null);
    }

    /** On while the reader is plugged in: a reader has no off switch. */
    public boolean isEnabled() { return NfcService.hasReader(); }
    public boolean isSecureNfcEnabled() { return false; }
    public boolean isSecureNfcSupported() { return false; }

    /** AOSP's nested reader-mode callback interface. Signature verbatim from packages/modules/Nfc
     *  framework/java/android/nfc/NfcAdapter.java:635-637. */
    public interface ReaderCallback {
        void onTagDiscovered(Tag tag);
    }

    // The Android Beam callback interfaces. Beam was REMOVED from Android in
    // API 34, so none of these is ever
    // invoked -- but each is a class-STRUCTURE dependency for any app that
    // declares `implements NfcAdapter.CreateNdefMessageCallback`, resolved when
    // that class is DEFINED. Signatures verbatim from packages/modules/Nfc
    // framework/java/android/nfc/NfcAdapter.java.

    public interface CreateNdefMessageCallback {
        NdefMessage createNdefMessage(NfcEvent event);
    }

    public interface CreateBeamUrisCallback {
        Uri[] createBeamUris(NfcEvent event);
    }

    public interface OnNdefPushCompleteCallback {
        void onNdefPushComplete(NfcEvent event);
    }

    public interface OnTagRemovedListener {
        void onTagRemoved();
    }

    // ---- Foreground dispatch and Android Beam. ----
    //
    // Foreground dispatch is NfcService's. Beam's registrations raise AOSP 34's
    // UnsupportedOperationException (it was removed); their DISABLE twins are
    // removals, so they are no-ops: throwing out of an onPause() teardown
    // would be a regression, not honesty.

    public void enableForegroundDispatch(Activity activity, PendingIntent intent,
            IntentFilter[] filters, String[][] techLists) {
        if (activity == null || intent == null) throw new NullPointerException();
        NfcService.setForegroundDispatch(activity, intent, filters, techLists);
    }

    public void disableForegroundDispatch(Activity activity) {
        NfcService.clearForegroundDispatch(activity);
    }

    /** @deprecated Android Beam was removed in API 34. */
    @Deprecated
    public void setNdefPushMessage(NdefMessage message, Activity activity,
            Activity... activities) {
        throw new UnsupportedOperationException();
    }

    /** @deprecated Android Beam was removed in API 34. */
    @Deprecated
    public void setNdefPushMessageCallback(CreateNdefMessageCallback callback,
            Activity activity, Activity... activities) {
        throw new UnsupportedOperationException();
    }

    /** @deprecated Android Beam was removed in API 34. */
    @Deprecated
    public void setOnNdefPushCompleteCallback(OnNdefPushCompleteCallback callback,
            Activity activity, Activity... activities) {
        throw new UnsupportedOperationException();
    }

    /** @deprecated Android Beam was removed in API 34. */
    @Deprecated
    public void setBeamPushUris(Uri[] uris, Activity activity) {
        throw new UnsupportedOperationException();
    }

    /** @deprecated Android Beam was removed in API 34. */
    @Deprecated
    public void setBeamPushUrisCallback(CreateBeamUrisCallback callback, Activity activity) {
        throw new UnsupportedOperationException();
    }

    /** @deprecated Android Beam was removed in API 34. */
    @Deprecated
    public void enableForegroundNdefPush(Activity activity, NdefMessage message) {
        throw new UnsupportedOperationException();
    }

    /** A removal -- see the block comment above. @deprecated with Beam. */
    @Deprecated
    public void disableForegroundNdefPush(Activity activity) {}

    /** @deprecated Android Beam was removed in API 34. AOSP returns whether
     *  the beam was started; nothing can start one here. */
    @Deprecated
    public boolean invokeBeam(Activity activity) { return false; }

    /** @deprecated Android Beam was removed in API 34. */
    @Deprecated
    public boolean isNdefPushEnabled() { return false; }

    /** AOSP: stop dispatching a tag until it leaves the field, reporting
     *  whether the tag was successfully ignored. Not done here: false, and the
     *  listener is never called, which is what AOSP does when it returns
     *  false. */
    public boolean ignore(Tag tag, int debounceMs, OnTagRemovedListener tagRemovedListener,
            Handler handler) {
        return false;
    }

    /** AOSP: tags go to the callback (on a thread of the service's, not the
     *  main thread) while the activity is resumed, instead of being
     *  dispatched as intents. FLAG_READER_NFC_A/B choose the cards. */
    public void enableReaderMode(Activity activity, ReaderCallback callback, int flags,
            Bundle extras) {
        if (activity == null || callback == null) throw new NullPointerException();
        NfcService.setReaderMode(activity, callback, flags);
    }

    public void disableReaderMode(Activity activity) {
        NfcService.clearReaderMode(activity);
    }
}
