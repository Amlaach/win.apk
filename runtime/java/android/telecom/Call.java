// android.telecom.Call -- a call as an InCallService (dialer) sees it, and
// Call.Details, the snapshot a CallScreeningService is asked to screen.
//
// These exist so that caller-ID and dialer apps LINK: their InCallService and
// CallScreeningService subclasses, and the Call.Callback subclasses they keep,
// name these types in their signatures. On AOSP every instance is created by
// Telecom (the constructors are @hide); here there is no Telecom, so no Call
// and no Details is ever handed to an app. InCallService.getCalls() is empty
// and onCallAdded()/onScreenCall() never fire.
//
// The package-private constructors are for the runtime's own tests. The
// command methods (answer, reject, disconnect, hold, ...) are no-ops, which is
// what AOSP's do once a call is gone: they only send to the InCallAdapter, and
// nothing is on the other end. Callbacks are kept and removed for real, so an
// app that pairs register/unregister sees consistent bookkeeping.
//
// Not carried: getVideoCall() returns null (no video calling), getRttCall()
// returns null and isRttActive() false, getGatewayInfo() returns null (no
// gateway call). The @SystemApi members (transfer, background audio
// processing) are left out, as in the SDK.
//
// Mirrors telecomm/java/android/telecom/Call.java; constants and public
// members checked with javap against the SDK's android.jar (API 36).
package android.telecom;

