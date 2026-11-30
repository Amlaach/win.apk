// android.telecom.CallScreeningService -- the Service a caller-ID / spam app
// publishes so Telecom can ask it whether to allow an incoming call.
//
// The SERVICE half is real: it extends android.app.Service, so an app's
// subclass is a normal component. Caller-ID apps load that subclass early --
// "Me - Caller ID" (com.nfo.me.android) touches it from Application.onCreate,
// and before this class existed the define failed with NoClassDefFoundError
// and the app died before its first frame.
//
// onBind() returns NULL, for the reason ConnectionService gives: there is no
// Telecom here to bind it, and RoleManager reports ROLE_CALL_SCREENING as
// unavailable, so no call ever reaches onScreenCall(). respondToCall() is a
// no-op, which is what AOSP does when the service is not bound to Telecom
// (its adapter is null and the response is dropped).
//
// CallResponse and its Builder are plain value objects, exactly as on AOSP.
//
// Mirrors telecomm/java/android/telecom/CallScreeningService.java; public
// members checked with javap against the SDK's android.jar (API 36); the
// @SystemApi audio-processing flag is left out, as in the SDK.
package android.telecom;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

public abstract class CallScreeningService extends Service {

    public static final String SERVICE_INTERFACE = "android.telecom.CallScreeningService";

    public CallScreeningService() {
    }

    /** Null: Telecom never binds this service here. */
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        return false;
    }

    /** Never called: no call is screened on this platform. */
    public abstract void onScreenCall(Call.Details callDetails);

    /** Dropped, as on AOSP when Telecom has not bound the service. */
    public final void respondToCall(Call.Details callDetails, CallResponse response) {
    }

    public static class CallResponse {
        public static final int CALL_COMPOSER_ATTACHMENT_PICTURE = 1;
        public static final int CALL_COMPOSER_ATTACHMENT_LOCATION = 1 << 1;
        public static final int CALL_COMPOSER_ATTACHMENT_SUBJECT = 1 << 2;
        public static final int CALL_COMPOSER_ATTACHMENT_PRIORITY = 1 << 3;

        private final boolean mShouldDisallowCall;
        private final boolean mShouldRejectCall;
        private final boolean mShouldSilenceCall;
        private final boolean mShouldSkipCallLog;
        private final boolean mShouldSkipNotification;
        private final int mCallComposerAttachmentsToShow;

        private CallResponse(Builder b) {
            mShouldDisallowCall = b.mShouldDisallowCall;
            mShouldRejectCall = b.mShouldRejectCall;
            mShouldSilenceCall = b.mShouldSilenceCall;
            mShouldSkipCallLog = b.mShouldSkipCallLog;
            mShouldSkipNotification = b.mShouldSkipNotification;
            mCallComposerAttachmentsToShow = b.mCallComposerAttachmentsToShow;
        }

        public boolean getDisallowCall() { return mShouldDisallowCall; }
        public boolean getRejectCall() { return mShouldRejectCall; }
        public boolean getSilenceCall() { return mShouldSilenceCall; }
        public boolean getSkipCallLog() { return mShouldSkipCallLog; }
        public boolean getSkipNotification() { return mShouldSkipNotification; }
        public int getCallComposerAttachmentsToShow() { return mCallComposerAttachmentsToShow; }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (o == null || getClass() != o.getClass()) return false;
            CallResponse that = (CallResponse) o;
            return mShouldDisallowCall == that.mShouldDisallowCall
                    && mShouldRejectCall == that.mShouldRejectCall
                    && mShouldSilenceCall == that.mShouldSilenceCall
                    && mShouldSkipCallLog == that.mShouldSkipCallLog
                    && mShouldSkipNotification == that.mShouldSkipNotification
                    && mCallComposerAttachmentsToShow == that.mCallComposerAttachmentsToShow;
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(mShouldDisallowCall, mShouldRejectCall, mShouldSilenceCall,
                    mShouldSkipCallLog, mShouldSkipNotification, mCallComposerAttachmentsToShow);
        }

        public static class Builder {
            private boolean mShouldDisallowCall;
            private boolean mShouldRejectCall;
            private boolean mShouldSilenceCall;
            private boolean mShouldSkipCallLog;
            private boolean mShouldSkipNotification;
            private int mCallComposerAttachmentsToShow = -1;

            public Builder() {
            }

            public Builder setDisallowCall(boolean shouldDisallowCall) {
                mShouldDisallowCall = shouldDisallowCall;
                return this;
            }

            public Builder setRejectCall(boolean shouldRejectCall) {
                mShouldRejectCall = shouldRejectCall;
                return this;
            }

            public Builder setSilenceCall(boolean shouldSilenceCall) {
                mShouldSilenceCall = shouldSilenceCall;
                return this;
            }

            public Builder setSkipCallLog(boolean shouldSkipCallLog) {
                mShouldSkipCallLog = shouldSkipCallLog;
                return this;
            }

            public Builder setSkipNotification(boolean shouldSkipNotification) {
                mShouldSkipNotification = shouldSkipNotification;
                return this;
            }

            /** AOSP: only the four CALL_COMPOSER_ATTACHMENT_* bits are accepted. */
            public Builder setCallComposerAttachmentsToShow(int callComposerAttachmentsToShow) {
                if (callComposerAttachmentsToShow < 0) {
                    return this;
                }
                if ((callComposerAttachmentsToShow
                        & (1 << 4) - 1) != callComposerAttachmentsToShow) {
                    throw new IllegalArgumentException("Attachment types must match the ones"
                            + " defined in CallResponse");
                }
                mCallComposerAttachmentsToShow = callComposerAttachmentsToShow;
                return this;
            }

            public CallResponse build() {
                return new CallResponse(this);
            }
        }
    }
}
