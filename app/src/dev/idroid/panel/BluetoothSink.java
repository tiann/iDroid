// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;

/**
 * One guest-facing A2DP sink with an optional iAP2 accessory. Basic
 * L2CAP and SDP (Core Vol 3 A/B), single-packet AVDTP and SBC (A2DP §4.3).
 * No HCI, service queries or compressed media are forwarded to the radio.
 */
final class BluetoothSink {
    interface Output {
        void send(byte[] pdu) throws IOException;
        void play(int rate, short[] samples, int count) throws IOException;
        void pause();
        default void log(String message) { }
        default void onAapLinkLost() { }
    }

    interface AapListener {
        void onAapConnectResult(boolean connected);
        void onAapPacket(byte[] payload);
        void onAapClosed();
    }

    interface AapBridge {
        void open(AapListener listener);
        void send(byte[] payload) throws IOException;
        void close();
    }

    /** AVRCP 1.4+ Absolute Volume bridge (0..127) between guest bluetoothd and host AudioManager. */
    interface AvrcpVolume {
        /** Current host Bluetooth media volume mapped to AVRCP 0..127. */
        int getVolume();
        /** Applies a guest SetAbsoluteVolume (0..127) and returns the accepted 0..127 value. */
        int setVolume(int volume);
    }

    static final int MTU = 1000;
    private static final int SDP = 0x40, SIGNAL = 0x41, MEDIA = 0x42, RFCOMM = 0x43, SDP_CLIENT = 0x44,
            AAP = 0x45, AVCTP = 0x46;
    private static final int PSM_AVCTP = 0x0017;
    private static final int PSM_AAP = 0x1001;
    private static final int SEID = 1 << 2;
    private final Object lock = new Object();
    private final Output output;
    private final Channel[] channels;
    private final BluetoothRfcomm rfcomm;
    private final AapBridge aapBridge;
    private final AvrcpVolume avrcp;
    private final int appleProductId;
    private final boolean audio;
    private BluetoothRfcommClient client;
    private boolean reconnectCarPlay;
    private int serverChannel;
    private int identifier;
    private byte[] configuration;
    private boolean opened, streaming;
    private int rate;
    private BluetoothSbc decoder;
    private final short[] pcm = new short[15 * 256];
    private int aapConnectId, aapConnectRemote;
    private boolean aapConnecting;
    private final Deque<byte[]> aapEarlyRx = new ArrayDeque<>();
    private byte[] sdpPendingBytes;
    private int mediaLogged;
    private boolean avrcpVolNotifyRegistered;
    private int avrcpVolNotifyTlabel;
    private int avrcpVolNotifySubunit;

    BluetoothSink(Output output) { this(output, null, true, null, 0, null); }

    BluetoothSink(Output output, BluetoothRfcomm.Factory accessory) {
        this(output, accessory, true, null, 0, null);
    }

    BluetoothSink(Output output, BluetoothRfcomm.Factory accessory, boolean audio) {
        this(output, accessory, audio, null, 0, null);
    }

    BluetoothSink(Output output, AapBridge aapBridge, int appleProductId) {
        this(output, null, true, aapBridge, appleProductId, null);
    }

    BluetoothSink(Output output, AapBridge aapBridge, int appleProductId, AvrcpVolume avrcp) {
        this(output, null, true, aapBridge, appleProductId, avrcp);
    }

    private BluetoothSink(Output output, BluetoothRfcomm.Factory accessory, boolean audio,
                          AapBridge aapBridge, int appleProductId, AvrcpVolume avrcp) {
        this.output = output;
        this.audio = audio;
        this.aapBridge = aapBridge;
        this.avrcp = avrcp;
        this.appleProductId = appleProductId;
        int count = avrcp != null ? 7 : aapBridge != null ? 6 : accessory == null ? 3 : audio ? 4 : 5;
        channels = new Channel[count];
        for (int i = 0; i < channels.length; ++i) channels[i] = new Channel(SDP + i);
        rfcomm = accessory == null ? null : new BluetoothRfcomm(toGuest -> {
            // While retiring the old CarPlay channels for a replacement socket, never let
            // the retiring RFCOMM channel claim the replacement before teardown finishes.
            if (reconnectCarPlay) throw new IOException("CarPlay RFCOMM retiring");
            return accessory.open(toGuest);
        }, frame -> send(channel(RFCOMM).remote, frame));
    }

    private boolean macExtensions() {
        return aapBridge != null || avrcp != null || appleProductId != 0;
    }

    /** Push an AVRCP EVENT_VOLUME_CHANGED (0x0D) notification if the guest registered for it. */
    void notifyVolumeChanged(int volume) {
        int clamped = Math.max(0, Math.min(127, volume));
        synchronized (lock) {
            if (avrcp == null || !avrcpVolNotifyRegistered || channels.length <= AVCTP - SDP) return;
            try {
                Channel ch = channel(AVCTP);
                if (!ch.ready() || ch.remote == 0) {
                    avrcpVolNotifyRegistered = false;
                    return;
                }
                int tlabel = avrcpVolNotifyTlabel;
                int subunit = avrcpVolNotifySubunit;
                avrcpVolNotifyRegistered = false;
                byte[] avc = bytes(0x0d, subunit, 0x00, 0x00, 0x19, 0x58, 0x31, 0x00, 0x00, 0x02, 0x0d, clamped);
                byte[] frame = append(bytes(((tlabel & 0x0f) << 4) | 0x02, 0x11, 0x0e), avc);
                output.log("AVRCP CHANGED vol=" + clamped + " tlabel=" + tlabel);
                send(ch.remote, frame);
            } catch (IOException e) {
                avrcpVolNotifyRegistered = false;
            }
        }
    }

    void close() {
        synchronized (lock) {
            if (aapBridge != null) aapBridge.close();
            if (rfcomm != null) rfcomm.close();
        }
    }

    // Called once on the selected head unit's serial-only ACL. Give iOS
    // first choice of role. Never run two multiplexers on the same link.
    void startCarPlayClient() throws IOException {
        if (rfcomm == null || audio || client != null || channel(RFCOMM).remote != 0) return;
        client = new BluetoothRfcommClient();
        connectToGuest(channel(SDP_CLIENT), 1);
    }

    // Start a guest-facing Wireless iAP RFCOMM channel when a bonded head unit
    // opens a fresh socket on the same virtual ACL link.
    void restartCarPlayClient() throws IOException {
        if (rfcomm == null || audio) return;
        reconnectCarPlay = true;
        advanceCarPlayRestart();
    }

