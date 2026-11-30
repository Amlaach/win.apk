// CallScreeningTest -- the caller-ID / dialer half of android.telecom links and
// behaves as "no Telecom here": CallScreeningService, InCallService and Call.
//
// "Me - Caller ID" (com.nfo.me.android) loads its CallScreeningService
// subclass from Application.onCreate; without the base class the define threw
// NoClassDefFoundError and the app died before its first frame. This test
// defines app-style subclasses of all three types (as the app's dex does),
// then checks the answers an app sees:
//   - onBind() is null (Telecom never binds), getCalls() empty, canAddCall() false
//   - respondToCall() is accepted and dropped
//   - CallResponse.Builder round-trips its flags and rejects unknown attachments
//   - requestCallEndpointChange() reports ERROR_ENDPOINT_DOES_NOT_EXIST
//   - Call keeps register/unregister bookkeeping and Details answers can()/hasProperty()
// Plain JVM, in package android.telecom for the package-private constructors.
package android.telecom;

import android.net.Uri;
import android.os.OutcomeReceiver;

import java.util.ArrayList;
import java.util.List;

public class CallScreeningTest {
    static int failures;

    static void check(boolean ok, String what) {
        System.out.println((ok ? "PASS " : "FAIL ") + what);
        if (!ok) failures++;
    }

    // What a caller-ID app ships.
    static class AppScreening extends CallScreeningService {
        final List<Call.Details> screened = new ArrayList<>();
        @Override public void onScreenCall(Call.Details details) {
            screened.add(details);
            respondToCall(details, new CallResponse.Builder()
                    .setDisallowCall(true).setRejectCall(true).setSkipNotification(true).build());
        }
    }

    static class AppInCall extends InCallService {
        @Override public void onCallAdded(Call call) { call.registerCallback(new Call.Callback() { }); }
    }

    static class AppCallback extends Call.Callback {
        @Override public void onStateChanged(Call call, int state) { }
        @Override public void onDetailsChanged(Call call, Call.Details details) { }
        @Override public void onChildrenChanged(Call call, List<Call> children) { }
    }

