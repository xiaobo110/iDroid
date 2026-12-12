// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.net.TransportInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * The client end of ikernel's Wi-Fi link (kernel/hostlink.h): mirrors Android's live
 * Wi-Fi state, link properties, and signal metrics into iOS's en0 bridge (kernel/wifi.h).
 */
final class WifiLink {
    private static final int MAGIC = 0x46574449;  // 'IDWF'
    private static final byte[] FALLBACK_SSID = "Android Wi-Fi".getBytes(StandardCharsets.UTF_8);
    private static final byte[] FALLBACK_BSSID = {0x02, (byte) 0xd2, 0x7a, 0x00, 0x00, 0x02};

    private static WifiLink instance;

    private final Context app;
    private final Object lock = new Object();
    private byte[] last;
    private boolean fresh;
    private LocalSocket socket;
    private boolean started;

    private volatile Network activeWifiNetwork;
    private volatile NetworkCapabilities activeCaps;
    private volatile LinkProperties activeProps;

    private WifiLink(Context c) {
        app = c;
    }

    static File socketPath(Context c) {
        return new File(Kernel.home(c), "wifi.sock");
    }

    static synchronized void start(Context c) {
        if (instance == null) instance = new WifiLink(c.getApplicationContext());
        instance.begin();
    }

    private void begin() {
        if (started) return;
        started = true;

        ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
        if (cm != null) {
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build();
            ConnectivityManager.NetworkCallback cb = Build.VERSION.SDK_INT >= 31
                    ? new WifiNetworkCallback(cm, ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO)
                    : new WifiNetworkCallback(cm);
            try {
                cm.registerNetworkCallback(req, cb);
            } catch (SecurityException ignored) {
            }

            // Seed initial snapshot from the active network, or fall back to scanning all
            // networks so an active VPN over Wi-Fi does not hide the underlying Wi-Fi link.
            seedInitialNetwork(cm);
        }

        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                publish();
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
        filter.addAction(WifiManager.RSSI_CHANGED_ACTION);
        filter.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        if (Build.VERSION.SDK_INT >= 33)
            app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else
            app.registerReceiver(receiver, filter);

        publish();
        new Thread(this::run, "wifi-link").start();
    }

    private final class WifiNetworkCallback extends ConnectivityManager.NetworkCallback {
        private final ConnectivityManager cm;

        WifiNetworkCallback(ConnectivityManager cm) {
            this.cm = cm;
        }

        @android.annotation.TargetApi(31)
        WifiNetworkCallback(ConnectivityManager cm, int flags) {
            super(flags);
            this.cm = cm;
        }

        @Override
        public void onAvailable(Network network) {
            activeWifiNetwork = network;
            activeCaps = cm.getNetworkCapabilities(network);
            activeProps = cm.getLinkProperties(network);
            publish();
        }

        @Override
        public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
            activeWifiNetwork = network;
            activeCaps = caps;
            publish();
        }

        @Override
        public void onLinkPropertiesChanged(Network network, LinkProperties props) {
            activeWifiNetwork = network;
            activeProps = props;
            publish();
        }