import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public final class Call {

    public static final int STATE_NEW = 0;
    public static final int STATE_DIALING = 1;
    public static final int STATE_RINGING = 2;
    public static final int STATE_HOLDING = 3;
    public static final int STATE_ACTIVE = 4;
    public static final int STATE_DISCONNECTED = 7;
    public static final int STATE_SELECT_PHONE_ACCOUNT = 8;
    public static final int STATE_CONNECTING = 9;
    public static final int STATE_DISCONNECTING = 10;
    public static final int STATE_PULLING_CALL = 11;
    public static final int STATE_AUDIO_PROCESSING = 12;
    public static final int STATE_SIMULATED_RINGING = 13;

    public static final int REJECT_REASON_DECLINED = 1;
    public static final int REJECT_REASON_UNWANTED = 2;

    public static final String AVAILABLE_PHONE_ACCOUNTS = "selectPhoneAccountAccounts";
    public static final String EXTRA_LAST_EMERGENCY_CALLBACK_TIME_MILLIS =
            "android.telecom.extra.LAST_EMERGENCY_CALLBACK_TIME_MILLIS";
    public static final String EXTRA_SILENT_RINGING_REQUESTED =
            "android.telecom.extra.SILENT_RINGING_REQUESTED";
    public static final String EXTRA_SUGGESTED_PHONE_ACCOUNTS =
            "android.telecom.extra.SUGGESTED_PHONE_ACCOUNTS";
    public static final String EXTRA_IS_SUPPRESSED_BY_DO_NOT_DISTURB =
            "android.telecom.extra.IS_SUPPRESSED_BY_DO_NOT_DISTURB";
    public static final String EXTRA_ASSERTED_DISPLAY_NAME =
            "android.telecom.extra.ASSERTED_DISPLAY_NAME";
    public static final String EXTRA_IS_BUSINESS_CALL =
            "android.telecom.extra.IS_BUSINESS_CALL";
    public static final String EVENT_DISPLAY_DIAGNOSTIC_MESSAGE =
            "android.telecom.event.DISPLAY_DIAGNOSTIC_MESSAGE";
    public static final String EVENT_CLEAR_DIAGNOSTIC_MESSAGE =
            "android.telecom.event.CLEAR_DIAGNOSTIC_MESSAGE";
    public static final String EXTRA_DIAGNOSTIC_MESSAGE_ID =
            "android.telecom.extra.DIAGNOSTIC_MESSAGE_ID";
    public static final String EXTRA_DIAGNOSTIC_MESSAGE =
            "android.telecom.extra.DIAGNOSTIC_MESSAGE";

    private final Details mDetails;
    private final List<Callback> mCallbacks = new CopyOnWriteArrayList<>();

    /** Runtime tests only: on AOSP only Telecom creates calls. */
    Call(Details details) {
        mDetails = details;
    }

    public Details getDetails() { return mDetails; }

    /** @deprecated use getDetails().getState(), as on AOSP. */
    @Deprecated
    public int getState() { return mDetails.getState(); }

    public Call getParent() { return null; }
    public Call getGenericConferenceActiveChildCall() { return null; }
    public List<Call> getChildren() { return Collections.emptyList(); }
    public List<Call> getConferenceableCalls() { return Collections.emptyList(); }
    public List<String> getCannedTextResponses() { return null; }
    public String getRemainingPostDialSequence() { return null; }
    public InCallService.VideoCall getVideoCall() { return null; }
    public RttCall getRttCall() { return null; }
    public boolean isRttActive() { return false; }

    // Commands: sent to Telecom on AOSP; nothing receives them here.
    public void answer(int videoState) { }
    public void deflect(Uri address) { }
    public void reject(boolean rejectWithMessage, String textMessage) { }
    public void reject(int rejectReason) { }
    public void disconnect() { }
    public void hold() { }
    public void unhold() { }
    public void playDtmfTone(char digit) { }
    public void stopDtmfTone() { }
    public void postDialContinue(boolean proceed) { }
    public void phoneAccountSelected(PhoneAccountHandle accountHandle, boolean setDefault) { }
    public void conference(Call callToConferenceWith) { }
    public void splitFromConference() { }
    public void mergeConference() { }
    public void swapConference() { }
    public void addConferenceParticipants(List<Uri> participants) { }
    public void pullExternalCall() { }
    public void sendCallEvent(String event, Bundle extras) { }
    public void sendRttRequest() { }
    public void respondToRttRequest(int id, boolean accept) { }
    public void stopRtt() { }
    public void handoverTo(PhoneAccountHandle toHandle, int videoState, Bundle extras) { }
    public void putExtras(Bundle extras) { }
    public void removeExtras(List<String> keys) { }
    public void removeExtras(String... keys) { }

    public void registerCallback(Callback callback) {
        registerCallback(callback, null);
    }

    public void registerCallback(Callback callback, Handler handler) {
        if (callback != null && !mCallbacks.contains(callback)) {
            mCallbacks.add(callback);
        }
    }

    public void unregisterCallback(Callback callback) {
        if (callback != null) {
            mCallbacks.remove(callback);
        }
    }

    /** Runtime tests only. */
    int callbackCount() { return mCallbacks.size(); }

    @Override
    public String toString() {
        return "Call [state: " + stateToString(mDetails.getState()) + ", details: " + mDetails + "]";
    }

    private static String stateToString(int state) {
        switch (state) {
            case STATE_NEW: return "NEW";
            case STATE_RINGING: return "RINGING";
            case STATE_DIALING: return "DIALING";
            case STATE_ACTIVE: return "ACTIVE";
            case STATE_HOLDING: return "HOLDING";
            case STATE_DISCONNECTED: return "DISCONNECTED";
            case STATE_CONNECTING: return "CONNECTING";
            case STATE_DISCONNECTING: return "DISCONNECTING";
            case STATE_SELECT_PHONE_ACCOUNT: return "SELECT_PHONE_ACCOUNT";
            case STATE_SIMULATED_RINGING: return "SIMULATED_RINGING";
            case STATE_AUDIO_PROCESSING: return "AUDIO_PROCESSING";
            case STATE_PULLING_CALL: return "PULLING_CALL";
            default: return "UNKNOWN";
        }
    }

    public abstract static class Callback {
        public static final int HANDOVER_FAILURE_DEST_APP_REJECTED = 1;
        public static final int HANDOVER_FAILURE_NOT_SUPPORTED = 2;
        public static final int HANDOVER_FAILURE_USER_REJECTED = 3;
        public static final int HANDOVER_FAILURE_ONGOING_EMERGENCY_CALL = 4;
        public static final int HANDOVER_FAILURE_UNKNOWN = 5;

        public Callback() {
        }

        public void onStateChanged(Call call, int state) { }
        public void onParentChanged(Call call, Call parent) { }
        public void onChildrenChanged(Call call, List<Call> children) { }
        public void onDetailsChanged(Call call, Details details) { }
        public void onCannedTextResponsesLoaded(Call call, List<String> cannedTextResponses) { }
        public void onPostDialWait(Call call, String remainingPostDialSequence) { }
        public void onVideoCallChanged(Call call, InCallService.VideoCall videoCall) { }
        public void onCallDestroyed(Call call) { }
        public void onConferenceableCallsChanged(Call call, List<Call> conferenceableCalls) { }
        public void onConnectionEvent(Call call, String event, Bundle extras) { }
        public void onRttModeChanged(Call call, int mode) { }
        public void onRttStatusChanged(Call call, boolean enabled, RttCall rttCall) { }
        public void onRttRequest(Call call, int id) { }
        public void onRttInitiationFailure(Call call, int reason) { }
        public void onHandoverComplete(Call call) { }
        public void onHandoverFailed(Call call, int failureReason) { }
    }

    public static final class RttCall {
        public static final int RTT_MODE_FULL = 1;
        public static final int RTT_MODE_HCO = 2;
        public static final int RTT_MODE_VCO = 3;

        private int mRttMode = RTT_MODE_FULL;

        RttCall() {
        }

        public int getRttAudioMode() { return mRttMode; }
        public void setRttMode(int mode) { mRttMode = mode; }

        /** No RTT stream exists here; AOSP throws IOException on a closed pipe. */
        public void write(String input) throws IOException {
            throw new IOException("RTT is not available");
        }

        @Deprecated
        public String read() { return null; }

        public String readImmediately() throws IOException { return null; }
    }

    public static class Details {
        public static final int CAPABILITY_HOLD = 0x00000001;
        public static final int CAPABILITY_SUPPORT_HOLD = 0x00000002;
        public static final int CAPABILITY_MERGE_CONFERENCE = 0x00000004;
        public static final int CAPABILITY_SWAP_CONFERENCE = 0x00000008;
        public static final int CAPABILITY_RESPOND_VIA_TEXT = 0x00000020;
        public static final int CAPABILITY_MUTE = 0x00000040;
        public static final int CAPABILITY_MANAGE_CONFERENCE = 0x00000080;
        public static final int CAPABILITY_SUPPORTS_VT_LOCAL_RX = 0x00000100;
        public static final int CAPABILITY_SUPPORTS_VT_LOCAL_TX = 0x00000200;
        public static final int CAPABILITY_SUPPORTS_VT_LOCAL_BIDIRECTIONAL =
                CAPABILITY_SUPPORTS_VT_LOCAL_RX | CAPABILITY_SUPPORTS_VT_LOCAL_TX;
        public static final int CAPABILITY_SUPPORTS_VT_REMOTE_RX = 0x00000400;
        public static final int CAPABILITY_SUPPORTS_VT_REMOTE_TX = 0x00000800;
        public static final int CAPABILITY_SUPPORTS_VT_REMOTE_BIDIRECTIONAL =
                CAPABILITY_SUPPORTS_VT_REMOTE_RX | CAPABILITY_SUPPORTS_VT_REMOTE_TX;
        public static final int CAPABILITY_SEPARATE_FROM_CONFERENCE = 0x00001000;
        public static final int CAPABILITY_DISCONNECT_FROM_CONFERENCE = 0x00002000;
        public static final int CAPABILITY_CAN_PAUSE_VIDEO = 0x00100000;
        public static final int CAPABILITY_CANNOT_DOWNGRADE_VIDEO_TO_AUDIO = 0x00400000;
        public static final int CAPABILITY_CAN_PULL_CALL = 0x00800000;
        public static final int CAPABILITY_SUPPORT_DEFLECT = 0x01000000;
        public static final int CAPABILITY_ADD_PARTICIPANT = 0x02000000;
        public static final int CAPABILITY_REMOTE_PARTY_SUPPORTS_RTT = 0x10000000;

        public static final int PROPERTY_CONFERENCE = 0x00000001;
        public static final int PROPERTY_GENERIC_CONFERENCE = 0x00000002;
        public static final int PROPERTY_EMERGENCY_CALLBACK_MODE = 0x00000004;
        public static final int PROPERTY_WIFI = 0x00000008;
        public static final int PROPERTY_HIGH_DEF_AUDIO = 0x00000010;
        public static final int PROPERTY_ENTERPRISE_CALL = 0x00000020;
        public static final int PROPERTY_IS_EXTERNAL_CALL = 0x00000040;
        public static final int PROPERTY_HAS_CDMA_VOICE_PRIVACY = 0x00000080;
        public static final int PROPERTY_SELF_MANAGED = 0x00000100;
        public static final int PROPERTY_ASSISTED_DIALING = 0x00000200;
        public static final int PROPERTY_RTT = 0x00000400;
        public static final int PROPERTY_NETWORK_IDENTIFIED_EMERGENCY_CALL = 0x00000800;
        public static final int PROPERTY_VOIP_AUDIO_MODE = 0x00001000;
        public static final int PROPERTY_IS_ADHOC_CONFERENCE = 0x00002000;
        public static final int PROPERTY_CROSS_SIM = 0x00004000;
        public static final int PROPERTY_IS_TRANSACTIONAL = 0x00008000;

        public static final int DIRECTION_UNKNOWN = -1;
        public static final int DIRECTION_INCOMING = 0;
        public static final int DIRECTION_OUTGOING = 1;

        private final int mState;
        private final Uri mHandle;
        private final int mHandlePresentation;
        private final String mCallerDisplayName;
        private final int mCallDirection;
        private final int mCallCapabilities;
        private final int mCallProperties;
        private final Bundle mExtras;
        private final String mId;
        private static int sNextId;

        /** Runtime tests only: on AOSP only Telecom creates call details. */
        Details(int state, Uri handle, String callerDisplayName, int callDirection,
                int capabilities, int properties) {
            mState = state;
            mHandle = handle;
            mHandlePresentation = TelecomManager.PRESENTATION_ALLOWED;
            mCallerDisplayName = callerDisplayName;
            mCallDirection = callDirection;
            mCallCapabilities = capabilities;
            mCallProperties = properties;
            mExtras = new Bundle();
            synchronized (Details.class) {
                mId = "TC@" + (++sNextId);
            }
        }

        /** AOSP compares every field Telecom fills; these are the ones a Details here has. */
        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Details)) {
                return false;
            }
            Details d = (Details) o;
            return mState == d.mState
                    && java.util.Objects.equals(mHandle, d.mHandle)
                    && mHandlePresentation == d.mHandlePresentation
                    && java.util.Objects.equals(mCallerDisplayName, d.mCallerDisplayName)
                    && mCallDirection == d.mCallDirection
                    && mCallCapabilities == d.mCallCapabilities
                    && mCallProperties == d.mCallProperties
                    && java.util.Objects.equals(mId, d.mId);
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(mState, mHandle, mHandlePresentation, mCallerDisplayName,
                    mCallDirection, mCallCapabilities, mCallProperties, mId);
        }

        public static boolean can(int capabilities, int capability) {
            return (capabilities & capability) == capability;
        }

        public boolean can(int capability) { return can(mCallCapabilities, capability); }

        public static boolean hasProperty(int properties, int property) {
            return (properties & property) == property;
        }

        public boolean hasProperty(int property) { return hasProperty(mCallProperties, property); }

        public static String capabilitiesToString(int capabilities) {
            return "[Capabilities: 0x" + Integer.toHexString(capabilities) + "]";
        }

        public static String propertiesToString(int properties) {
            return "[Properties: 0x" + Integer.toHexString(properties) + "]";
        }

        public final int getState() { return mState; }
        /** Telecom's id for the call; the tests' calls number themselves. */
        public String getId() { return mId; }
        public Uri getHandle() { return mHandle; }
        public int getHandlePresentation() { return mHandlePresentation; }
        public String getCallerDisplayName() { return mCallerDisplayName; }
        public int getCallerDisplayNamePresentation() { return mHandlePresentation; }
        /** Telecom's contacts lookup; nothing performs it here. */
        public String getContactDisplayName() { return null; }
        public Uri getContactPhotoUri() { return null; }
        public PhoneAccountHandle getAccountHandle() { return null; }
        public GatewayInfo getGatewayInfo() { return null; }
        public int getCallCapabilities() { return mCallCapabilities; }
        public int getCallProperties() { return mCallProperties; }
        public int getCallerNumberVerificationStatus() {
            return Connection.VERIFICATION_STATUS_NOT_VERIFIED;
        }
        public DisconnectCause getDisconnectCause() { return null; }
        public final long getConnectTimeMillis() { return 0; }
        public long getCreationTimeMillis() { return 0; }
        public int getVideoState() { return VideoProfile.STATE_AUDIO_ONLY; }
        public StatusHints getStatusHints() { return null; }
        public Bundle getExtras() { return mExtras; }
        public Bundle getIntentExtras() { return null; }
        public int getCallDirection() { return mCallDirection; }

        @Override
        public String toString() {
            return "[id: " + mId + ", state: " + stateToString(mState) + ", pa: null, hdl: "
                    + (mHandle == null ? "null" : "***") + ", hdlPres: " + mHandlePresentation
                    + ", caps: " + capabilitiesToString(mCallCapabilities)
                    + ", props: " + propertiesToString(mCallProperties) + "]";
        }
    }
}
