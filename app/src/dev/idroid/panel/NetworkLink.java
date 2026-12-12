// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.RouteInfo;
import android.util.Log;

import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;

/** The default network's IPv4 prefixes and next hop, which an app cannot read from Linux's
 * routing tables. Keep one subscription across panel reconnections and activity recreation. */
final class NetworkLink extends ConnectivityManager.NetworkCallback {
    private static NetworkLink current;
    private final File file;
    private Network active;

    private NetworkLink(File home) {
        file = new File(home, "network-v4");
    }

    static synchronized void start(Context context, File home) {
        ConnectivityManager cm = context.getApplicationContext().getSystemService(ConnectivityManager.class);
        if (cm == null || (current != null && current.file.getParentFile().equals(home))) return;
        try {
            if (current != null) cm.unregisterNetworkCallback(current);
            current = new NetworkLink(home);
            current.active = cm.getActiveNetwork();
            current.write(current.active == null ? null : cm.getLinkProperties(current.active));
            cm.registerDefaultNetworkCallback(current);
        } catch (RuntimeException e) {
            current = null;
            Log.w("iDroid", "Default network unavailable", e);
        }
    }

    @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
        synchronized (NetworkLink.class) {
            if (current != this) return;
            active = network;
            write(properties);
        }
    }

    @Override public void onLost(Network network) {
        synchronized (NetworkLink.class) {
            if (current != this || !network.equals(active)) return;
            active = null;
            write(null);
        }
    }

    // One 16-byte record per IPv4 address. A direct default has no gateway.
    private void write(LinkProperties properties) {
        File tmp = new File(file.getParentFile(), "network-v4.tmp");
        try {
            try (DataOutputStream out = new DataOutputStream(new FileOutputStream(tmp))) {
                Set<String> written = new HashSet<>();
                if (properties != null) {
                    byte[] gateway = new byte[4];
                    boolean hasDefault = false;
                    for (RouteInfo r : properties.getRoutes()) {
                        if (r.isDefaultRoute() && r.getDestination().getAddress() instanceof Inet4Address) {
                            hasDefault = true;
                            if (r.getGateway() instanceof Inet4Address) gateway = r.getGateway().getAddress();
                            break;
                        }
                    }
                    for (LinkAddress a : properties.getLinkAddresses()) {
                        if (!(a.getAddress() instanceof Inet4Address)) continue;
                        if (!written.add(a.getAddress().getHostAddress())) continue;
                        out.write(a.getAddress().getAddress());
                        int prefix = a.getPrefixLength();
                        out.writeInt(prefix == 0 ? 0 : -1 << (32 - prefix));
                        out.write(gateway);
                        out.writeInt(hasDefault ? 1 : 0);
                    }
                }
                // Stacked CLAT IPv4 interfaces (e.g. v4-rmnet* 192.0.0.4/32 on an
                // IPv6-only cellular default) appear in no LinkProperties this app can
                // read, so the records above can be empty while the kernel's IPv4
                // source is a CLAT address it then cannot match to a prefix or next
                // hop. Enumerate the interfaces directly and append any IPv4 address
                // not already published: point-to-point links (CLAT) are their own
                // gateway, and the kernel only matches a record by the address its
                // sockets actually source from.
                Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
                if (ifs != null) while (ifs.hasMoreElements()) {
                    NetworkInterface ni = ifs.nextElement();
                    if (!ni.isUp()) continue;
                    for (InetAddress ia : Collections.list(ni.getInetAddresses())) {
                        if (!(ia instanceof Inet4Address)) continue;
                        if (!written.add(ia.getHostAddress())) continue;
                        int prefix = 32;
                        for (InterfaceAddress ifa : ni.getInterfaceAddresses())
                            if (ifa.getAddress().equals(ia)) prefix = ifa.getNetworkPrefixLength();
                        out.write(ia.getAddress());
                        out.writeInt(prefix == 0 ? 0 : -1 << (32 - prefix));
                        out.write(ni.isPointToPoint() ? ia.getAddress() : new byte[4]);
                        out.writeInt(1);
                    }
                }
            }
            if (!tmp.renameTo(file)) throw new IOException("Cannot publish IPv4 routes");
        } catch (IOException e) {
            tmp.delete();
            file.delete();
            Log.w("iDroid", "Cannot update network-v4", e);
        }
    }
}
