package io.github.autosimple;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.os.SystemClock;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.UUID;

/**
 * Automatic connection: the phone calls over Bluetooth, gets the details of our Wi-Fi network and
 * then connects to our port. All threads here only wait, so they cost nothing during projection.
 */
@SuppressLint("MissingPermission") // targetSdk 28: the install-time Bluetooth permissions are enough.
final class Wireless implements Handshake.Owner {
    interface Listener {
        /** Called on a background thread. The receiver owns the connection. */
        void onPhoneConnected(SocketChannel phone);
        /** Called on a background thread. */
        void onWirelessStatus();
    }

    static final int PORT = 5288;
    private static final UUID ANDROID_AUTO = UUID.fromString("4de17a00-52cb-11e6-bdf4-0800200c9a66");
    private static final int RETRY_MS = 3000;
    // Hidden BluetoothProfile constants for the car side of the music and calls links.
    private static final int A2DP_SINK = 11, HEADSET_CLIENT = 16;

    private final Context context;
    private final Listener listener;
    private final WifiGroup group;
    private final BluetoothAdapter bluetooth = BluetoothAdapter.getDefaultAdapter();

    private volatile boolean stopped;
    private volatile boolean accepting = true;
    private volatile String status = "starting";
    private volatile String lastProblem = "";
    private volatile BluetoothServerSocket bluetoothServer;
    private volatile ServerSocketChannel wifiServer;
    private volatile Handshake handshake;
    private volatile BluetoothSocket phoneLink;
    private volatile String lastCaller;
    private volatile long lastCallMs = SystemClock.elapsedRealtime();

    Wireless(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        group = new WifiGroup(this.context);
    }

    void start() {
        new Thread(new Runnable() {
            public void run() { serveWifi(); }
        }, "aa-wifi").start();
        if (bluetooth == null) {
            status = "not possible, Android sees no Bluetooth here";
            return;
        }
        new Thread(new Runnable() {
            public void run() { serveBluetooth(); }
        }, "aa-bluetooth").start();
    }

    void stop() {
        stopped = true;
        hangUp();
        try {
            if (bluetoothServer != null) bluetoothServer.close();
            if (wifiServer != null) wifiServer.close();
        } catch (IOException ignored) {
            // Closing is best effort.
        }
        group.close();
    }

    /** False while another connection is in use or the user has stopped the app. */
    void setAccepting(boolean accepting) { this.accepting = accepting; }

    /** Ends the Bluetooth talk, after which the phone calls again by itself. */
    void hangUp() {
        BluetoothSocket open = phoneLink;
        if (bluetooth != null) status = "waiting for the phone over Bluetooth";
        try {
            if (open != null) open.close();
        } catch (IOException ignored) {
            // Already gone.
        }
    }

    String describe() { return "Automatic connection: " + status + lastProblem; }

    @Override
    public void onStatus(String text) {
        status = text;
        listener.onWirelessStatus();
    }

    // ---- Bluetooth ----

    private void serveBluetooth() {
        while (!stopped) {
            try {
                if (!bluetooth.isEnabled()) throw new IOException("Bluetooth is off");
                BluetoothServerSocket server = bluetooth.listenUsingRfcommWithServiceRecord("AndroidAuto", ANDROID_AUTO);
                bluetoothServer = server;
                try {
                    if (stopped) return;
                    onStatus("waiting for the phone over Bluetooth");
                    while (!stopped) talk(server.accept());
                } finally {
                    server.close();
                }
            } catch (IOException e) {
                if (stopped) return;
                if (!bluetooth.isEnabled()) onStatus("Bluetooth is off");
                SystemClock.sleep(RETRY_MS);
            }
        }
    }

    private void talk(BluetoothSocket phone) throws IOException {
        lastCallMs = SystemClock.elapsedRealtime();
        if (!accepting) {
            phone.close();
            return;
        }
        phoneLink = phone;
        lastCaller = phone.getRemoteDevice().getAddress();
        StartLog.add(context, "the phone called over Bluetooth");
        onStatus("the phone called, starting our Wi-Fi network");
        Handshake talk = new Handshake(phone.getInputStream(), phone.getOutputStream(), phone, this);
        handshake = talk;
        String end = talk.run();
        handshake = null;
        phoneLink = null;
        lastCallMs = SystemClock.elapsedRealtime();
        if (!end.equals("ended")) lastProblem = "\nLast try: " + end + " (" + group.band + ")";
        onStatus("waiting for the phone over Bluetooth");
    }

    @Override
    public Handshake.Access openNetwork() throws IOException {
        Handshake.Access access = group.open();
        access.port = PORT;
        onStatus("our Wi-Fi network is ready (" + group.band + ")");
        return access;
    }

    boolean isMusicLinked() { return isLinked(A2DP_SINK); }

    private boolean isLinked(int profile) {
        return bluetooth != null && bluetooth.isEnabled()
                && bluetooth.getProfileConnectionState(profile) == BluetoothAdapter.STATE_CONNECTED;
    }

    /** True when a phone is on Bluetooth but has not called for this long. */
    boolean isPhoneSilent(long ms) {
        return handshake == null && SystemClock.elapsedRealtime() - lastCallMs > ms
                && (isLinked(HEADSET_CLIENT) || isLinked(A2DP_SINK));
    }

    /** The phone looks for Android Auto only when Bluetooth connects, so make it connect again. */
    void restartBluetooth() {
        if (bluetooth == null) return;
        lastCallMs = SystemClock.elapsedRealtime();
        new Thread(new Runnable() {
            public void run() {
                onStatus("restarting Bluetooth");
                bluetooth.disable();
                for (int i = 0; i < 20 && bluetooth.getState() != BluetoothAdapter.STATE_OFF; i++) SystemClock.sleep(500);
                // Keep asking: leaving the unit without Bluetooth would be worse than no connection.
                for (int i = 0; i < 20 && !bluetooth.isEnabled(); i++) {
                    bluetooth.enable();
                    SystemClock.sleep(1000);
                }
            }
        }, "aa-bluetooth-restart").start();
    }

    // ---- Wi-Fi ----

    private void serveWifi() {
        while (!stopped) {
            try {
                ServerSocketChannel server = ServerSocketChannel.open();
                wifiServer = server;
                try {
                    server.socket().setReuseAddress(true);
                    server.socket().bind(new InetSocketAddress(PORT));
                    while (!stopped) {
                        SocketChannel phone = server.accept();
                        if (!accepting) {
                            phone.close();
                            continue;
                        }
                        Handshake talk = handshake;
                        if (talk != null) talk.connected();
                        if (lastCaller != null) Settings.setPhone(context, lastCaller);
                        lastProblem = "";
                        onStatus("connected (" + group.band + ")");
                        listener.onPhoneConnected(phone);
                    }
                } finally {
                    server.close();
                }
            } catch (IOException e) {
                if (!stopped) SystemClock.sleep(RETRY_MS);
            }
        }
    }
}
