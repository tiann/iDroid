// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.annotation.TargetApi;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.telecom.Call;
import android.telecom.CallAudioState;
import android.telecom.CallEndpoint;
import android.telecom.InCallService;
import android.telecom.VideoProfile;
import android.util.Log;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Optional Telecom {@link InCallService} used only when the user sets iDroid as Android's
 * default Phone app ({@code ROLE_DIALER}).
 *
 * Outgoing calls initiated by iOS Phone are matched by direction, handle, and timestamp so
 * iDroid binds the exact {@link Call} instance without showing Android's dialer UI. Any other
 * call (incoming calls, waiting calls, or calls started outside iDroid) stays strictly separate
 * and is surfaced through a notification and {@link InCallActivity}.
 */
@SuppressWarnings("deprecation")  // setAudioRoute for API < 34
public final class IdroidInCallService extends InCallService {
    private static final String TAG = "iDroid";
    private static final String CHANNEL_ID = "idroid_calls";
    private static final int NOTIFICATION_ID = 4949;
    static final String ACTION_ANSWER = "dev.idroid.panel.CALL_ANSWER";
    static final String ACTION_DECLINE = "dev.idroid.panel.CALL_DECLINE";
    static final String ACTION_HANGUP = "dev.idroid.panel.CALL_HANGUP";

    private static volatile IdroidInCallService instance;
    private static volatile Call ownedCall;
    private static volatile Call externalCall;
    private static final List<ExternalListener> externalListeners = new CopyOnWriteArrayList<>();

    private volatile List<CallEndpoint> availableEndpoints;
    private volatile boolean mutedState;
    private volatile boolean speakerState;

    interface ExternalListener {
        void onExternalCallChanged(Call call);
    }

    private final Call.Callback ownedCallback = new Call.Callback() {
        @Override
        public void onStateChanged(Call call, int state) {
            if (call != ownedCall) return;
            CallLink.onOwnedCallState(call, mapState(state));
            if (state == Call.STATE_DISCONNECTED) {
                clearOwned(call);
            }
        }

        @Override
        public void onCallDestroyed(Call call) {
            if (call != ownedCall) return;
            CallLink.onOwnedCallState(call, CallLink.STATE_DISCONNECTED);
            clearOwned(call);
        }
    };

    private final Call.Callback externalCallback = new Call.Callback() {
        @Override
        public void onStateChanged(Call call, int state) {
            if (call != externalCall) return;
            if (state == Call.STATE_DISCONNECTED) {
                clearExternal(call);
            } else {
                updateExternalNotification(call);
                notifyExternalListeners(call);
            }
        }

        @Override
        public void onCallDestroyed(Call call) {
            if (call != externalCall) return;
            clearExternal(call);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        ensureChannel(this);
        instance = this;
        Log.i(TAG, "IdroidInCallService bound");
    }

    @Override
    public void onDestroy() {
        Call oldOwned = ownedCall;
        if (oldOwned != null) {
            oldOwned.unregisterCallback(ownedCallback);
            ownedCall = null;
        }
        Call oldExternal = externalCall;
        if (oldExternal != null) {
            oldExternal.unregisterCallback(externalCallback);
            externalCall = null;
        }
        cancelNotification();
        notifyExternalListeners(null);
        if (instance == this) instance = null;
        Log.i(TAG, "IdroidInCallService unbound");
        super.onDestroy();
    }

    @Override
    public void onCallAdded(Call call) {
        super.onCallAdded(call);
        if (call == null) return;
        boolean outgoing = isOutgoingCall(call);
        String number = handleNumber(call);
        if (outgoing && ownedCall == null && CallLink.tryBindOwnedCall(call, number)) {
            ownedCall = call;
            call.registerCallback(ownedCallback);
            CallLink.onOwnedCallState(call, mapState(call.getState()));
            Log.i(TAG, "IdroidInCallService: bound outgoing iOS call (Android UI suppressed)");
            return;
        }
        // Unrelated call (incoming, waiting, or started outside iDroid): keep completely separate.
        if (externalCall != null && externalCall != call) {
            externalCall.unregisterCallback(externalCallback);
        }
        externalCall = call;
        call.registerCallback(externalCallback);
        updateExternalNotification(call);
        notifyExternalListeners(call);
        launchExternalUi();
        Log.i(TAG, "IdroidInCallService: external call surfaced via InCallActivity");
    }

    @Override
    public void onCallRemoved(Call call) {
        super.onCallRemoved(call);
        if (call == ownedCall) {
            CallLink.onOwnedCallState(call, CallLink.STATE_DISCONNECTED);
            clearOwned(call);
        }
        if (call == externalCall) {
            clearExternal(call);
        }
    }

    @Override
    public void onCallAudioStateChanged(CallAudioState audioState) {
        super.onCallAudioStateChanged(audioState);
        if (audioState == null) return;
        mutedState = audioState.isMuted();
        speakerState = (audioState.getRoute() & CallAudioState.ROUTE_SPEAKER) != 0;
    }

    @Override
    @TargetApi(34)
    public void onAvailableCallEndpointsChanged(List<CallEndpoint> endpoints) {
        super.onAvailableCallEndpointsChanged(endpoints);
        availableEndpoints = endpoints;
    }

    @Override
    @TargetApi(34)
    public void onCallEndpointChanged(CallEndpoint endpoint) {
        super.onCallEndpointChanged(endpoint);
        if (endpoint != null) {
            speakerState = endpoint.getEndpointType() == CallEndpoint.TYPE_SPEAKER;
        }
    }

    @Override
    public void onMuteStateChanged(boolean isMuted) {
        super.onMuteStateChanged(isMuted);
        mutedState = isMuted;
    }

    static boolean isBound() {
        return instance != null;
    }

    static Call getExternalCall() {
        return externalCall;
    }

    static boolean isMutedState() {
        IdroidInCallService svc = instance;
        return svc != null && svc.mutedState;
    }

    static boolean isSpeakerState() {
        IdroidInCallService svc = instance;
        return svc != null && svc.speakerState;
    }

    static void addExternalListener(ExternalListener l) {
        externalListeners.add(l);
    }

    static void removeExternalListener(ExternalListener l) {
        externalListeners.remove(l);
    }

    static boolean hangupOwned(Call expected) {
        IdroidInCallService svc = instance;
        if (svc == null || expected == null || expected != ownedCall) return false;
        try {
            expected.disconnect();
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "IdroidInCallService: disconnect failed", e);
            return false;
        }
    }