    // Drive CarPlay RFCOMM/SDP teardown and restart to completion regardless of
    // overlapping SDP transactions, pending connections/configs, or crossed disconnects.
    private void advanceCarPlayRestart() throws IOException {
        if (!reconnectCarPlay || rfcomm == null || audio) return;
        Channel sdpClient = channel(SDP_CLIENT);
        Channel serial = channel(RFCOMM);
        if (sdpClient.pending != 0 || sdpClient.closing != 0) return;
        if (sdpClient.remote != 0) {
            sdpClient.closing = nextId();
            signal(6, sdpClient.closing, bytes(sdpClient.remote, sdpClient.remote >> 8, sdpClient.local, 0));
            return;
        }
        if (serial.pending != 0 || serial.closing != 0) return;
        if (serial.remote != 0) {
            rfcomm.close();
            serverChannel = 0;
            serial.closing = nextId();
            signal(6, serial.closing, bytes(serial.remote, serial.remote >> 8, serial.local, 0));
            return;
        }
        reconnectCarPlay = false;
        rfcomm.close();
        serverChannel = 0;
        client = null;
        startCarPlayClient();
    }

    private boolean hasClosingOrRetired() {
        for (Channel ch : channels) {
            if (ch.closing != 0 || ch.retiredClosing != 0) return true;
        }
        return false;
    }

    private int nextId() {
        if (++identifier > 255) identifier = 1;
        return identifier;
    }

    // On a macOS incoming audio reconnect (HCI Connection Request 0x04),
    // bluetoothd waits for the remote headset to initiate AVDTP signaling (PSM 0x19).
    void startIncomingAudioClient() throws IOException {
        synchronized (lock) {
            if (!audio || !macExtensions()) return;
            Channel sig = channel(SIGNAL);
            if (sig.remote != 0 || sig.pending != 0 || sig.closing != 0) return;
            output.log("L2CAP initiating incoming AVDTP (psm=0x19)");
            connectToGuest(sig, 0x19);
        }
    }

    private void connectToGuest(Channel ch, int psm) throws IOException {
        ch.pending = nextId();
        signal(2, ch.pending, bytes(psm,0,ch.local,0));
    }

    private void configuration(Channel ch, int remote) throws IOException {
        ch.remote = remote;
        ch.mtu = 672; // L2CAP default
        ch.pending = nextId();
        signal(4, ch.pending, bytes(remote, remote >> 8, 0,0,1,2,MTU,MTU >> 8));
    }

    private void responseFromGuest(int id, byte[] p) throws IOException {
        require(p.length == 8);
        Channel ch = channel(le(p, 2));
        boolean allowed = ch.local == SDP_CLIENT || ch.local == RFCOMM
                || (macExtensions() && (ch.local == SIGNAL || ch.local == AVCTP));
        require(allowed && ch.pending == id && ch.remote == 0);
        int result = le(p, 4);
        if (macExtensions() && (ch.local == SIGNAL || ch.local == AVCTP)) {
            output.log("L2CAP connect resp cid=0x" + Integer.toHexString(ch.local)
                    + " remote=0x" + Integer.toHexString(le(p, 0)) + " result=" + result);
        }
        if (result == 1) return; // pending
        if (result != 0) {
            ch.pending = 0;
            if (ch.local == RFCOMM) serverChannel = 0;
            advanceCarPlayRestart();
            return;
        }
        int remote = le(p, 0);
        require(remote >= 0x40 && le(p, 6) == 0);
        for (Channel other : channels) require(remote != other.remote);
        configuration(ch, remote);
    }

    private void discoveryResponse(Channel ch, byte[] data) throws IOException {
        int found = client.response(data);
        if (found == 0) {
            send(ch.remote, client.query());
            return;
        }
        ch.closing = nextId();
        signal(6, ch.closing, bytes(ch.remote, ch.remote >> 8, ch.local, 0));
        Channel serial = channel(RFCOMM);
        if (!reconnectCarPlay && found > 0 && serial.remote == 0 && serial.pending == 0 && serial.closing == 0) {
            serverChannel = found;
            connectToGuest(serial, 3);
        }
    }

    private static final class Channel {
        final int local;
        int remote, pending, mtu, closing;
        int retiredClosing, retiredRemote;
        boolean configured;

        Channel(int local) { this.local = local; }

        boolean ready() { return remote != 0 && configured && pending == 0 && closing == 0; }
    }

    private static byte[] bytes(int... values) {
        byte[] result = new byte[values.length];
        for (int i = 0; i < values.length; ++i) result[i] = (byte) values[i];
        return result;
    }

    private static int le(byte[] b, int pos) { return (b[pos] & 255) | ((b[pos + 1] & 255) << 8); }
    private static int be(byte[] b, int pos) { return ((b[pos] & 255) << 8) | (b[pos + 1] & 255); }

    private static void require(boolean ok) throws IOException {
        if (!ok) throw new IOException("Invalid Bluetooth audio packet");
    }

    private void require(boolean ok, String why) throws IOException {
        if (!ok) {
            output.log("BluetoothSink reject: " + why);
            throw new IOException("Invalid Bluetooth audio packet: " + why);
        }
    }

    private static byte[] append(byte[] head, byte[] body) {
        byte[] result = Arrays.copyOf(head, head.length + body.length);
        System.arraycopy(body, 0, result, head.length, body.length);
        return result;
    }

    private void send(int cid, byte[] body) throws IOException {
        require(body.length <= MTU);
        output.send(append(bytes(body.length & 255, (body.length >> 8) & 255, cid, cid >> 8), body));
    }

    private void signal(int code, int id, byte[] params) throws IOException {
        send(1, append(bytes(code, id, params.length, 0), params));
    }

    private Channel channel(int local) throws IOException {
        require(local >= SDP && local - SDP < channels.length);
        return channels[local - SDP];
    }

    void receive(byte[] pdu) throws IOException {
        synchronized (lock) {
            receiveLocked(pdu);
        }
    }

