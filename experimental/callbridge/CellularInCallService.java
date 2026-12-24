// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.telecom.Call;
import android.telecom.CallAudioState;
import android.telecom.InCallService;
import android.telecom.VideoProfile;
import android.util.Log;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class CellularInCallService extends InCallService {
    private static final String TAG = "CellularInCallService";
    private static volatile CellularInCallService instance;
    private final Map<String, Call> calls = new ConcurrentHashMap<>();

    public static CellularInCallService getInstance() { return instance; }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        Log.i(TAG, "InCallService created");
    }

    @Override
    public void onDestroy() {
        instance = null;
        calls.clear();
        super.onDestroy();
        Log.i(TAG, "InCallService destroyed");
    }

    @Override
    public void onCallAdded(Call call) {
        String id = String.valueOf(System.identityHashCode(call));
        calls.put(id, call);
        sendState(id, call);
        call.registerCallback(new Call.Callback() {
            @Override
            public void onStateChanged(Call c, int state) { sendState(id, c); }
            @Override
            public void onDisconnect(Call c, android.telecom.DisconnectCause cause) {
                CellularBridge b = CellularBridge.getInstance();
                if (b != null) b.notifyCallState(id, getNumber(c), "disconnected");
            }
        });
        Log.i(TAG, "Call added: " + id + " number=" + getNumber(call) + " state=" + call.getDetails().getState());
    }

    @Override
    public void onCallRemoved(Call call) {
        String id = String.valueOf(System.identityHashCode(call));
        calls.remove(id);
        CellularBridge b = CellularBridge.getInstance();
        if (b != null) b.notifyCallState(id, getNumber(call), "disconnected");
        Log.i(TAG, "Call removed: " + id);
    }

    @Override
    public void onCanAddCallChanged(boolean canAddCall) {
        Log.d(TAG, "Can add call changed: " + canAddCall);
    }

    public void performAction(String id, String action) {
        Call call = calls.get(id);
        if (call == null && !calls.isEmpty()) call = calls.values().iterator().next();
        if (call == null) {
            Log.w(TAG, "performAction: no call for id=" + id + " action=" + action);
            return;
        }

        Log.i(TAG, "performAction: id=" + id + " action=" + action + " callState=" + call.getDetails().getState());

        switch (action) {
            case "answer":
                if (call.getDetails().getState() == Call.STATE_RINGING) {
                    call.answer(VideoProfile.STATE_AUDIO_ONLY);
                }
                break;
            case "reject":
                if (call.getDetails().getState() == Call.STATE_RINGING) {
                    call.reject(false, null);
                }
                break;
            case "hangup":
                call.disconnect();
                break;
            case "mute":
                setMuted(true);
                break;
            case "unmute":
                setMuted(false);
                break;
            case "speaker_on":
                setAudioRoute(CallAudioState.ROUTE_SPEAKER);
                break;
            case "speaker_off":
                setAudioRoute(CallAudioState.ROUTE_EARPIECE);
                break;
            case "hold":
                call.hold();
                break;
            case "unhold":
                call.unhold();
                break;
        }
    }

    private void sendState(String id, Call call) {
        CellularBridge b = CellularBridge.getInstance();
        if (b == null) return;
        String st;
        switch (call.getDetails().getState()) {
            case Call.STATE_RINGING: st = "ringing"; break;
            case Call.STATE_DIALING: st = "dialing"; break;
            case Call.STATE_ACTIVE: st = "active"; break;
            case Call.STATE_HOLDING: st = "holding"; break;
            case Call.STATE_DISCONNECTED: st = "disconnected"; break;
            case Call.STATE_DISCONNECTING: st = "disconnecting"; break;
            default: st = "unknown"; break;
        }
        b.notifyCallState(id, getNumber(call), st);
        Log.d(TAG, "Call state: " + id + " -> " + st);
    }

    private String getNumber(Call call) {
        return call.getDetails().getHandle() != null
                ? call.getDetails().getHandle().getSchemeSpecificPart() : "Unknown";
    }
}