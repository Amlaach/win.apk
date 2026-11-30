// android.telecom.GatewayInfo -- the gateway (calling-card style) number an
// outgoing call was routed through, as Call.Details.getGatewayInfo() reports it.
//
// A plain Parcelable value object, as on AOSP. Nothing here creates one for a
// call: getGatewayInfo() is null, which is AOSP's answer for a call placed
// without a gateway. The class exists so that the getter's type links.
//
// Mirrors telecomm/java/android/telecom/GatewayInfo.java; public members
// checked with javap against the SDK's android.jar (API 36).
package android.telecom;

import android.net.Uri;
import android.os.Parcel;
import android.os.Parcelable;
import android.text.TextUtils;

public class GatewayInfo implements Parcelable {

    private final String mGatewayProviderPackageName;
    private final Uri mGatewayAddress;
    private final Uri mOriginalAddress;

    public GatewayInfo(String packageName, Uri gatewayUri, Uri originalAddress) {
        mGatewayProviderPackageName = packageName;
        mGatewayAddress = gatewayUri;
        mOriginalAddress = originalAddress;
    }

    public String getGatewayProviderPackageName() { return mGatewayProviderPackageName; }
    public Uri getGatewayAddress() { return mGatewayAddress; }
    public Uri getOriginalAddress() { return mOriginalAddress; }

    /** AOSP: empty when either the provider package or the gateway address is missing. */
    public boolean isEmpty() {
        return TextUtils.isEmpty(mGatewayProviderPackageName) || mGatewayAddress == null;
    }

    public static final Parcelable.Creator<GatewayInfo> CREATOR = new Parcelable.Creator<GatewayInfo>() {
        @Override
        public GatewayInfo createFromParcel(Parcel source) {
            String gatewayPackageName = source.readString();
            Uri gatewayUri = Uri.CREATOR.createFromParcel(source);
            Uri originalAddress = Uri.CREATOR.createFromParcel(source);
            return new GatewayInfo(gatewayPackageName, gatewayUri, originalAddress);
        }

        @Override
        public GatewayInfo[] newArray(int size) {
            return new GatewayInfo[size];
        }
    };

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel destination, int flags) {
        destination.writeString(mGatewayProviderPackageName);
        Uri.writeToParcel(destination, mGatewayAddress);
        Uri.writeToParcel(destination, mOriginalAddress);
    }
}