    private void receiveLocked(byte[] pdu) throws IOException {
        require(pdu.length >= 4 && pdu.length <= MTU + 4 && le(pdu, 0) == pdu.length - 4);
        int cid = le(pdu, 2);
        if (cid == 1) {
            int pos = 4;
            while (pos < pdu.length) {
                require(pos + 4 <= pdu.length);
                int end = pos + 4 + le(pdu, pos + 2);
                require(end <= pdu.length);
                command(pdu[pos] & 255, pdu[pos + 1] & 255, Arrays.copyOfRange(pdu, pos + 4, end));
                pos = end;
            }
            return;
        }
        Channel ch = channel(cid);
        // Ignore already-in-flight frames on retiring CarPlay channels (such as the guest's
        // RFCOMM UA or an outstanding SDP reply arriving before code 7) so local teardown
        // never aborts the virtual ACL or replacement session.
        if ((cid == RFCOMM || cid == SDP_CLIENT) && ch.remote != 0 && ch.closing != 0) return;
        if (cid == AAP && (ch.closing != 0 || !ch.ready())) return;
        if (cid == AVCTP && (ch.closing != 0 || !ch.ready())) return;
        require(ch.ready(), "channel not ready cid=0x" + Integer.toHexString(cid));
        if (cid == MEDIA) media(pdu);
        else {
            byte[] data = Arrays.copyOfRange(pdu, 4, pdu.length);
            if (cid == AAP) {
                if (aapBridge != null) {
                    try { aapBridge.send(data); }
                    catch (IOException e) { disconnectAapLocked(); }
                }
            } else if (cid == AVCTP) {
                byte[] reply = avctp(data);
                if (reply != null) send(ch.remote, reply);
            } else if (cid == RFCOMM) rfcomm.receive(data, ch.mtu);
            else if (cid == SDP_CLIENT) discoveryResponse(ch, data);
            else send(ch.remote, cid == SDP ? service(data, ch.mtu) : avdtp(data));
        }
    }

    private void disconnectAapLocked() {
        if (aapBridge == null || channels.length <= AAP - SDP) return;
        try {
            Channel ch = channel(AAP);
            if (ch.remote != 0 && ch.closing == 0) {
                ch.closing = nextId();
                signal(6, ch.closing, bytes(ch.remote, ch.remote >> 8, ch.local, 0));
            }
        } catch (IOException ignored) { }
    }

    private void connect(int id, int psm, int remote) throws IOException {
        int result = 0;
        boolean serial = psm == 3 && rfcomm != null;
        boolean aap = psm == PSM_AAP && aapBridge != null;
        boolean avctp = psm == PSM_AVCTP && avrcp != null;
        Channel ch = channel(psm == 1 ? SDP : serial ? RFCOMM : aap ? AAP : avctp ? AVCTP : opened ? MEDIA : SIGNAL);
        if (psm != 1 && !(audio && psm == 0x19) && !serial && !aap && !avctp) result = 2; // PSM not supported
        else if (remote < 0x40) result = 6;
        else {
            if (ch.remote != 0 || ch.pending != 0 || (aap && aapConnecting)) result = 4;
            for (Channel other : channels) if (other.remote == remote) result = 7;
        }
        if (macExtensions()) {
            output.log("L2CAP connect req psm=0x" + Integer.toHexString(psm)
                    + " remote=0x" + Integer.toHexString(remote) + " result=" + result);
        }
        if (aap && result == 0) {
            aapConnecting = true;
            aapConnectId = id;
            aapConnectRemote = remote;
            aapEarlyRx.clear();
            // Reply Pending (result = 1, status = 0) while Android opens Classic L2CAP PSM 0x1001.
            signal(3, id, bytes(ch.local, 0, remote, remote >> 8, 1, 0, 0, 0));
            aapBridge.open(new AapListener() {
                @Override public void onAapConnectResult(boolean connected) {
                    synchronized (lock) {
                        if (!aapConnecting || aapConnectId != id || aapConnectRemote != remote) return;
                        aapConnecting = false;
                        output.log("L2CAP AAP PSM 0x1001 open result=" + connected);
                        try {
                            if (connected) {
                                signal(3, id, bytes(ch.local, 0, remote, remote >> 8, 0, 0, 0, 0));
                                configuration(ch, remote);
                            } else {
                                signal(3, id, bytes(0, 0, remote, remote >> 8, 4, 0, 0, 0));
                            }
                        } catch (IOException ignored) { }
                    }
                }

                @Override public void onAapPacket(byte[] payload) {
                    synchronized (lock) {
                        if (payload == null || payload.length == 0 || payload.length > MTU) return;
                        if (ch.ready() && ch.remote != 0) {
                            try { send(ch.remote, payload); }
                            catch (IOException ignored) { }
                        } else if (ch.remote != 0 && ch.closing == 0 && aapEarlyRx.size() < 8) {
                            aapEarlyRx.addLast(payload);
                        }
                    }
                }

                @Override public void onAapClosed() {
                    synchronized (lock) {
                        disconnectAapLocked();
                    }
                    output.onAapLinkLost();
                }
            });
            return;
        }
        signal(3, id, bytes(result == 0 ? ch.local : 0, 0, remote, remote >> 8, result, 0, 0, 0));
        if (result != 0) return;
        configuration(ch, remote);
    }