        @Override
        public void onLost(Network network) {
            if (network.equals(activeWifiNetwork)) {
                activeWifiNetwork = null;
                activeCaps = null;
                activeProps = null;
                seedInitialNetwork(cm);
                publish();
            }
        }
    }

    @SuppressWarnings("deprecation")
    private void seedInitialNetwork(ConnectivityManager cm) {
        if (cm == null) return;
        try {
            Network cur = cm.getActiveNetwork();
            if (trySelectWifiNetwork(cm, cur)) return;
            for (Network net : cm.getAllNetworks()) {
                if (trySelectWifiNetwork(cm, net)) return;
            }
        } catch (SecurityException ignored) {
        }
    }

    private boolean trySelectWifiNetwork(ConnectivityManager cm, Network net) {
        if (net == null) return false;
        NetworkCapabilities caps = cm.getNetworkCapabilities(net);
        if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
            activeWifiNetwork = net;
            activeCaps = caps;
            activeProps = cm.getLinkProperties(net);
            return true;
        }
        return false;
    }

    private static byte[] truncateUtf8(String s, int maxBytes) {
        byte[] full = s.getBytes(StandardCharsets.UTF_8);
        if (full.length <= maxBytes) return full;
        int end = maxBytes;
        while (end > 0 && (full[end] & 0xC0) == 0x80) --end;
        if (end == 0) end = maxBytes;
        byte[] out = new byte[end];
        System.arraycopy(full, 0, out, 0, end);
        return out;
    }

    @SuppressWarnings("deprecation")
    private WifiInfo currentWifiInfo(NetworkCapabilities caps) {
        if (Build.VERSION.SDK_INT >= 29 && caps != null) {
            TransportInfo ti = caps.getTransportInfo();
            if (ti instanceof WifiInfo) return (WifiInfo) ti;
        }
        WifiManager wm = app.getSystemService(WifiManager.class);
        if (wm != null) {
            try {
                return wm.getConnectionInfo();
            } catch (SecurityException ignored) {
            }
        }
        return null;
    }

    private void publish() {
        WifiManager wm = app.getSystemService(WifiManager.class);
        boolean powered = false;
        if (wm != null) {
            try {
                powered = wm.isWifiEnabled();
            } catch (SecurityException ignored) {
            }
        }
        NetworkCapabilities caps = activeCaps;
        LinkProperties props = activeProps;
        if (activeWifiNetwork == null) {
            seedInitialNetwork(app.getSystemService(ConnectivityManager.class));
            caps = activeCaps;
            props = activeProps;
        }
        boolean associated = activeWifiNetwork != null && caps != null &&
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        if (associated) powered = true;

        int rssi = -52;
        int freq = 5180;
        int speed = 866;
        byte[] ssidBytes = FALLBACK_SSID;
        byte[] bssidBytes = FALLBACK_BSSID;

        WifiInfo info = associated ? currentWifiInfo(caps) : null;
        if (info != null) {
            int r = info.getRssi();
            if (r > -120 && r < 0) rssi = r;
            int f = info.getFrequency();
            if (f >= 2400 && f <= 7200) freq = f;
            int s = Build.VERSION.SDK_INT >= 29 ? info.getTxLinkSpeedMbps() : info.getLinkSpeed();
            if (s <= 0) s = info.getLinkSpeed();
            if (s > 0) speed = s;
            String rawSsid = info.getSSID();
            if (rawSsid != null && !rawSsid.isEmpty() && !"<unknown ssid>".equals(rawSsid)) {
                if (rawSsid.length() >= 2 && rawSsid.startsWith("\"") && rawSsid.endsWith("\"")) {
                    rawSsid = rawSsid.substring(1, rawSsid.length() - 1);
                }
                if (!rawSsid.isEmpty()) {
                    ssidBytes = truncateUtf8(rawSsid, 32);
                }
            }
            byte[] parsedBssid = parseMac(info.getBSSID());
            if (parsedBssid != null) bssidBytes = parsedBssid;
        }

        byte[] ip4 = new byte[4];
        byte[] mask4 = new byte[4];
        byte[] gw4 = new byte[4];
        if (associated && props != null) {
            for (LinkAddress la : props.getLinkAddresses()) {
                InetAddress addr = la.getAddress();
                if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                    ip4 = addr.getAddress();
                    int prefix = Math.max(0, Math.min(32, la.getPrefixLength()));
                    int m = prefix == 0 ? 0 : (int) (0xffffffffL << (32 - prefix));
                    mask4[0] = (byte) ((m >>> 24) & 0xff);
                    mask4[1] = (byte) ((m >>> 16) & 0xff);
                    mask4[2] = (byte) ((m >>> 8) & 0xff);
                    mask4[3] = (byte) (m & 0xff);
                    break;
                }
            }
            for (RouteInfo ri : props.getRoutes()) {
                InetAddress gw = ri.getGateway();
                if (ri.isDefaultRoute() && gw instanceof Inet4Address) {
                    gw4 = gw.getAddress();
                    break;
                }
            }
        }

        // 88-byte little-endian record: u32 'IDWF' + wifi::Report (84 bytes).
        ByteBuffer b = ByteBuffer.allocate(88).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(MAGIC);
        b.putInt(powered ? 1 : 0);
        b.putInt(associated ? 1 : 0);
        b.putInt(rssi);
        b.putInt(freq);
        b.putInt(speed);
        b.put(ip4);    // network byte order
        b.put(mask4);  // network byte order
        b.put(gw4);    // network byte order
        int slen = associated ? Math.min(ssidBytes.length, 32) : 0;
        b.putInt(slen);
        byte[] ssidField = new byte[32];
        if (slen > 0) System.arraycopy(ssidBytes, 0, ssidField, 0, slen);
        b.put(ssidField);
        b.put(bssidBytes, 0, 6);
        b.put(new byte[10]);  // reserved

        synchronized (lock) {
            last = b.array();
            fresh = true;
            lock.notifyAll();
        }
    }

    private static byte[] parseMac(String s) {
        if (s == null || "02:00:00:00:00:00".equals(s)) return null;
        String[] parts = s.split(":");
        if (parts.length != 6) return null;
        byte[] out = new byte[6];
        try {
            for (int i = 0; i < 6; i++) out[i] = (byte) Integer.parseInt(parts[i], 16);
        } catch (NumberFormatException e) {
            return null;
        }
        return out;
    }

    private void run() {
        while (true) {
            byte[] report;
            LocalSocket s;
            synchronized (lock) {
                while (!fresh) {
                    try {
                        lock.wait();
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                report = last;
                fresh = false;
                s = socket;
            }
            try {
                if (s == null) s = connect();
                OutputStream out = s.getOutputStream();
                out.write(report);
                out.flush();
            } catch (IOException e) {
                lost(s);
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException x) {
                    return;
                }
            }
        }
    }

    private LocalSocket connect() throws IOException {
        LocalSocket s = new LocalSocket();
        try {
            s.connect(new LocalSocketAddress(socketPath(app).getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            if (s.getPeerCredentials().getUid() != android.os.Process.myUid())
                throw new IOException("unexpected wifi socket peer");
        } catch (IOException e) {
            s.close();
            throw e;
        }
        synchronized (lock) {
            socket = s;
        }
        new Thread(() -> {
            try {
                while (s.getInputStream().read() >= 0) {
                }
            } catch (IOException ignored) {
            }
            lost(s);
        }, "wifi-link-watch").start();
        return s;
    }

    private void lost(LocalSocket s) {
        synchronized (lock) {
            if (socket != s) return;
            socket = null;
            fresh = true;
            lock.notifyAll();
        }
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }
}
