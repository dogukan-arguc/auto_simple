package io.github.autosimple.probe;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.os.SystemClock;
import java.io.DataInputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;

/** Checks that Android Auto's head unit server on the phone answers over the phone's own hotspot. */
final class PhoneTest {
    private static final int PORT = 5277;
    private static final int TIMEOUT_MS = 5000;
    /** Channel 0, unfragmented, 6 bytes: VERSION_REQUEST for protocol 1.1. */
    private static final byte[] VERSION_REQUEST = {0, 3, 0, 6, 0, 1, 0, 1, 0, 1};

    private final Context context;

    PhoneTest(Context context) { this.context = context; }

    String run() {
        StringBuilder out = new StringBuilder("On the phone: hotspot on, then Android Auto settings >\n"
                + "menu > Start head unit server. Connect this unit to the hotspot.\n\n");
        ConnectivityManager cm =
                (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        Network wifi = null;
        for (Network network : cm.getAllNetworks()) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) wifi = network;
        }
        if (wifi == null) return out.append("FAILED: not connected to Wi-Fi\n").toString();
        InetAddress phone = gateway(cm.getLinkProperties(wifi));
        if (phone == null) return out.append("FAILED: Wi-Fi has no gateway address\n").toString();
        out.append("Phone address: ").append(phone.getHostAddress()).append('\n');

        // The Wi-Fi network's own factory: Android may avoid a Wi-Fi network without internet.
        try (Socket socket = wifi.getSocketFactory().createSocket()) {
            long start = SystemClock.elapsedRealtime();
            socket.connect(new InetSocketAddress(phone, PORT), TIMEOUT_MS);
            out.append("TCP ").append(PORT).append(": OPEN in ")
                    .append(SystemClock.elapsedRealtime() - start).append(" ms\n");
            socket.setSoTimeout(TIMEOUT_MS);
            socket.getOutputStream().write(VERSION_REQUEST);
            DataInputStream in = new DataInputStream(socket.getInputStream());
            in.readUnsignedShort(); // channel and flags
            int length = in.readUnsignedShort();
            int type = in.readUnsignedShort();
            if (type != 2 || length < 8) {
                return out.append("FAILED: unexpected reply, type ").append(type)
                        .append(" length ").append(length).append('\n').toString();
            }
            out.append("Android Auto replied: protocol ").append(in.readUnsignedShort()).append('.')
                    .append(in.readUnsignedShort());
            int status = in.readShort();
            out.append(", status ").append(status).append("\n\n")
                    .append(status == 0 ? "SUCCESS: this connection method works\n"
                            : "FAILED: phone rejected the protocol version\n");
        } catch (Exception e) {
            out.append("FAILED: ").append(e).append('\n');
        }
        return out.toString();
    }

    private static InetAddress gateway(LinkProperties link) {
        if (link == null) return null;
        for (RouteInfo route : link.getRoutes()) {
            if (route.isDefaultRoute() && route.getGateway() instanceof Inet4Address
                    && !route.getGateway().isAnyLocalAddress()) return route.getGateway();
        }
        return null;
    }
}