    private void command(int code, int id, byte[] p) throws IOException {
        require(id != 0);
        if (code == 10) { // Information Request. Basic mode only.
            require(p.length == 2);
            signal(11, id, le(p, 0) == 2 ? bytes(2,0,0,0,0,0,0,0) : bytes(p[0],p[1],1,0));
        } else if (code == 2) {
            require(p.length == 4);
            connect(id, le(p, 0), le(p, 2));
        } else if ((client != null || macExtensions()) && code == 3) {
            responseFromGuest(id, p);
        } else if ((client != null || reconnectCarPlay || hasClosingOrRetired()) && code == 7) {
            require(p.length == 4);
            int localCid = le(p, 2);
            require(localCid == SDP_CLIENT || localCid == RFCOMM || localCid == AAP);
            Channel ch = channel(localCid);
            int remoteCid = le(p, 0);
            if (ch.closing == 0 && ch.retiredClosing == id && ch.retiredRemote == remoteCid) {
                // Late Disconnection Response after a crossed guest Disconnection Request.
                ch.retiredClosing = ch.retiredRemote = 0;
                return;
            }
            require(ch.closing == id && remoteCid == ch.remote);
            if (ch.local == RFCOMM) {
                rfcomm.close();
                serverChannel = 0;
            } else if (ch.local == AAP && aapBridge != null) {
                aapBridge.close();
            }
            ch.remote = ch.closing = 0;
            ch.configured = false;
            advanceCarPlayRestart();
        } else if (code == 4 || code == 5 || code == 6) {
            require(p.length >= 4);
            Channel ch = channel(le(p, 0));
            require(ch.remote != 0);
            boolean ready = ch.ready();
            if (code == 4) { // Configure Request
                require(le(p, 2) == 0, "cfg req flags=0x" + Integer.toHexString(le(p, 2)));
                int mtu = ch.mtu;
                int minMtu = macExtensions() ? 48 : 96;
                for (int i = 4; i < p.length; ) {
                    require(i + 2 <= p.length, "cfg req opt hdr truncated");
                    int opt = p[i] & 255;
                    int size = p[i + 1] & 255;
                    require(i + 2 + size <= p.length, "cfg req opt body truncated opt=" + opt);
                    if (opt == 1) {
                        require(size == 2 && le(p, i + 2) >= minMtu,
                                "cfg req bad mtu size=" + size);
                        mtu = le(p, i + 2);
                    } else if (opt == 2) {
                        require(size == 2, "cfg req bad flushto size=" + size);
                    } else if (macExtensions() && (opt == 3 || opt == 4 || opt == 5)) {
                        // Accept Basic-mode QoS, RFC (mode 0), and FCS options from macOS bluetoothd.
                        if (opt == 4 && size >= 1 && p[i + 2] != 0) {
                            output.log("L2CAP cfg req proposing basic mode for cid=0x"
                                    + Integer.toHexString(ch.local) + " requestedMode=" + (p[i + 2] & 255));
                            signal(5, id, bytes(ch.remote, ch.remote >> 8, 0,0,1,0, 4,9, 0,0,0,0,0,0,0,0,0));
                            return;
                        }
                    } else {
                        require((opt & 0x80) != 0, "cfg req unsupported opt=" + opt + " size=" + size);
                    }
                    i += 2 + size;
                }
                // PN may already have sized queued RFCOMM frames. Reject
                // a smaller MTU with the previously accepted value.
                if (ch.local == RFCOMM && ch.configured && mtu < ch.mtu) {
                    signal(5, id, bytes(ch.remote, ch.remote >> 8, 0,0,1,0, 1,2,ch.mtu,ch.mtu >> 8));
                    return;
                }
                ch.mtu = mtu;
                ch.configured = true;
                signal(5, id, bytes(ch.remote, ch.remote >> 8, 0,0,0,0));
            } else if (code == 5) {
                require(ch.pending == id && p.length >= 6 && le(p, 2) == 0,
                        "cfg resp invalid id=" + id + " pending=" + ch.pending);
                int cfgResult = le(p, 4);
                if (cfgResult == 1 && macExtensions()) {
                    int suggestedMtu = 672;
                    for (int i = 6; i + 2 <= p.length; ) {
                        int opt = p[i] & 255;
                        int sz = p[i + 1] & 255;
                        if (i + 2 + sz > p.length) break;
                        if (opt == 1 && sz == 2) suggestedMtu = Math.max(48, Math.min(MTU, le(p, i + 2)));
                        i += 2 + sz;
                    }
                    output.log("L2CAP cfg renegotiate cid=0x" + Integer.toHexString(ch.local)
                            + " mtu=" + suggestedMtu);
                    ch.pending = nextId();
                    signal(4, ch.pending, bytes(ch.remote, ch.remote >> 8, 0,0,1,2,suggestedMtu,suggestedMtu >> 8));
                    return;
                }
                require(cfgResult == 0, "cfg resp result=" + cfgResult + " cid=0x" + Integer.toHexString(ch.local));
                ch.pending = 0;
            } else {
                require(p.length == 4 && le(p, 2) == ch.remote);
                signal(7, id, p);
                if (ch.closing != 0) {
                    // Remember our in-flight Disconnection Request so its matching code 7 is idempotent.
                    ch.retiredClosing = ch.closing;
                    ch.retiredRemote = ch.remote;
                }
                if (ch.local == RFCOMM) {
                    rfcomm.close();
                    serverChannel = 0;
                    if (!audio) {
                        Channel sdpClient = channel(SDP_CLIENT);
                        if (sdpClient.remote == 0 && sdpClient.pending == 0 && sdpClient.closing == 0)
                            client = null;
                    }
                } else if (ch.local == AAP) {
                    if (aapBridge != null) aapBridge.close();
                } else if (ch.local == AVCTP) {
                    avrcpVolNotifyRegistered = false;
                } else if (ch.local != SDP && ch.local != SDP_CLIENT) reset();
                ch.remote = ch.pending = ch.closing = 0;
                ch.configured = false;
                advanceCarPlayRestart();
            }
            if (reconnectCarPlay && (ch.local == SDP_CLIENT || ch.local == RFCOMM)) {
                advanceCarPlayRestart();
            } else if (!ready && ch.ready()) {
                if (ch.local == SDP_CLIENT) send(ch.remote, client.query());
                if (ch.local == RFCOMM && serverChannel != 0) rfcomm.initiate(serverChannel, ch.mtu);
                if (ch.local == AAP) {
                    output.log("L2CAP AAP channel ready (queued=" + aapEarlyRx.size() + ")");
                    while (!aapEarlyRx.isEmpty() && ch.ready()) {
                        send(ch.remote, aapEarlyRx.removeFirst());
                    }
                }
                if (ch.local == AVCTP) {
                    avrcpVolNotifyRegistered = false;
                    output.log("L2CAP AVCTP (AVRCP) channel ready");
                }
                if (macExtensions() && ch.local == SIGNAL) {
                    output.log("L2CAP AVDTP signaling channel ready");
                }
            }
        } else if (code == 8 && p.length <= 44) signal(9, id, p);
        else if (code != 1) signal(1, id, bytes(0, 0));
    }

    // Record 0x10001: Audio Sink, AVDTP over L2CAP, Public Browse Group,
    // A2DP profile descriptor, service name and headphone feature.
    private static final byte[][] AUDIO_ATTRS = {
            bytes(9,0,0, 10,0,1,0,1),
            bytes(9,0,1, 0x35,3, 0x19,0x11,0x0b),
            bytes(9,0,4, 0x35,16, 0x35,6, 0x19,1,0, 9,0,0x19, 0x35,6, 0x19,0,0x19, 9,1,3),
            bytes(9,0,5, 0x35,3, 0x19,0x10,2),
            bytes(9,0,9, 0x35,8, 0x35,6, 0x19,0x11,0x0d, 9,1,3),
            bytes(9,1,0, 0x25,10, 'A','u','d','i','o',' ','S','i','n','k'),
            bytes(9,3,0x11, 9,0,1)
    };
    private static final byte[] RECORD = concatAll(AUDIO_ATTRS);

    // Record 0x10004: Apple AACP over Classic L2CAP PSM 0x1001.
    private static final byte[] AACP_UUID = bytes(
            0x74,0xec,0x21,0x72, 0x0b,0xad,0x4d,0x01, 0x8f,0x77,0x99,0x7b, 0x2b,0xe0,0x72,0x2a);
    private static final byte[][] AACP_ATTRS = {
            bytes(9,0,0, 10,0,1,0,4),
            append(bytes(9,0,1, 0x35,17,0x1c), AACP_UUID),
            bytes(9,0,4, 0x35,8, 0x35,6, 0x19,1,0, 9,0x10,1),
            bytes(9,0,5, 0x35,3, 0x19,0x10,2),
            bytes(9,1,0, 0x25,10, 'A','A','P',' ','S','e','r','v','e','r')
    };

