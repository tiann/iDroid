// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.telecom.Connection;
import android.telecom.ConnectionRequest;
import android.telecom.ConnectionService;
import android.telecom.PhoneAccountHandle;
import android.telecom.VideoProfile;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;

public final class CellularConnectionService extends ConnectionService {
    private static final String TAG = "CellularConnectionService";

    @Override
    public Connection onCreateOutgoingConnection(
            PhoneAccountHandle connectionManagerPhoneAccount,
            ConnectionRequest request) {
        Uri address = request.getAddress();
        String number = address != null ? address.getSchemeSpecificPart() : "";
        Log.i(TAG, "Outgoing connection requested: " + number);

        CellularConnection connection = new CellularConnection(this);
        connection.setConnectionCapabilities(
                Connection.CAPABILITY_MUTE |
                Connection.CAPABILITY_HOLD |
                Connection.CAPABILITY_DISCONNECT |
                Connection.CAPABILITY_SPEAKER |
                Connection.CAPABILITY_EARPIECE);
        connection.setInitializing();
        // The actual dial is handled by CellularBridge via TelecomManager.placeCall
        // This ConnectionService is for the Telecom framework to track the call
        return connection;
    }

    @Override
    public Connection onCreateIncomingConnection(
            PhoneAccountHandle connectionManagerPhoneAccount,
            ConnectionRequest request) {
        Uri address = request.getAddress();
        String number = address != null ? address.getSchemeSpecificPart() : "";
        Log.i(TAG, "Incoming connection: " + number);

        CellularConnection connection = new CellularConnection(this);
        connection.setConnectionCapabilities(
                Connection.CAPABILITY_MUTE |
                Connection.CAPABILITY_HOLD |
                Connection.CAPABILITY_DISCONNECT |
                Connection.CAPABILITY_ANSWER |
                Connection.CAPABILITY_REJECT |
                Connection.CAPABILITY_SPEAKER |
                Connection.CAPABILITY_EARPIECE);
        connection.setRinging();
        return connection;
    }

    @Override
    public void onCreateIncomingConnectionFailed(
            PhoneAccountHandle connectionManagerPhoneAccount,
            ConnectionRequest request) {
        Log.w(TAG, "Incoming connection failed");
    }

    static final class CellularConnection extends Connection {
        CellularConnection(ConnectionService service) {
            super(service);
        }

        @Override
        public void onAnswer(int videoState) {
            Log.i(TAG, "Connection answered");
            setActive();
            CellularBridge b = CellularBridge.getInstance();
            if (b != null) b.notifyCallState(getTelecomCallId(), getAddress(), "active");
        }

        @Override
        public void onReject() {
            Log.i(TAG, "Connection rejected");
            setDisconnected(new android.telecom.DisconnectCause(android.telecom.DisconnectCause.REJECTED));
            destroy();
        }

        @Override
        public void onDisconnect() {
            Log.i(TAG, "Connection disconnected");
            setDisconnected(new android.telecom.DisconnectCause(android.telecom.DisconnectCause.LOCAL));
            destroy();
        }

        @Override
        public void onHold() {
            Log.i(TAG, "Connection held");
            setOnHold();
        }

        @Override
        public void onUnhold() {
            Log.i(TAG, "Connection unheld");
            setActive();
        }

        @Override
        public void onSetMuted(boolean muted) {
            Log.i(TAG, "Connection muted: " + muted);
            setMuted(muted);
        }

        @Override
        public void onPlayDtmfTone(char c) {
            // Optional: send DTMF via bridge
        }

        @Override
        public void onStopDtmfTone() { }

        @Override
        public void onAudioStateChanged(android.telecom.CallAudioState state) {
            Log.d(TAG, "Audio state: route=" + state.getRoute() + " muted=" + state.isMuted());
        }
    }
}