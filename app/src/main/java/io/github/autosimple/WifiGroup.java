package io.github.autosimple;

import android.annotation.SuppressLint;
import android.content.Context;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Looper;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** The unit's own Wi-Fi network for the phone, made with Wi-Fi Direct. */
@SuppressLint("MissingPermission") // targetSdk 28: the install-time Wi-Fi permissions are enough.
final class WifiGroup {
    private static final int UNRESTRICTED = 0;

    private final Context context;
    private final WifiManager wifi;
    private final WifiP2pManager p2p;
    private volatile WifiP2pManager.Channel channel;
    /** Some drivers never answer a channel request, and asking again would only waste time. */
    private boolean channelRequestsFail;
    /** Shown on screen, because Android 8 cannot tell which band the group really uses. */
    volatile String band = "existing group";

    WifiGroup(Context context) {
        this.context = context;
        wifi = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
        p2p = (WifiP2pManager) context.getSystemService(Context.WIFI_P2P_SERVICE);
    }

    /** Returns the running network or starts one. Blocks for up to about a minute; not for the UI thread. */
    synchronized Handshake.Access open() throws IOException {
        if (p2p == null) throw new IOException("this unit has no Wi-Fi Direct");
        if (!wifi.isWifiEnabled()) {
            wifi.setWifiEnabled(true);
            for (int i = 0; i < 20 && !wifi.isWifiEnabled(); i++) pause(500);
        }
        if (channel == null) {
            channel = p2p.initialize(context, Looper.getMainLooper(), new WifiP2pManager.ChannelListener() {
                public void onChannelDisconnected() { channel = null; }
            });
        }
        if (channel == null) throw new IOException("Wi-Fi Direct did not start");

        WifiP2pGroup group = currentGroup();
        if (group != null && group.isGroupOwner()) return describe(group);

        int first = preferredChannel();
        String problem = "";
        // The last try leaves the choice to the driver: a slow band is better than no connection.
        for (int number : new int[] {first, first, first == 36 ? 149 : 36, UNRESTRICTED}) {
            band = requestChannel(number);
            Answer created = new Answer();
            p2p.createGroup(channel(), created);
            if (created.await(10_000)) {
                for (int i = 0; i < 20; i++) {
                    group = currentGroup();
                    if (group != null && group.isGroupOwner() && address(group.getInterface()) != null) return describe(group);
                    pause(500);
                }
            }
            problem = created.toString();
            Answer removed = new Answer();
            p2p.removeGroup(channel(), removed);
            removed.await(3000);
            pause(1000);
        }
        throw new IOException("Wi-Fi Direct could not start a network (" + problem + ")");
    }

    /** Does not wait for the result. */
    void close() {
        final WifiP2pManager.Channel open = channel;
        if (open == null) return;
        WifiP2pManager.ActionListener then = new WifiP2pManager.ActionListener() {
            // The channel limit outlives the app, so lift it for the unit's other apps.
            public void onSuccess() { setChannel(open, UNRESTRICTED, null); }
            public void onFailure(int reason) { onSuccess(); }
        };
        p2p.removeGroup(open, then);
    }

    /**
     * 5 GHz, away from Bluetooth music. If the unit is on another 5 GHz network, the same channel,
     * so that its single radio need not jump between two.
     */
    private int preferredChannel() {
        WifiInfo info = wifi.getConnectionInfo();
        int frequency = info == null ? 0 : info.getFrequency();
        boolean usable = frequency >= 5180 && frequency <= 5240 || frequency >= 5745 && frequency <= 5825;
        return usable ? (frequency - 5000) / 5 : 36;
    }

    /** Must happen while no group exists. Returns a description of what happened. */
    private String requestChannel(int number) throws IOException {
        if (channelRequestsFail) return "band chosen by the unit";
        Answer answer = new Answer();
        if (!setChannel(channel(), number, answer)) {
            channelRequestsFail = true;
            return "band chosen by the unit";
        }
        boolean accepted = answer.await(2000);
        if (answer.isMissing()) channelRequestsFail = true;
        return number == UNRESTRICTED || !accepted ? "band chosen by the unit" : "channel " + number;
    }

    /** Hidden in Android, but the only way to ask for 5 GHz before Android 10. */
    private boolean setChannel(WifiP2pManager.Channel open, int number, WifiP2pManager.ActionListener listener) {
        try {
            WifiP2pManager.class.getMethod("setWifiP2pChannels", WifiP2pManager.Channel.class, int.class, int.class,
                    WifiP2pManager.ActionListener.class).invoke(p2p, open, 0, number, listener);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private WifiP2pManager.Channel channel() throws IOException {
        WifiP2pManager.Channel open = channel;
        if (open == null) throw new IOException("Wi-Fi Direct stopped");
        return open;
    }

    private WifiP2pGroup currentGroup() throws IOException {
        final CountDownLatch done = new CountDownLatch(1);
        final WifiP2pGroup[] result = new WifiP2pGroup[1];
        p2p.requestGroupInfo(channel(), new WifiP2pManager.GroupInfoListener() {
            public void onGroupInfoAvailable(WifiP2pGroup group) {
                result[0] = group;
                done.countDown();
            }
        });
        return await(done, 3000) ? result[0] : null;
    }

    private static Handshake.Access describe(WifiP2pGroup group) throws IOException {
        Handshake.Access access = new Handshake.Access();
        access.ssid = group.getNetworkName();
        access.key = group.getPassphrase();
        access.ip = address(group.getInterface());
        access.bssid = hardwareAddress(group.getInterface());
        if (access.ssid == null || access.key == null || access.ip == null) {
            throw new IOException("Wi-Fi Direct hides its network details");
        }
        return access;
    }

    private static String address(String interfaceName) throws IOException {
        NetworkInterface link = interfaceName == null ? null : NetworkInterface.getByName(interfaceName);
        if (link == null) return null;
        for (InetAddress address : Collections.list(link.getInetAddresses())) {
            if (address instanceof Inet4Address) return address.getHostAddress();
        }
        return null;
    }

    /** Not the group owner's device address, which can differ from what the phone sees on air. */
    private static String hardwareAddress(String interfaceName) throws IOException {
        NetworkInterface link = NetworkInterface.getByName(interfaceName);
        byte[] mac = link == null ? null : link.getHardwareAddress();
        StringBuilder text = new StringBuilder();
        if (mac != null) {
            for (byte b : mac) text.append(text.length() == 0 ? "" : ":").append(String.format("%02X", b & 0xFF));
        }
        return text.toString();
    }

    private static void pause(long ms) throws IOException {
        await(new CountDownLatch(1), ms);
    }

    private static boolean await(CountDownLatch latch, long ms) throws IOException {
        try {
            return latch.await(ms, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            throw new IOException("interrupted");
        }
    }

    /** Turns Wi-Fi Direct's callback into something a background thread can wait for. */
    private static final class Answer implements WifiP2pManager.ActionListener {
        private static final int SUCCESS = -1, MISSING = -2;
        private final CountDownLatch done = new CountDownLatch(1);
        private volatile int result = MISSING;

        @Override public void onSuccess() { set(SUCCESS); }
        @Override public void onFailure(int reason) { set(reason); }

        private void set(int value) {
            result = value;
            done.countDown();
        }

        boolean await(long ms) throws IOException {
            WifiGroup.await(done, ms);
            return result == SUCCESS;
        }

        boolean isMissing() { return result == MISSING; }

        @Override
        public String toString() {
            return result == SUCCESS ? "no address" : result == MISSING ? "no answer" : "code " + result;
        }
    }
}