    private static byte[][] pnpAttrs(int productId) {
        return new byte[][]{
                bytes(9,0,0, 10,0,1,0,3),
                bytes(9,0,1, 0x35,3, 0x19,0x12,0),
                bytes(9,0,5, 0x35,3, 0x19,0x10,2),
                bytes(9,2,0, 9,1,3),
                bytes(9,2,1, 9,0,0x4c),
                bytes(9,2,2, 9,(productId >> 8) & 255, productId & 255),
                bytes(9,2,3, 9,1,0),
                bytes(9,2,4, 0x28,1),
                bytes(9,2,5, 9,0,1)
        };
    }

    // Record 0x10005: AVRCP Target (0x110C) v1.6 over AVCTP v1.4 (PSM 0x0017), Category 2 (Absolute Volume).
    private static final byte[][] AVRCP_TG_ATTRS = {
            bytes(9,0,0, 10,0,1,0,5),
            bytes(9,0,1, 0x35,3, 0x19,0x11,0x0c),
            bytes(9,0,4, 0x35,16, 0x35,6, 0x19,1,0, 9,0,0x17, 0x35,6, 0x19,0,0x17, 9,1,4),
            bytes(9,0,5, 0x35,3, 0x19,0x10,2),
            bytes(9,0,9, 0x35,8, 0x35,6, 0x19,0x11,0x0e, 9,1,6),
            bytes(9,1,0, 0x25,12, 'A','V','R','C','P',' ','T','a','r','g','e','t'),
            bytes(9,3,0x11, 9,0,2)
    };

    // Record 0x10006: AVRCP Controller (0x110E / 0x110F) v1.6 over AVCTP v1.4 (PSM 0x0017), Category 1.
    private static final byte[][] AVRCP_CT_ATTRS = {
            bytes(9,0,0, 10,0,1,0,6),
            bytes(9,0,1, 0x35,6, 0x19,0x11,0x0e, 0x19,0x11,0x0f),
            bytes(9,0,4, 0x35,16, 0x35,6, 0x19,1,0, 9,0,0x17, 0x35,6, 0x19,0,0x17, 9,1,4),
            bytes(9,0,5, 0x35,3, 0x19,0x10,2),
            bytes(9,0,9, 0x35,8, 0x35,6, 0x19,0x11,0x0e, 9,1,6),
            bytes(9,1,0, 0x25,16, 'A','V','R','C','P',' ','C','o','n','t','r','o','l','l','e','r'),
            bytes(9,3,0x11, 9,0,1)
    };

    private static byte[] concatAll(byte[][] items) {
        byte[] out = bytes();
        for (byte[] item : items) out = append(out, item);
        return out;
    }

    // SDP (Bluetooth Core Vol 3 B). The accessory UUID is the service class
    // observed in iOS 24B156's Wireless iAP search. The device role uses a
    // different UUID. Only advertise the accessory end of the connection.
    private static final byte[] ACCESSORY_UUID = bytes(
            0,0,0,0, 0xde,0xca,0xfa,0xde, 0xde,0xca,0xde,0xaf, 0xde,0xca,0xca,0xff);
    private static final byte[][] ACCESSORY = {
            bytes(9,0,0, 10,0,1,0,2),
            append(bytes(9,0,1, 0x35,17,0x1c), ACCESSORY_UUID),
            bytes(9,0,4, 0x35,12, 0x35,3,0x19,1,0, 0x35,5,0x19,0,3,8,1),
            bytes(9,0,5, 0x35,3,0x19,0x10,2),
            bytes(9,1,0, 0x25,12, 'W','i','r','e','l','e','s','s',' ','i','A','P')
    };

    // Match individual uint16 IDs and ordered uint32 ranges from an AttributeIDList.
    private static byte[] filterAttributes(byte[][] attrs, byte[] request, int start, int end) {
        if (start + 2 > end || request[start] != 0x35 || (request[start + 1] & 255) != end - start - 2)
            return null;
        byte[] record = bytes();
        int previous = -1;
        for (int i = start + 2; i < end; ) {
            int kind = request[i++];
            if ((kind != 9 && kind != 10) || end - i < (kind == 9 ? 2 : 4)) return null;
            int lo = be(request, i), hi = kind == 9 ? lo : be(request, i + 2);
            if (lo <= previous || hi < lo) return null;
            previous = hi;
            i += kind == 9 ? 2 : 4;
            for (byte[] attribute : attrs) {
                int id = be(attribute, 1);
                if (lo <= id && id <= hi) record = append(record, attribute);
            }
        }
        return sequence(record);
    }

    private static byte[] sequence(byte[] data) {
        if (data.length <= 255) return append(bytes(0x35, data.length), data);
        return append(bytes(0x36, (data.length >> 8) & 255, data.length & 255), data);
    }

    private static byte[] response(byte[] p, int op, byte[] body) {
        return append(bytes(op, p[1], p[2], (body.length >> 8) & 255, body.length & 255), body);
    }

    private byte[] attributes(byte[] p, int op, byte[] list, int limit, int mtu, int contOffset) {
        if (!macExtensions()) {
            if (contOffset != 0) return response(p, 1, bytes(0, 5));
            if (list.length > limit || list.length + 8 > mtu) return response(p, 1, bytes(0, 6));
            return response(p, op, append(bytes((list.length >> 8) & 255, list.length & 255),
                    append(list, bytes(0))));
        }
        if (contOffset < 0 || contOffset > list.length) return response(p, 1, bytes(0, 5));
        int maxChunk = Math.min(limit, Math.min(MTU, mtu) - 12);
        if (maxChunk < 1) return response(p, 1, bytes(0, 6));
        int take = Math.min(list.length - contOffset, maxChunk);
        byte[] slice = Arrays.copyOfRange(list, contOffset, contOffset + take);
        int next = contOffset + take;
        byte[] cont = next < list.length
                ? bytes(2, (next >> 8) & 255, next & 255)
                : bytes(0);
        sdpPendingBytes = next < list.length ? list : null;
        return response(p, op, append(bytes((slice.length >> 8) & 255, slice.length & 255),
                append(slice, cont)));
    }

    private static int parseContinuation(byte[] p, int pos) {
        if (pos >= p.length) return -1;
        int len = p[pos] & 255;
        if (pos + 1 + len != p.length) return -1;
        if (len == 0) return 0;
        if (len == 2) return be(p, pos + 1);
        return -1;
    }