    static boolean setMutedOwned(Call expected, boolean muted) {
        IdroidInCallService svc = instance;
        if (svc == null || expected == null || expected != ownedCall) return false;
        try {
            svc.setMuted(muted);
            svc.mutedState = muted;
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "IdroidInCallService: setMuted failed", e);
            return false;
        }
    }

    static boolean setSpeakerOwned(Call expected, boolean speaker) {
        IdroidInCallService svc = instance;
        if (svc == null || expected == null || expected != ownedCall) return false;
        return svc.applySpeaker(speaker);
    }

    static void answerExternal() {
        Call call = externalCall;
        if (call == null) return;
        try {
            call.answer(VideoProfile.STATE_AUDIO_ONLY);
        } catch (RuntimeException e) {
            Log.w(TAG, "IdroidInCallService: answerExternal failed", e);
        }
    }

    static void hangupExternal() {
        Call call = externalCall;
        if (call == null) return;
        try {
            if (call.getState() == Call.STATE_RINGING) call.reject(false, null);
            else call.disconnect();
        } catch (RuntimeException e) {
            Log.w(TAG, "IdroidInCallService: hangupExternal failed", e);
        }
    }

    static void setMutedExternal(boolean muted) {
        IdroidInCallService svc = instance;
        if (svc == null || externalCall == null) return;
        try {
            svc.setMuted(muted);
            svc.mutedState = muted;
        } catch (RuntimeException ignored) {
        }
    }

    static void setSpeakerExternal(boolean speaker) {
        IdroidInCallService svc = instance;
        if (svc == null || externalCall == null) return;
        svc.applySpeaker(speaker);
    }

    static String handleNumber(Call call) {
        if (call == null || call.getDetails() == null) return "";
        Uri handle = call.getDetails().getHandle();
        if (handle == null) return "";
        String ssp = handle.getSchemeSpecificPart();
        return ssp == null ? "" : ssp;
    }

    static String stateLabel(int state) {
        switch (state) {
            case Call.STATE_RINGING: return "Incoming call";
            case Call.STATE_CONNECTING: return "Connecting";
            case Call.STATE_DIALING: return "Dialing";
            case Call.STATE_ACTIVE: return "Active";
            case Call.STATE_HOLDING: return "On hold";
            case Call.STATE_DISCONNECTING: return "Ending";
            case Call.STATE_DISCONNECTED: return "Ended";
            default: return "Call";
        }
    }

    private boolean applySpeaker(boolean speaker) {
        try {
            if (Build.VERSION.SDK_INT >= 34 && Api34.requestSpeaker(this, availableEndpoints, speaker)) {
                speakerState = speaker;
                return true;
            }
            setAudioRoute(speaker ? CallAudioState.ROUTE_SPEAKER : CallAudioState.ROUTE_EARPIECE);
            speakerState = speaker;
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "IdroidInCallService: applySpeaker failed", e);
            return false;
        }
    }

    private void clearOwned(Call call) {
        if (ownedCall == call) {
            call.unregisterCallback(ownedCallback);
            ownedCall = null;
        }
    }

    private void clearExternal(Call call) {
        if (externalCall == call) {
            call.unregisterCallback(externalCallback);
            externalCall = null;
            cancelNotification();
            notifyExternalListeners(null);
        }
    }

    private static void notifyExternalListeners(Call call) {
        for (ExternalListener l : externalListeners) l.onExternalCallChanged(call);
    }

    private static int mapState(int telecomState) {
        switch (telecomState) {
            case Call.STATE_CONNECTING: return CallLink.STATE_CONNECTING;
            case Call.STATE_DIALING: return CallLink.STATE_DIALING;
            case Call.STATE_ACTIVE: return CallLink.STATE_ACTIVE;
            case Call.STATE_HOLDING: return CallLink.STATE_HOLDING;
            case Call.STATE_DISCONNECTED: return CallLink.STATE_DISCONNECTED;
            default: return 0;
        }
    }

    private static boolean isOutgoingCall(Call call) {
        Call.Details details = call.getDetails();
        if (Build.VERSION.SDK_INT >= 29 && details != null) {
            return Api29.isOutgoing(details);
        }
        int s = call.getState();
        return s == Call.STATE_CONNECTING || s == Call.STATE_DIALING || s == Call.STATE_SELECT_PHONE_ACCOUNT;
    }

    private void launchExternalUi() {
        Intent i = new Intent(this, InCallActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            startActivity(i);
        } catch (RuntimeException e) {
            Log.w(TAG, "IdroidInCallService: cannot launch InCallActivity", e);
        }
    }

    private void updateExternalNotification(Call call) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        String num = handleNumber(call);
        if (num.isEmpty()) num = getString(R.string.call_bridge);
        int state = call.getState();
        Intent open = new Intent(this, InCallActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent contentPi = PendingIntent.getActivity(this, 1, open, piFlags);

        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.sym_action_call)
                .setContentTitle(stateLabel(state))
                .setContentText(num)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_CALL)
                .setContentIntent(contentPi)
                .setFullScreenIntent(contentPi, state == Call.STATE_RINGING);

        if (state == Call.STATE_RINGING) {
            b.addAction(actionBtn(ACTION_ANSWER, "Answer", 2));
            b.addAction(actionBtn(ACTION_DECLINE, "Decline", 3));
        } else {
            b.addAction(actionBtn(ACTION_HANGUP, "Hang up", 4));
        }
        try {
            nm.notify(NOTIFICATION_ID, b.build());
        } catch (RuntimeException e) {
            Log.w(TAG, "IdroidInCallService: notify failed", e);
        }
    }

    private Notification.Action actionBtn(String action, String label, int reqCode) {
        Intent i = new Intent(this, ActionReceiver.class).setAction(action);
        PendingIntent pi = PendingIntent.getBroadcast(
                this, reqCode, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(null, label, pi).build();
    }

    private void cancelNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(NOTIFICATION_ID);
    }

    private static void ensureChannel(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "Phone calls", NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription("Incoming and non-iOS calls while iDroid is the default Phone app");
        nm.createNotificationChannel(ch);
    }

    public static final class ActionReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent == null ? null : intent.getAction();
            if (ACTION_ANSWER.equals(action)) answerExternal();
            else if (ACTION_DECLINE.equals(action) || ACTION_HANGUP.equals(action)) hangupExternal();
        }
    }

    @TargetApi(29)
    private static final class Api29 {
        static boolean isOutgoing(Call.Details details) {
            return details.getCallDirection() == Call.Details.DIRECTION_OUTGOING;
        }
    }

    @TargetApi(34)
    private static final class Api34 {
        static boolean requestSpeaker(InCallService svc, List<CallEndpoint> endpoints, boolean speaker) {
            if (endpoints == null || endpoints.isEmpty()) return false;
            int targetType = speaker ? CallEndpoint.TYPE_SPEAKER : CallEndpoint.TYPE_EARPIECE;
            for (CallEndpoint ep : endpoints) {
                if (ep.getEndpointType() == targetType) {
                    svc.requestCallEndpointChange(ep, svc.getMainExecutor(), new android.os.OutcomeReceiver<Void, android.telecom.CallEndpointException>() {
                        @Override
                        public void onResult(Void result) {}

                        @Override
                        public void onError(android.telecom.CallEndpointException error) {
                            Log.w(TAG, "IdroidInCallService: endpoint change failed: " + error.getMessage());
                        }
                    });
                    return true;
                }
            }
            return false;
        }
    }
}