    public static void main(String[] args) throws Exception {
        // 1. The subclasses define (this is what threw NoClassDefFoundError).
        AppScreening screening = new AppScreening();
        AppInCall inCall = new AppInCall();
        check(CallScreeningService.SERVICE_INTERFACE.equals("android.telecom.CallScreeningService"),
                "CallScreeningService.SERVICE_INTERFACE");
        check(InCallService.SERVICE_INTERFACE.equals("android.telecom.InCallService"),
                "InCallService.SERVICE_INTERFACE");

        // 2. Nothing binds them.
        check(screening.onBind(null) == null, "CallScreeningService.onBind is null");
        check(inCall.onBind(null) == null, "InCallService.onBind is null");
        check(inCall.getCalls().isEmpty(), "InCallService.getCalls is empty");
        check(!inCall.canAddCall(), "InCallService.canAddCall is false");
        check(inCall.getCallAudioState() == null, "InCallService.getCallAudioState is null");
        check(inCall.getCurrentCallEndpoint() == null, "InCallService.getCurrentCallEndpoint is null");
        inCall.setMuted(true);
        inCall.setAudioRoute(CallAudioState.ROUTE_SPEAKER);
        inCall.requestBluetoothAudio(null);
        check(true, "audio route requests are accepted");

        // 3. requestCallEndpointChange fails the way AOSP does for an unknown endpoint.
        final int[] code = {0};
        inCall.requestCallEndpointChange(null, Runnable::run,
                new OutcomeReceiver<Void, CallEndpointException>() {
                    @Override public void onResult(Void r) { code[0] = -1; }
                    @Override public void onError(CallEndpointException e) { code[0] = e.getCode(); }
                });
        check(code[0] == CallEndpointException.ERROR_ENDPOINT_DOES_NOT_EXIST,
                "requestCallEndpointChange -> ERROR_ENDPOINT_DOES_NOT_EXIST (" + code[0] + ")");

        // 4. CallResponse round-trips.
        CallScreeningService.CallResponse r = new CallScreeningService.CallResponse.Builder()
                .setDisallowCall(true).setRejectCall(true).setSilenceCall(false)
                .setSkipCallLog(true).setSkipNotification(true)
                .setCallComposerAttachmentsToShow(
                        CallScreeningService.CallResponse.CALL_COMPOSER_ATTACHMENT_PICTURE
                        | CallScreeningService.CallResponse.CALL_COMPOSER_ATTACHMENT_PRIORITY)
                .build();
        check(r.getDisallowCall() && r.getRejectCall() && !r.getSilenceCall()
                && r.getSkipCallLog() && r.getSkipNotification(), "CallResponse flags");
        check(r.getCallComposerAttachmentsToShow() == 9, "CallResponse attachments");
        CallScreeningService.CallResponse same = new CallScreeningService.CallResponse.Builder()
                .setDisallowCall(true).setRejectCall(true).setSkipCallLog(true).setSkipNotification(true)
                .setCallComposerAttachmentsToShow(9).build();
        check(r.equals(same) && r.hashCode() == same.hashCode()
                && !r.equals(new CallScreeningService.CallResponse.Builder().build()), "CallResponse equals/hashCode");
        check(new CallScreeningService.CallResponse.Builder().build()
                .getCallComposerAttachmentsToShow() == -1, "CallResponse default attachments");
        boolean threw = false;
        try {
            new CallScreeningService.CallResponse.Builder().setCallComposerAttachmentsToShow(1 << 4);
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        check(threw, "CallResponse rejects an unknown attachment bit");

        // 5. A screened call (only the tests can make one) is answered and dropped.
        Call.Details details = new Call.Details(Call.STATE_RINGING, Uri.parse("tel:0500000000"),
                "Caller", Call.Details.DIRECTION_INCOMING,
                Call.Details.CAPABILITY_HOLD | Call.Details.CAPABILITY_MUTE,
                Call.Details.PROPERTY_WIFI);
        screening.onScreenCall(details);
        check(screening.screened.size() == 1, "onScreenCall + respondToCall");
        check(details.can(Call.Details.CAPABILITY_MUTE)
                && !details.can(Call.Details.CAPABILITY_MERGE_CONFERENCE), "Details.can");
        check(details.hasProperty(Call.Details.PROPERTY_WIFI)
                && !details.hasProperty(Call.Details.PROPERTY_RTT), "Details.hasProperty");
        check(details.getCallDirection() == Call.Details.DIRECTION_INCOMING
                && details.getState() == Call.STATE_RINGING, "Details direction/state");
        check(details.getContactDisplayName() == null, "Details.getContactDisplayName is null");
        check(!details.toString().contains("0500000000"), "Details.toString hides the number");
        check(details.equals(details) && details.getId() != null && details.getGatewayInfo() == null,
                "Details id/equals/getGatewayInfo");
        GatewayInfo gw = new GatewayInfo("pkg", Uri.parse("tel:1"), Uri.parse("tel:2"));
        check(!gw.isEmpty() && new GatewayInfo(null, Uri.parse("tel:1"), null).isEmpty(), "GatewayInfo.isEmpty");

        // 6. Call bookkeeping.
        Call call = new Call(details);
        AppCallback cb = new AppCallback();
        call.registerCallback(cb);
        call.registerCallback(cb);
        check(call.callbackCount() == 1, "registerCallback is idempotent");
        inCall.onCallAdded(call);
        check(call.callbackCount() == 2, "onCallAdded registers the app's callback");
        call.unregisterCallback(cb);
        check(call.callbackCount() == 1, "unregisterCallback");
        check(call.getDetails() == details && call.getState() == Call.STATE_RINGING, "Call.getDetails/getState");
        check(call.getChildren().isEmpty() && call.getParent() == null, "Call has no conference");
        check(call.getVideoCall() == null && call.getRttCall() == null && !call.isRttActive(),
                "Call has no video/RTT");
        call.answer(VideoProfile.STATE_AUDIO_ONLY);
        call.reject(false, null);
        call.hold();
        call.unhold();
        call.playDtmfTone('1');
        call.stopDtmfTone();
        call.conference(call);
        call.mergeConference();
        call.splitFromConference();
        call.disconnect();
        check(true, "Call commands are accepted");

        if (failures != 0) {
            System.out.println("FAILED: " + failures);
            System.exit(1);
        }
        System.out.println("ALL PASSED");
    }
}