    private static boolean fullRange(byte[] p, int start) {
        return p.length == start + 8 && p[start] == 0x35 && p[start + 1] == 5 && p[start + 2] == 10
                && be(p, start + 3) == 0 && be(p, start + 5) == 0xffff && p[start + 7] == 0;
    }

    private static final byte[] BT_BASE_UUID_TAIL = bytes(
            0x00,0x00,0x10,0x00, 0x80,0x00,0x00,0x80, 0x5f,0x9b,0x34,0xfb);

    // 24B156 searches for a single UUID, then reads the full attribute
    // range. macOS bluetoothd also sends ServiceSearchAttributeRequest (0x06)
    // and queries PnP (0x1200) and AACP (74ec2172-...) for AirPods.
    private byte[] service(byte[] p, int mtu) throws IOException {
        require(p.length >= 5 && be(p, 3) == p.length - 5);
        if (p[0] == 4 && p.length >= 14) {
            if (be(p, 9) < 7 || (rfcomm == null && !macExtensions() && be(p, 9) < RECORD.length + 2))
                return response(p, 1, bytes(0,3));
            if (p[11] != 0x35 || 13 + (p[12] & 255) >= p.length) return response(p, 1, bytes(0,3));
            int attrEnd = 13 + (p[12] & 255);
            int contOffset = parseContinuation(p, attrEnd);
            if (contOffset < 0) return response(p, 1, bytes(0,5));
            if (contOffset > 0 && sdpPendingBytes != null) {
                return attributes(p, 5, sdpPendingBytes, be(p, 9), mtu, contOffset);
            }
            if (rfcomm != null && be(p, 5) == 1 && be(p, 7) == 2) {
                byte[] list = filterAttributes(ACCESSORY, p, 11, attrEnd);
                return list == null ? response(p, 1, bytes(0,3)) : attributes(p, 5, list, be(p, 9), mtu, 0);
            }
            if (be(p, 5) == 1) {
                int handle = be(p, 7);
                if (handle == 1 && audio) {
                    byte[] list = macExtensions()
                            ? filterAttributes(AUDIO_ATTRS, p, 11, attrEnd)
                            : fullRange(p, 11) ? sequence(RECORD) : null;
                    return list == null ? response(p, 1, bytes(0,3))
                            : attributes(p, 5, list, be(p, 9), mtu, 0);
                }
                if (handle == 3 && appleProductId != 0) {
                    byte[] list = filterAttributes(pnpAttrs(appleProductId), p, 11, attrEnd);
                    return list == null ? response(p, 1, bytes(0,3))
                            : attributes(p, 5, list, be(p, 9), mtu, 0);
                }
                if (handle == 4 && appleProductId != 0) {
                    byte[] list = filterAttributes(AACP_ATTRS, p, 11, attrEnd);
                    return list == null ? response(p, 1, bytes(0,3))
                            : attributes(p, 5, list, be(p, 9), mtu, 0);
                }
                if (handle == 5 && avrcp != null) {
                    byte[] list = filterAttributes(AVRCP_TG_ATTRS, p, 11, attrEnd);
                    return list == null ? response(p, 1, bytes(0,3))
                            : attributes(p, 5, list, be(p, 9), mtu, 0);
                }
                if (handle == 6 && avrcp != null) {
                    byte[] list = filterAttributes(AVRCP_CT_ATTRS, p, 11, attrEnd);
                    return list == null ? response(p, 1, bytes(0,3))
                            : attributes(p, 5, list, be(p, 9), mtu, 0);
                }
            }
            return response(p, 1, bytes(0,2)); // invalid handle
        }
        boolean search = p[0] == 2;
        boolean searchAttr = p[0] == 6 && (rfcomm != null || macExtensions());
        if ((search || searchAttr) && p.length >= 13 && p[5] == 0x35) {
            int end = 7 + (p[6] & 255);
            if (end + 3 > p.length) return response(p, 1, bytes(0,3));
            boolean matchAudio = false, matchAccessory = false, matchPnp = false, matchAacp = false;
            boolean matchAvrcpTg = false, matchAvrcpCt = false;
            int count = 0;
            for (int i = 7; i < end; ) {
                int type = p[i++] & 255;
                ++count;
                if (type == 0x19 && i + 2 <= end) {
                    int uuid = be(p, i);
                    i += 2;
                    boolean browse = uuid == 0x1002;
                    boolean l2cap = uuid == 0x0100;
                    if (this.audio && (browse || l2cap || uuid == 0x110b || uuid == 0x110d || uuid == 0x19))
                        matchAudio = true;
                    if (rfcomm != null && (browse || l2cap || uuid == 3))
                        matchAccessory = true;
                    if (appleProductId != 0 && (browse || uuid == 0x1200))
                        matchPnp = true;
                    if (appleProductId != 0 && (browse || l2cap))
                        matchAacp = true;
                    if (avrcp != null && (browse || l2cap || uuid == 0x110c || uuid == 0x110e || uuid == 0x17))
                        matchAvrcpTg = true;
                    if (avrcp != null && (browse || l2cap || uuid == 0x110e || uuid == 0x110f || uuid == 0x17))
                        matchAvrcpCt = true;
                } else if (type == 0x1a && i + 4 <= end) {
                    int hi = be(p, i), lo = be(p, i + 2);
                    i += 4;
                    if (hi == 0) {
                        boolean browse = lo == 0x1002;
                        boolean l2cap = lo == 0x0100;
                        if (this.audio && (browse || l2cap || lo == 0x110b || lo == 0x110d || lo == 0x19))
                            matchAudio = true;
                        if (rfcomm != null && (browse || l2cap || lo == 3))
                            matchAccessory = true;
                        if (appleProductId != 0 && (browse || lo == 0x1200))
                            matchPnp = true;
                        if (appleProductId != 0 && (browse || l2cap))
                            matchAacp = true;
                        if (avrcp != null && (browse || l2cap || lo == 0x110c || lo == 0x110e || lo == 0x17))
                            matchAvrcpTg = true;
                        if (avrcp != null && (browse || l2cap || lo == 0x110e || lo == 0x110f || lo == 0x17))
                            matchAvrcpCt = true;
                    }
                } else if (type == 0x1c && i + 16 <= end && (rfcomm != null || macExtensions())) {
                    byte[] u128 = Arrays.copyOfRange(p, i, i + 16);
                    i += 16;
                    if (rfcomm != null && Arrays.equals(u128, ACCESSORY_UUID)) matchAccessory = true;
                    else if (appleProductId != 0 && Arrays.equals(u128, AACP_UUID)) matchAacp = true;
                    else if (u128[0] == 0 && u128[1] == 0 && Arrays.equals(Arrays.copyOfRange(u128, 4, 16), BT_BASE_UUID_TAIL)) {
                        int uuid = be(u128, 2);
                        boolean browse = uuid == 0x1002;
                        boolean l2cap = uuid == 0x0100;
                        if (this.audio && (browse || l2cap || uuid == 0x110b || uuid == 0x110d || uuid == 0x19))
                            matchAudio = true;
                        if (appleProductId != 0 && (browse || uuid == 0x1200))
                            matchPnp = true;
                        if (appleProductId != 0 && (browse || l2cap))
                            matchAacp = true;
                        if (avrcp != null && (browse || l2cap || uuid == 0x110c || uuid == 0x110e || uuid == 0x17))
                            matchAvrcpTg = true;
                        if (avrcp != null && (browse || l2cap || uuid == 0x110e || uuid == 0x110f || uuid == 0x17))
                            matchAvrcpCt = true;
                    }
                } else {
                    return response(p, 1, bytes(0,3));
                }
            }
            if (count == 0) return response(p, 1, bytes(0,3));
            int limit = be(p, end);
            if (search && limit != 0 && p.length == end + 3 && p[end + 2] == 0) {
                int[] handles = new int[6];
                int n = 0;
                if (matchAudio && n < limit) handles[n++] = 1;
                if (matchAccessory && n < limit) handles[n++] = 2;
                if (matchPnp && n < limit) handles[n++] = 3;
                if (matchAacp && n < limit) handles[n++] = 4;
                if (matchAvrcpTg && n < limit) handles[n++] = 5;
                if (matchAvrcpCt && n < limit) handles[n++] = 6;
                byte[] body = bytes(0, n, 0, n);
                for (int k = 0; k < n; ++k) body = append(body, bytes(0, 1, 0, handles[k]));
                return response(p, 3, append(body, bytes(0)));
            }
            if (searchAttr && limit >= 7 && end + 4 < p.length && p[end + 2] == 0x35) {
                int attrEnd = end + 4 + (p[end + 3] & 255);
                if (attrEnd >= p.length) return response(p, 1, bytes(0,3));
                int contOffset = parseContinuation(p, attrEnd);
                if (contOffset < 0) return response(p, 1, bytes(0,5));
                if (contOffset > 0 && sdpPendingBytes != null) {
                    return attributes(p, 7, sdpPendingBytes, limit, mtu, contOffset);
                }
                byte[] records = bytes();
                if (matchAudio) {
                    byte[] list = macExtensions()
                            ? filterAttributes(AUDIO_ATTRS, p, end + 2, attrEnd)
                            : fullRange(p, end + 2) ? sequence(RECORD) : null;
                    if (list == null) return response(p, 1, bytes(0,3));
                    records = append(records, list);
                }
                if (matchAccessory) {
                    byte[] list = filterAttributes(ACCESSORY, p, end + 2, attrEnd);
                    if (list == null) return response(p, 1, bytes(0,3));
                    records = append(records, list);
                }
                if (matchPnp) {
                    byte[] list = filterAttributes(pnpAttrs(appleProductId), p, end + 2, attrEnd);
                    if (list == null) return response(p, 1, bytes(0,3));
                    records = append(records, list);
                }
                if (matchAacp) {
                    byte[] list = filterAttributes(AACP_ATTRS, p, end + 2, attrEnd);
                    if (list == null) return response(p, 1, bytes(0,3));
                    records = append(records, list);
                }
                if (matchAvrcpTg) {
                    byte[] list = filterAttributes(AVRCP_TG_ATTRS, p, end + 2, attrEnd);
                    if (list == null) return response(p, 1, bytes(0,3));
                    records = append(records, list);
                }
                if (matchAvrcpCt) {
                    byte[] list = filterAttributes(AVRCP_CT_ATTRS, p, end + 2, attrEnd);
                    if (list == null) return response(p, 1, bytes(0,3));
                    records = append(records, list);
                }
                return attributes(p, 7, sequence(records), limit, mtu, 0);
            }
        }
        return response(p, 1, bytes(0,3)); // unsupported request syntax
    }

