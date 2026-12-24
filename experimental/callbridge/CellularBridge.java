// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RoleManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.telecom.TelecomManager;
import android.telephony.SignalStrength;
import android.telephony.SmsManager;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyCallback;
import android.telephony.TelephonyDisplayInfo;
import android.telephony.TelephonyManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class CellularBridge extends android.app.Service {
    private static final String TAG = "CellularBridge";
    private static final int NOTIFICATION_ID = 1001;
    private static final String CHANNEL_ID = "cellular_bridge_channel";

    private static volatile CellularBridge instance;

    private final Context ctx;
    private final SubscriptionManager subMgr;
    private final TelephonyManager baseTel;
    private final TelecomManager telecomMgr;
    private final RoleManager roleMgr;
    private final ExecutorService callbackExec = Executors.newSingleThreadExecutor();
    private final Map<Integer, JSONObject> simStates = new ConcurrentHashMap<>();
    private final Map<Integer, TelephonyCallback> callbacks = new ConcurrentHashMap<>();

    private volatile boolean running;
    private volatile HostSocket activeSocket;
    private volatile OutputStream activeOut;
    private Thread ioThread;
    private Handler mainHandler = new Handler(Looper.getMainLooper());

    public static CellularBridge getInstance() {
        return instance;
    }

    public static File socketPath(Context c) {
        return new File(Kernel.home(c), "cellular.sock");
    }

    public CellularBridge(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.subMgr = this.ctx.getSystemService(SubscriptionManager.class);
        this.baseTel = this.ctx.getSystemService(TelephonyManager.class);
        this.telecomMgr = this.ctx.getSystemService(TelecomManager.class);
        this.roleMgr = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                ? this.ctx.getSystemService(RoleManager.class) : null;
        instance = this;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        startForeground(NOTIFICATION_ID, buildNotification());
        start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        requestDefaultDialerRole();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stop();
        stopForeground(true);
        super.onDestroy();
    }

    @Override
    public android.os.IBinder onBind(Intent intent) {
        return null;
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Cellular Bridge", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Maintains cellular connection to iOS");
            NotificationManager mgr = getSystemService(NotificationManager.class);
            if (mgr != null) mgr.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification() {
        Intent intent = new Intent(this, MainActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pending = PendingIntent.getActivity(this, 0, intent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("iDroid Cellular Bridge")
                .setContentText("Connected to iOS Phone")
                .setSmallIcon(R.drawable.ic_signal)
                .setContentIntent(pending)
                .setOngoing(true)
                .build();
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        refreshSimMonitoring();
        File path = socketPath(ctx);
        ioThread = new Thread(() -> connectLoop(path), "cellular-link");
        ioThread.setDaemon(true);
        ioThread.start();
        Log.i(TAG, "Cellular bridge started, socket: " + path);
    }

    public synchronized void stop() {
        running = false;
        HostSocket s = activeSocket;
        activeSocket = null;
        activeOut = null;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        if (ioThread != null) {
            ioThread.interrupt();
            ioThread = null;
        }
        unregisterCallbacks();
        Log.i(TAG, "Cellular bridge stopped");
    }

    /** Request default dialer role (Android 10+). */
    public void requestDefaultDialerRole() {
        if (roleMgr == null) return;
        mainHandler.post(() -> {
            try {
                boolean isDefault = roleMgr.isRoleHeld(RoleManager.ROLE_DIALER);
                Log.i(TAG, "Default dialer status: " + isDefault);
                if (!isDefault) {
                    Intent intent = roleMgr.createRequestRoleIntent(RoleManager.ROLE_DIALER);
                    // This must be started from an Activity; store for later
                    DefaultDialerRequest.request(this, intent);
                }
            } catch (Exception e) {
                Log.w(TAG, "Failed to check dialer role", e);
            }
        });
    }

    /** Call from MainActivity.onActivityResult to complete role request. */
    public void onRoleRequestResult(int requestCode, int resultCode) {
        if (requestCode == DefaultDialerRequest.REQUEST_CODE) {
            boolean isDefault = roleMgr != null && roleMgr.isRoleHeld(RoleManager.ROLE_DIALER);
            Log.i(TAG, "Default dialer role request result: " + (isDefault ? "granted" : "denied"));
        }
    }

    /** Call again after runtime Phone/SMS permissions are granted. */
    public void refreshSimMonitoring() {
        unregisterCallbacks();
        simStates.clear();
        if (subMgr == null || baseTel == null) return;
        try {
            List<SubscriptionInfo> subs = subMgr.getActiveSubscriptionInfoList();
            if (subs == null) return;
            int defaultData = SubscriptionManager.getDefaultDataSubscriptionId();

            for (SubscriptionInfo info : subs) {
                int subId = info.getSubscriptionId();
                JSONObject obj = new JSONObject();
                obj.put("slot", info.getSimSlotIndex());
                obj.put("subId", subId);
                obj.put("active", true);
                obj.put("defaultData", subId == defaultData);
                obj.put("carrier", String.valueOf(info.getCarrierName()));
                obj.put("mcc", info.getMccString() != null ? info.getMccString() : "");
                obj.put("mnc", info.getMncString() != null ? info.getMncString() : "");
                obj.put("bars", 0);
                obj.put("rat", "LTE");
                simStates.put(subId, obj);

                TelephonyManager subTel = baseTel.createForSubscriptionId(subId);
                SimCallback cb = new SimCallback(subId);
                subTel.registerTelephonyCallback(callbackExec, cb);
                callbacks.put(subId, cb);
            }
            pushSimSnapshot();
        } catch (SecurityException | JSONException ignored) { }
    }

    private void unregisterCallbacks() {
        if (baseTel == null) return;
        for (Map.Entry<Integer, TelephonyCallback> e : callbacks.entrySet()) {
            try {
                baseTel.createForSubscriptionId(e.getKey()).unregisterTelephonyCallback(e.getValue());
            } catch (Exception ignored) { }
        }
        callbacks.clear();
    }

    private void connectLoop(File path) {
        while (running) {
            try (HostSocket sock = HostSocket.connect(path)) {
                activeSocket = sock;
                activeOut = sock.getOutputStream();
                pushSimSnapshot();

                BufferedReader in = new BufferedReader(
                        new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
                String line;
                while (running && (line = in.readLine()) != null) {
                    if (!line.isEmpty()) {
                        try {
                            handleGuestCommand(new JSONObject(line));
                        } catch (Exception ignored) { }
                    }
                }
            } catch (IOException ignored) {
                // ikernel has not opened cellular.sock yet or restarted; retry shortly
            } finally {
                activeOut = null;
                activeSocket = null;
            }
            if (!running) break;
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    private final class SimCallback extends TelephonyCallback
            implements TelephonyCallback.SignalStrengthsListener,
                       TelephonyCallback.DisplayInfoListener {
        private final int subId;

        SimCallback(int subId) {
            this.subId = subId;
        }

        @Override
        public void onSignalStrengthsChanged(SignalStrength ss) {
            JSONObject s = simStates.get(subId);
            if (s != null) {
                try { s.put("bars", ss.getLevel()); } catch (Exception ignored) { }
                pushSimSnapshot();
            }
        }

        @Override
        public void onDisplayInfoChanged(TelephonyDisplayInfo info) {
            JSONObject s = simStates.get(subId);
            if (s != null) {
                try {
                    int ovr = info.getOverrideNetworkType();
                    String rat = (ovr == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA
                            || ovr == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED
                            || info.getNetworkType() == TelephonyManager.NETWORK_TYPE_NR)
                            ? "5G" : "LTE";
                    s.put("rat", rat);
                } catch (Exception ignored) { }
                pushSimSnapshot();
            }
        }
    }

    @SuppressWarnings("deprecation")
    private void handleGuestCommand(JSONObject cmd) {
        String type = cmd.optString("type");
        try {
            if ("call_dial".equals(type) && telecomMgr != null) {
                Uri uri = Uri.fromParts("tel", cmd.optString("number"), null);
                Bundle extras = new Bundle();
                int subId = cmd.optInt("subId", -1);
                if (subId >= 0) {
                    extras.putInt("android.telecom.extra.PHONE_ACCOUNT_SUBSCRIPTION_ID", subId);
                }
                telecomMgr.placeCall(uri, extras);
                Log.i(TAG, "Dialing: " + cmd.optString("number"));

            } else if ("call_action".equals(type)) {
                CellularInCallService svc = CellularInCallService.getInstance();
                String action = cmd.optString("action");
                if (svc != null) {
                    svc.performAction(cmd.optString("id"), action);
                } else if (telecomMgr != null) {
                    if ("answer".equals(action)) {
                        telecomMgr.acceptRingingCall();
                    } else if ("hangup".equals(action) || "reject".equals(action)) {
                        telecomMgr.endCall();
                    }
                }
                Log.i(TAG, "Call action: " + action);

            } else if ("sms_tx".equals(type)) {
                int subId = cmd.optInt("subId", SubscriptionManager.getDefaultSmsSubscriptionId());
                SmsManager mgr = ctx.getSystemService(SmsManager.class);
                if (mgr != null) {
                    mgr.createForSubscriptionId(subId)
                            .sendTextMessage(cmd.optString("to"), null, cmd.optString("body"), null, null);
                }
                Log.i(TAG, "SMS sent to: " + cmd.optString("to"));

            } else if ("ping".equals(type)) {
                // Health check from iOS
                sendJson(new JSONObject().put("type", "pong"));

            } else if ("get_state".equals(type)) {
                pushSimSnapshot();
            }
        } catch (SecurityException | JSONException e) {
            Log.w(TAG, "Command failed: " + type, e);
        }
    }

    public void notifyCallState(String callId, String number, String state) {
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "call_state");
            msg.put("id", callId);
            msg.put("number", number);
            msg.put("state", state);
            sendJson(msg);
        } catch (Exception ignored) { }
    }

    public void notifyIncomingSms(int subId, String from, String body) {
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "sms_rx");
            msg.put("subId", subId);
            msg.put("from", from);
            msg.put("body", body);
            sendJson(msg);
        } catch (Exception ignored) { }
    }

    private void pushSimSnapshot() {
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "state");
            msg.put("sims", new JSONArray(simStates.values()));
            sendJson(msg);
        } catch (Exception ignored) { }
    }

    private synchronized void sendJson(JSONObject msg) {
        OutputStream out = activeOut;
        if (out == null) return;
        try {
            out.write((msg.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException ignored) { }
    }

    /** Helper to launch default dialer role request from an Activity. */
    public static class DefaultDialerRequest {
        static final int REQUEST_CODE = 0xC3LL;
        private static Activity pendingActivity;
        private static Intent pendingIntent;

        static void request(Context ctx, Intent intent) {
            if (ctx instanceof Activity) {
                ((Activity) ctx).startActivityForResult(intent, REQUEST_CODE);
            } else {
                pendingIntent = intent;
                Log.i(TAG, "Default dialer request pending Activity");
            }
        }

        static void setPendingActivity(Activity activity) {
            pendingActivity = activity;
            if (pendingIntent != null && pendingActivity != null) {
                pendingActivity.startActivityForResult(pendingIntent, REQUEST_CODE);
                pendingIntent = null;
            }
        }

        static void onActivityResult(Activity activity, int requestCode, int resultCode) {
            if (requestCode == REQUEST_CODE) {
                CellularBridge bridge = getInstance();
                if (bridge != null) bridge.onRoleRequestResult(requestCode, resultCode);
            }
        }
    }
}