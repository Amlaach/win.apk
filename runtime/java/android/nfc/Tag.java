// android.nfc.Tag
//
// A discovered NFC tag, delivered to NfcAdapter.ReaderCallback.onTagDiscovered
// and in the tag-dispatch intents (EXTRA_TAG). On Win.apk a tag is a card in a
// contactless reader on the PC (NfcService, over PC/SC); its technologies
// (android.nfc.tech) talk to that card through the macapk* methods below,
// which are not API (AOSP's Tag reaches the NFC service through INfcTag the
// same way). Mirrors packages/modules/Nfc framework/java/android/nfc/Tag.java.
package android.nfc;

import android.os.Bundle;
import android.os.Parcel;
import android.os.Parcelable;

import java.io.IOException;

public final class Tag implements Parcelable {

    private final byte[] mId;
    private final String[] mTechList;
    private final Bundle[] mTechExtras;
    /** The card's handle in this process's NfcService; 0 for a tag that is no card. */
    private final int mServiceHandle;

    Tag() { this(new byte[0], new String[0], null, 0); }

    Tag(byte[] id, String[] techList) { this(id, techList, null, 0); }

    Tag(byte[] id, String[] techList, Bundle[] techExtras, int serviceHandle) {
        mId = id != null ? id : new byte[0];
        mTechList = techList != null ? techList : new String[0];
        mTechExtras = techExtras != null && techExtras.length == mTechList.length
                ? techExtras : new Bundle[mTechList.length];
        mServiceHandle = serviceHandle;
    }

    public byte[] getId() { return mId; }
    public String[] getTechList() { return mTechList.clone(); }

    @Override public String toString() {
        StringBuilder sb = new StringBuilder("TAG: Tech [");
        for (int i = 0; i < mTechList.length; i++) {
            sb.append(mTechList[i]);
            if (i < mTechList.length - 1) sb.append(", ");
        }
        return sb.append("]").toString();
    }

    // ---- for android.nfc.tech (not API) ----

    /** Whether the tag has the technology (its class name, "android.nfc.tech.IsoDep"). */
    public boolean macapkHasTech(String tech) {
        for (String t : mTechList) if (t.equals(tech)) return true;
        return false;
    }

    /** The technology's extras (AOSP's per-technology Bundle: "sak", "atqa",
     *  "appdata", "protinfo", "histbytes", "hiresp"), empty when none. */
    public Bundle macapkTechExtras(String tech) {
        for (int i = 0; i < mTechList.length; i++) {
            if (mTechList[i].equals(tech)) return mTechExtras[i] != null ? mTechExtras[i] : new Bundle();
        }
        return new Bundle();
    }

    /** A technology connects: TagLostException when the card left the field. */
    public void macapkConnect() throws IOException {
        if (!NfcService.present(mServiceHandle)) throw new TagLostException("Tag was lost.");
    }

    /** Whether the card is still in the reader's field. */
    public boolean macapkPresent() { return NfcService.present(mServiceHandle); }

    /** One exchange with the card: an APDU (`raw` false) or a raw frame. */
    public byte[] macapkTransceive(byte[] data, boolean raw) throws IOException {
        return NfcService.transceive(mServiceHandle, data, raw);
    }

    public int macapkMaxTransceiveLength() { return NfcService.MAX_TRANSCEIVE; }

    public void macapkSetTimeout(int ms) { NfcService.setTimeout(mServiceHandle, ms); }

    public int macapkGetTimeout() { return NfcService.getTimeout(mServiceHandle); }

    // PARCELABLE on AOSP: a Tag arrives as an Intent extra. The handle goes
    // with it, so a tag read back from a Parcel in this process still reaches
    // its card.
    @Override public int describeContents() { return 0; }

    @Override public void writeToParcel(Parcel dest, int flags) {
        dest.writeByteArray(mId);
        dest.writeStringArray(mTechList);
        dest.writeInt(mTechExtras.length);
        for (Bundle b : mTechExtras) dest.writeBundle(b != null ? b : new Bundle());
        dest.writeInt(mServiceHandle);
    }

    public static final Creator<Tag> CREATOR = new Creator<Tag>() {
        @Override public Tag createFromParcel(Parcel in) {
            byte[] id = in.createByteArray();
            String[] techList = in.createStringArray();
            Bundle[] extras = new Bundle[in.readInt()];
            for (int i = 0; i < extras.length; i++) extras[i] = in.readBundle();
            int handle = in.readInt();
            return new Tag(id, techList, extras, handle);
        }

        @Override public Tag[] newArray(int size) {
            return new Tag[size];
        }
    };
}