    /**
     * Minimal AVCTP 1.4 / AVRCP 1.6 Absolute Volume responder (Bluetooth SIG AVRCP §6.4/§6.7/§6.13).
     * Returns null when the incoming frame is a response or malformed non-command that needs no reply.
     */
    private byte[] avctp(byte[] p) {
        if (avrcp == null || p.length < 3) return null;
        int hdr = p[0] & 255;
        int tlabel = (hdr >> 4) & 0x0f;
        int pktType = (hdr >> 2) & 0x03;
        boolean isResponse = (hdr & 0x02) != 0;
        if (isResponse || pktType != 0) return null;
        int pid = be(p, 1);
        if (pid != 0x110e) {
            return bytes((tlabel << 4) | 0x03, p[1] & 255, p[2] & 255); // Invalid PID
        }
        if (p.length < 6) return null;
        int ctype = p[3] & 0x0f;
        int subunit = p[4] & 255;
        int opcode = p[5] & 255;
        byte[] avcResp;
        if (opcode == 0x30) { // UNIT INFO
            avcResp = bytes(0x0c, 0xff, 0x30, 0x07, 0x48, 0xff, 0xff, 0xff);
        } else if (opcode == 0x31 && p.length >= 7) { // SUBUNIT INFO
            avcResp = bytes(0x0c, 0xff, 0x31, p[6] & 255, 0x48, 0xff, 0xff, 0xff);
        } else if (opcode == 0x00 && p.length >= 13
                && (p[6] & 255) == 0x00 && (p[7] & 255) == 0x19 && (p[8] & 255) == 0x58) {
            int pduId = p[9] & 255;
            int paramLen = be(p, 11);
            int paramStart = 13;
            if (paramStart + paramLen > p.length) {
                avcResp = avrcpVendor(0x0a, subunit, pduId, bytes(0x01));
            } else if (pduId == 0x10 && ctype == 0x01 && paramLen == 1) { // GetCapabilities
                int capId = p[paramStart] & 255;
                if (capId == 0x02) { // COMPANY_ID
                    avcResp = avrcpVendor(0x0c, subunit, 0x10, bytes(0x02, 0x01, 0x00, 0x19, 0x58));
                } else if (capId == 0x03) { // EVENTS_SUPPORTED
                    avcResp = avrcpVendor(0x0c, subunit, 0x10, bytes(0x03, 0x01, 0x0d));
                } else {
                    avcResp = avrcpVendor(0x0a, subunit, 0x10, bytes(0x01));
                }
                output.log("AVRCP GetCapabilities cap=0x" + Integer.toHexString(capId));
            } else if (pduId == 0x31 && ctype == 0x03 && paramLen == 5) { // RegisterNotification
                int eventId = p[paramStart] & 255;
                if (eventId == 0x0d) { // EVENT_VOLUME_CHANGED
                    int vol = Math.max(0, Math.min(127, avrcp.getVolume()));
                    avrcpVolNotifyRegistered = true;
                    avrcpVolNotifyTlabel = tlabel;
                    avrcpVolNotifySubunit = subunit;
                    avcResp = avrcpVendor(0x0f, subunit, 0x31, bytes(0x0d, vol));
                    output.log("AVRCP RegisterNotification(VOLUME_CHANGED) INTERIM vol=" + vol + " tlabel=" + tlabel);
                } else {
                    avcResp = avrcpVendor(0x0a, subunit, 0x31, bytes(0x01));
                }
            } else if (pduId == 0x50 && ctype == 0x00 && paramLen == 1) { // SetAbsoluteVolume
                int req = p[paramStart] & 0x7f;
                int applied = Math.max(0, Math.min(127, avrcp.setVolume(req)));
                avcResp = avrcpVendor(0x09, subunit, 0x50, bytes(applied));
                output.log("AVRCP SetAbsoluteVolume req=" + req + " applied=" + applied);
            } else {
                output.log("AVRCP unsupported pdu=0x" + Integer.toHexString(pduId) + " ctype=" + ctype);
                avcResp = avrcpVendor(0x0a, subunit, pduId, bytes(0x00));
            }
        } else {
            // NOT IMPLEMENTED (0x08), preserving the command payload.
            avcResp = Arrays.copyOfRange(p, 3, p.length);
            avcResp[0] = 0x08;
        }
        return append(bytes((tlabel << 4) | 0x02, 0x11, 0x0e), avcResp);
    }

