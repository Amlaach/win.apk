// android.telecom.InCallService -- the Service a dialer app publishes so
// Telecom can show it the calls in progress.
//
// Like ConnectionService and CallScreeningService, the SERVICE half is real
// (it extends android.app.Service) and the TELECOM half is honestly empty:
// onBind() returns null, getCalls() is empty, canAddCall() is false, and
// onCallAdded()/onCallRemoved() and the audio callbacks never fire, because
// there is no Telecom here and RoleManager reports ROLE_DIALER as unavailable.
// Caller-ID apps ("Me - Caller ID") ship an InCallService subclass and need
// it to link even though Telecom never binds it.
//
// The audio-route requests (setMuted, setAudioRoute, requestBluetoothAudio)
// are no-ops: they would act on a call's audio, and there is none.
// requestCallEndpointChange() reports ERROR_ENDPOINT_DOES_NOT_EXIST, since no
// endpoint was ever offered through onAvailableCallEndpointsChanged().
//
// Mirrors telecomm/java/android/telecom/InCallService.java; public members
// checked with javap against the SDK's android.jar (API 36).
package android.telecom;

import android.app.Service;
import android.bluetooth.BluetoothDevice;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.OutcomeReceiver;
import android.view.Surface;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;

public abstract class InCallService extends Service {

    public static final String SERVICE_INTERFACE = "android.telecom.InCallService";

    public InCallService() {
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

    public final List<Call> getCalls() {
        return Collections.emptyList();
    }

    public final boolean canAddCall() {
        return false;
    }

    /** @deprecated as on AOSP; null until Telecom reports a state, which it never does here. */
    @Deprecated
    public final CallAudioState getCallAudioState() {
        return null;
    }

    public final void setMuted(boolean state) { }

    /** @deprecated as on AOSP, in favour of requestCallEndpointChange. */
    @Deprecated
    public final void setAudioRoute(int route) { }

    /** @deprecated as on AOSP, in favour of requestCallEndpointChange. */
    @Deprecated
    public final void requestBluetoothAudio(BluetoothDevice bluetoothDevice) { }

    /** Null: AOSP's answer before Telecom reports an endpoint. */
    public final CallEndpoint getCurrentCallEndpoint() {
        return null;
    }

    public final void requestCallEndpointChange(CallEndpoint endpoint, Executor executor,
            OutcomeReceiver<Void, CallEndpointException> callback) {
        if (executor == null || callback == null) {
            return;
        }
        executor.execute(() -> callback.onError(new CallEndpointException(
                "Requested CallEndpoint does not exist",
                CallEndpointException.ERROR_ENDPOINT_DOES_NOT_EXIST)));
    }

    // Callbacks: overridden by the app, never invoked here.
    @Deprecated
    public void onCallAudioStateChanged(CallAudioState audioState) { }
    public void onCallEndpointChanged(CallEndpoint callEndpoint) { }
    public void onAvailableCallEndpointsChanged(List<CallEndpoint> availableEndpoints) { }
    public void onMuteStateChanged(boolean isMuted) { }
    public void onBringToForeground(boolean showDialpad) { }
    public void onCallAdded(Call call) { }
    public void onCallRemoved(Call call) { }
    public void onCanAddCallChanged(boolean canAddCall) { }
    public void onSilenceRinger() { }
    public void onConnectionEvent(Call call, String event, Bundle extras) { }

    /** A call's video session. No instance exists here: Call.getVideoCall() is null. */
    public abstract static class VideoCall {

        public VideoCall() {
        }

        public abstract void registerCallback(VideoCall.Callback callback);
        public abstract void registerCallback(VideoCall.Callback callback, Handler handler);
        public abstract void unregisterCallback(VideoCall.Callback callback);
        public abstract void setCamera(String cameraId);
        public abstract void setPreviewSurface(Surface surface);
        public abstract void setDisplaySurface(Surface surface);
        public abstract void setDeviceOrientation(int rotation);
        public abstract void setZoom(float value);
        public abstract void sendSessionModifyRequest(VideoProfile requestProfile);
        public abstract void sendSessionModifyResponse(VideoProfile responseProfile);
        public abstract void requestCameraCapabilities();
        public abstract void requestCallDataUsage();
        public abstract void setPauseImage(Uri uri);

        public abstract static class Callback {
            public Callback() {
            }

            public abstract void onSessionModifyRequestReceived(VideoProfile videoProfile);
            public abstract void onSessionModifyResponseReceived(int status,
                    VideoProfile requestedProfile, VideoProfile responseProfile);
            public abstract void onCallSessionEvent(int event);
            public abstract void onPeerDimensionsChanged(int width, int height);
            public abstract void onVideoQualityChanged(int videoQuality);
            public abstract void onCallDataUsageChanged(long dataUsage);
            public abstract void onCameraCapabilitiesChanged(
                    VideoProfile.CameraCapabilities cameraCapabilities);
        }
    }
}