    private static byte[] avrcpVendor(int respCode, int subunit, int pduId, byte[] params) {
        return append(bytes(respCode, subunit, 0x00, 0x00, 0x19, 0x58, pduId, 0x00,
                (params.length >> 8) & 255, params.length & 255), params);
    }

    private void reset() {
        output.pause();
        configuration = null;
        decoder = null;
        streaming = opened = false;
    }

    private static final byte[] CAPABILITIES = bytes(1,0, 7,6,0,0, 0x33,0x15,2,53);

    private byte[] avdtp(byte[] p) throws IOException {
        require(p.length >= 2 && (p[0] & 15) == 0 && (p[1] & 0xc0) == 0);
        int op = p[1];
        if (macExtensions()) output.log("AVDTP op=" + op + " len=" + p.length);
        byte[] accept = bytes(p[0] | 2, op);
        if (op == 1 && p.length == 2) // Discover a single audio sink.
            return append(accept, bytes(SEID | (configuration == null ? 0 : 2), 8));
        if (p.length < 3 || p[2] != SEID) return bytes(p[0] | 3, op, 0x12);
        if ((op == 2 || op == 12) && p.length == 3) return append(accept, CAPABILITIES);
        if (op == 3 && configuration == null) {
            // Set Configuration: media transport + SBC codec (+ optional Delay Reporting on macOS).
            if (p.length < 14 || (p[3] & 3) != 0 || (p[3] & 255) < 4 || (p[3] & 255) >= 252)
                return bytes(p[0] | 3, op, 7, 0x29);
            boolean hasTransport = false;
            int codecOff = -1;
            for (int i = 4; i < p.length; ) {
                if (i + 2 > p.length) return bytes(p[0] | 3, op, 7, 0x29);
                int cat = p[i] & 255;
                int len = p[i + 1] & 255;
                if (i + 2 + len > p.length) return bytes(p[0] | 3, op, 7, 0x29);
                if (cat == 1 && len == 0) {
                    hasTransport = true;
                } else if (cat == 7 && len == 6 && codecOff < 0) {
                    codecOff = i;
                } else if (macExtensions() && cat == 8 && len == 0) {
                    // Optional AVDTP Delay Reporting capability.
                } else {
                    return bytes(p[0] | 3, op, 7, 0x29);
                }
                i += 2 + len;
            }
            if (!hasTransport || codecOff < 0
                    || p[codecOff + 2] != 0 || p[codecOff + 3] != 0
                    || (p[codecOff + 4] != 0x21 && p[codecOff + 4] != 0x22
                        && p[codecOff + 4] != 0x11 && p[codecOff + 4] != 0x12)
                    || p[codecOff + 5] != 0x15 || p[codecOff + 6] < 2
                    || p[codecOff + 7] < p[codecOff + 6] || p[codecOff + 7] > 53)
                return bytes(p[0] | 3, op, 7, 0x29);
            configuration = bytes(1, 0, 7, 6,
                    p[codecOff + 2], p[codecOff + 3], p[codecOff + 4],
                    p[codecOff + 5], p[codecOff + 6], p[codecOff + 7]);
            rate = (p[codecOff + 4] & 0x20) != 0 ? 44100 : 48000;
            if (macExtensions()) output.log("AVDTP configured SBC rate=" + rate);
        } else if (op == 4 && configuration != null && p.length == 3) {
            return append(accept, configuration);
        } else if (op == 6 && configuration != null && !opened && p.length == 3) {
            opened = true;
        } else if (op == 7 && opened && !streaming && channel(MEDIA).ready() && p.length == 3) {
            decoder = new BluetoothSbc(rate, (configuration[6] & 1) != 0, configuration[8], configuration[9]);
            streaming = true;
        } else if (op == 9 && streaming && p.length == 3) {
            streaming = false;
            output.pause();
        } else if ((op == 10 || (op == 8 && (opened || configuration != null))) && p.length == 3) {
            reset();
        } else if (op == 13 && (opened || streaming) && p.length == 5) {
            // AVDTP DelayReport (optional; accept cleanly on macOS).
        } else if (op == 7 || op == 9) {
            return bytes(p[0] | 3, op, SEID, 0x31);
        } else return bytes(p[0] | 3, op, 0x31);
        return accept;
    }

    private void media(byte[] p) throws IOException {
        // Four-byte L2CAP header, plain RTP v2 and a whole number of SBC frames.
        require(streaming && p.length >= 17 && (p[4] & 255) == 0x80 && p[16] > 0 && p[16] <= 15);
        int pos = 17, count = 0;
        for (int i = 0; i < p[16]; ++i) {
            pos = decoder.decode(p, pos, pcm, count);
            require(pos >= 0);
            count += 256;
        }
        require(pos == p.length);
        if (macExtensions() && mediaLogged < 3) {
            mediaLogged++;
            output.log("AVDTP media #" + mediaLogged + " rate=" + rate + " samples=" + count);
        }
        output.play(rate, pcm, count);
    }
}
