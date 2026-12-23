package io.github.autosimple;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.Surface;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.Calendar;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLEngineResult.HandshakeStatus;

/**
 * One Android Auto connection. Either the phone has already connected to us (see Wireless), or we
 * dial the head unit server that the user started on the phone.
 *
 * The reader thread receives, decrypts, feeds the decoder and acknowledges. A second thread sends
 * touches and pings, because network writes are not allowed on the UI thread.
 */
final class Session {
    interface Listener {
        /** Called on the reader thread. */
        void onStatus(String status);
        /** Called on the reader thread once the phone starts sending video. */
        void onVideoStarted();
        /** Android Auto's own exit button. Called on the reader thread. */
        void onExitRequested();
        /** Called once, on the reader thread. */
        void onClosed(String reason, Stats stats);
    }

    private static final int PORT = 5277;
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int PING_INTERVAL_MS = 4000;
    private static final int SILENCE_LIMIT_MS = 15_000;
    /** Frames the phone may send ahead of our acknowledgements. Small, to keep the delay short. */
    private static final int VIDEO_WINDOW = 6;
    private static final int MAX_MESSAGE = 4 * 1024 * 1024;
    private static final int TLS_RECORD = 17 * 1024;

    private static final int FIRST = 1, LAST = 2, CONTROL = 4, ENCRYPTED = 8;
    private static final int CH_CONTROL = 0, CH_SENSOR = 1, CH_VIDEO = 2, CH_INPUT = 3, CH_SYSTEM_AUDIO = 5, CH_MIC = 7;
    private static final int SENSOR_NIGHT = 10, SENSOR_DRIVING_STATUS = 13;
    private static final int FOCUS_PROJECTED = 1, FOCUS_NATIVE = 2;

    private final Context context;
    private final Listener listener;
    final boolean isIncoming;
    private final Stats stats = new Stats();
    private final Video video = new Video(stats);
    private final HandlerThread senderThread = new HandlerThread("aa-sender");
    private final Handler sender;

    private volatile SocketChannel channel;
    private volatile boolean closed;
    private volatile boolean secure;
    private volatile String closeReason;
    private volatile long lastReceivedMs;
    private volatile boolean surfaceReady;
    private volatile boolean videoConfigured;
    private volatile boolean nightRequested;
    private volatile int lastNight = -1;

    private SSLEngine engine;
    /** Received bytes that are not processed yet, always between position and limit. */
    private final ByteBuffer in = ByteBuffer.allocateDirect(128 * 1024);
    /** Messages being put back together, per channel: audio may arrive between two video pieces. */
    private final ByteBuffer[] messages = new ByteBuffer[256];
    private final int[] mediaSessions = new int[256];

    private final Object writeLock = new Object();
    private final ByteBuffer plain = ByteBuffer.allocateDirect(16 * 1024);
    private final ByteBuffer wire = ByteBuffer.allocateDirect(4 + 2 * TLS_RECORD);

    /** @param incoming a connection the phone made, or null to dial the phone */
    Session(Context context, SocketChannel incoming, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        channel = incoming;
        isIncoming = incoming != null;
        in.limit(0);
        senderThread.start();
        sender = new Handler(senderThread.getLooper());
    }

    void start() {
        new Thread(new Runnable() {
            public void run() { runConnection(); }
        }, "aa-reader").start();
    }

    /** Safe from any thread. The listener hears about it from the reader thread. */
    void close(String reason) {
        if (closed) return;
        closed = true;
        closeReason = reason;
        SocketChannel open = channel;
        try {
            if (open != null) open.close();
        } catch (IOException ignored) {
            // Closing is best effort: the reader stops either way.
        }
    }

    /** UI thread. On null this returns only once the decoder no longer uses the old surface. */
    void setSurface(Surface surface) {
        surfaceReady = surface != null;
        video.setSurface(surface);
        sender.post(new Runnable() {
            public void run() { sendVideoFocus(surfaceReady); }
        });
    }

    /** UI thread. View coordinates are scaled to the video size. */
    void touch(MotionEvent event, int viewWidth, int viewHeight) {
        if (!secure || viewWidth == 0 || viewHeight == 0) return;
        int action = event.getActionMasked();
        if (action > MotionEvent.ACTION_POINTER_UP) return;
        Proto touch = new Proto();
        for (int i = 0; i < event.getPointerCount(); i++) {
            touch.put(1, new Proto()
                    .put(1, scale(event.getX(i), viewWidth, Video.WIDTH))
                    .put(2, scale(event.getY(i), viewHeight, Video.HEIGHT))
                    .put(3, event.getPointerId(i)));
        }
        touch.put(2, event.getActionIndex()).put(3, action);
        final Proto report = new Proto().put(1, event.getEventTime() * 1_000_000L).put(3, touch);
        sender.post(new Runnable() {
            public void run() { trySend(CH_INPUT, 0x8001, report); }
        });
    }

    private static int scale(float value, int from, int to) {
        return Math.max(0, Math.min(to - 1, (int) (value * to / from)));
    }

    // ---- Connection ----

    private void runConnection() {
        String reason;
        try {
            if (!isIncoming) dial();
            channel.socket().setTcpNoDelay(true);
            lastReceivedMs = SystemClock.elapsedRealtime();
            sender.postDelayed(silenceCheck, SILENCE_LIMIT_MS);
            listener.onStatus("Phone found. Starting Android Auto...");
            handshake();
            secure = true;
            sender.postDelayed(heartbeat, PING_INTERVAL_MS);
            while (!closed) readFrame();
            reason = closeReason;
        } catch (Exception e) {
            reason = closed ? closeReason : e.getMessage() == null ? e.toString() : e.getMessage();
        }
        secure = false;
        close(reason);
        senderThread.quit();
        video.release();
        listener.onClosed(reason, stats);
    }

    private void dial() throws IOException {
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        Network wifi = null;
        for (Network network : cm.getAllNetworks()) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) wifi = network;
        }
        if (wifi == null) throw new IOException("Not connected to the phone's hotspot");
        InetAddress phone = gateway(cm.getLinkProperties(wifi));
        if (phone == null) throw new IOException("The Wi-Fi network has no phone address");

        SocketChannel socket = SocketChannel.open();
        channel = socket;
        if (closed) socket.close();
        // Android may avoid a Wi-Fi network without internet, so tie the socket to it.
        wifi.bindSocket(socket.socket());
        try {
            socket.socket().connect(new InetSocketAddress(phone, PORT), CONNECT_TIMEOUT_MS);
        } catch (IOException e) {
            throw new IOException("Head unit server is not running on the phone (" + phone.getHostAddress() + ")", e);
        }
    }

    private static InetAddress gateway(LinkProperties link) {
        if (link == null) return null;
        for (RouteInfo route : link.getRoutes()) {
            InetAddress address = route.getGateway();
            if (route.isDefaultRoute() && address instanceof Inet4Address && !address.isAnyLocalAddress()) return address;
        }
        return null;
    }

    private final Runnable silenceCheck = new Runnable() {
        public void run() {
            long silence = SystemClock.elapsedRealtime() - lastReceivedMs;
            if (silence >= SILENCE_LIMIT_MS) close("Lost the phone (no data for " + silence / 1000 + " s)");
            else sender.postDelayed(this, SILENCE_LIMIT_MS - silence);
        }
    };

    private final Runnable heartbeat = new Runnable() {
        public void run() {
            trySend(CH_CONTROL, 11, new Proto().put(1, SystemClock.elapsedRealtimeNanos() / 1000));
            if (nightRequested) sendNight();
            sender.postDelayed(this, PING_INTERVAL_MS);
        }
    };

    private void handshake() throws Exception {
        writeRaw(new byte[] {0, FIRST | LAST, 0, 6, 0, 1, 0, 1, 0, 1}); // version request 1.1
        ByteBuffer reply = readPlainFrame(2);
        reply.getInt(); // the phone's version
        int status = reply.getShort();
        if (status != 0) throw new IOException("The phone rejected this protocol version (" + status + ")");

        engine = Tls.createEngine(context);
        engine.beginHandshake();
        ByteBuffer none = ByteBuffer.allocate(0);
        ByteBuffer out = ByteBuffer.allocateDirect(2 * TLS_RECORD);
        ByteBuffer app = ByteBuffer.allocateDirect(2 * TLS_RECORD);
        ByteBuffer received = ByteBuffer.allocateDirect(64 * 1024);
        received.limit(0);
        while (true) {
            HandshakeStatus state = engine.getHandshakeStatus();
            if (state == HandshakeStatus.NEED_WRAP) {
                out.clear();
                engine.wrap(none, out);
                out.flip();
                if (out.hasRemaining()) writeHandshake(out);
            } else if (state == HandshakeStatus.NEED_TASK) {
                for (Runnable task; (task = engine.getDelegatedTask()) != null; ) task.run();
            } else if (state == HandshakeStatus.NEED_UNWRAP) {
                SSLEngineResult.Status result = engine.unwrap(received, app).getStatus();
                if (result == SSLEngineResult.Status.CLOSED) throw new IOException("The phone closed the secure link");
                if (result == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                    ByteBuffer more = readPlainFrame(3);
                    received.compact();
                    received.put(more);
                    received.flip();
                }
            } else {
                break;
            }
        }
        stats.cipher = engine.getSession().getCipherSuite();
        writeRaw(new byte[] {0, FIRST | LAST, 0, 4, 0, 4, 8, 0}); // authentication complete, status 0
    }

    // ---- Receiving ----

    /** Blocks until at least count bytes are waiting in the input buffer. */
    private void need(int count) throws IOException {
        while (in.remaining() < count) {
            int start = in.position();
            int end = in.limit();
            if (in.capacity() - start < count || in.capacity() - end < 4096) {
                in.compact();
                end = in.position();
                start = 0;
            }
            in.limit(in.capacity());
            in.position(end);
            int n = channel.read(in);
            if (n < 0) throw new IOException("The phone ended the connection");
            in.limit(end + n);
            in.position(start);
            stats.bytesReceived += n;
            lastReceivedMs = SystemClock.elapsedRealtime();
        }
    }

    /** Reads one unencrypted handshake message and returns its body, valid until the next read. */
    private ByteBuffer readPlainFrame(int expectedType) throws IOException {
        need(4);
        int length = in.getShort(in.position() + 2) & 0xFFFF;
        need(4 + length);
        in.getInt();
        ByteBuffer body = in.duplicate();
        body.limit(in.position() + length);
        in.position(in.position() + length);
        int type = length < 2 ? -1 : body.getShort();
        if (type != expectedType) throw new IOException("Unexpected handshake message " + type);
        return body;
    }

    private void readFrame() throws IOException {
        need(4);
        int start = in.position();
        int channelId = in.get(start) & 0xFF;
        int flags = in.get(start + 1);
        int length = in.getShort(start + 2) & 0xFFFF;
        // The first piece of a split message also carries the total size.
        int header = (flags & (FIRST | LAST)) == FIRST ? 8 : 4;
        need(header + length);
        in.position(in.position() + header);
        int end = in.position() + length;

        ByteBuffer message = messages[channelId];
        if (message == null) message = messages[channelId] = ByteBuffer.allocateDirect(2 * TLS_RECORD);
        if ((flags & FIRST) != 0) message.clear();
        int limit = in.limit();
        in.limit(end);
        while (in.hasRemaining()) {
            if (message.remaining() < TLS_RECORD) message = messages[channelId] = grow(message);
            if ((flags & ENCRYPTED) == 0) {
                int n = Math.min(message.remaining(), in.remaining());
                in.limit(in.position() + n);
                message.put(in);
                in.limit(end);
                continue;
            }
            SSLEngineResult result = engine.unwrap(in, message);
            if (result.getStatus() == SSLEngineResult.Status.CLOSED) throw new IOException("The phone closed the secure link");
            if (result.bytesConsumed() == 0 && result.bytesProduced() == 0) throw new IOException("Broken data from the phone");
        }
        in.limit(limit);

        if ((flags & LAST) != 0) {
            message.flip();
            if (message.remaining() >= 2) dispatch(channelId, flags, message.getShort() & 0xFFFF, message);
            message.clear();
        }
    }

    private static ByteBuffer grow(ByteBuffer old) throws IOException {
        if (old.capacity() >= MAX_MESSAGE) throw new IOException("Message from the phone is too large");
        ByteBuffer bigger = ByteBuffer.allocateDirect(old.capacity() * 2);
        old.flip();
        bigger.put(old);
        return bigger;
    }

    private void dispatch(int ch, int flags, int type, ByteBuffer body) throws IOException {
        if (ch == CH_CONTROL || (flags & CONTROL) != 0) onControl(ch, type, body);
        else if (ch == CH_VIDEO || ch == CH_SYSTEM_AUDIO || ch == CH_MIC) onMedia(ch, type, body);
        else if (ch == CH_SENSOR && type == 0x8001) onSensorRequest((int) Proto.get(body, 1, 0));
        else if (ch == CH_INPUT && type == 0x8002) send(CH_INPUT, 0x8003, new Proto().put(1, 0));
    }

    private void onControl(int ch, int type, ByteBuffer body) throws IOException {
        switch (type) {
            case 5: // service discovery
                send(CH_CONTROL, 6, describeHeadUnit());
                break;
            case 7: // channel open
                send(ch, 8, new Proto().put(1, 0));
                break;
            case 11: // ping
                send(ch, 12, new Proto().put(1, Proto.get(body, 1, 0)));
                break;
            case 13: // navigation focus: always the phone's
                send(ch, 14, new Proto().put(1, 2));
                break;
            case 15: // goodbye
                send(ch, 16, new Proto());
                close("Android Auto ended the session");
                break;
            case 18: { // audio focus: always granted, or the phone keeps its audio silent
                int request = (int) Proto.get(body, 1, 0);
                int[] answers = {0, 1, 2, 2, 3}; // gain, transient, transient, loss
                if (request > 0 && request < answers.length) send(ch, 19, new Proto().put(1, answers[request]));
                break;
            }
            default: // battery, voice and other notices need no answer
        }
    }

    private void onMedia(int ch, int type, ByteBuffer body) throws IOException {
        switch (type) {
            case 0: // data, after an 8 byte timestamp
                if (ch == CH_VIDEO && body.remaining() > 8) {
                    body.position(body.position() + 8);
                    if (!video.decode(body)) restartVideo();
                }
                // Acknowledging only after decoding accepted the frame makes the phone wait for us.
                send(ch, 0x8004, new Proto().put(1, mediaSessions[ch]).put(2, 1));
                break;
            case 1: // codec configuration
                if (ch == CH_VIDEO) video.configure(body);
                break;
            case 0x8000: // setup: ready, window, first configuration
                send(ch, 0x8003, new Proto().put(1, 2).put(2, VIDEO_WINDOW).put(3, 0));
                if (ch == CH_VIDEO) {
                    videoConfigured = true;
                    if (surfaceReady) sendVideoFocus(true);
                }
                break;
            case 0x8001: // start
                mediaSessions[ch] = (int) Proto.get(body, 1, 0);
                if (ch == CH_VIDEO) listener.onVideoStarted();
                break;
            case 0x8005: // microphone request: only announced, never recorded
                send(ch, 0x8006, new Proto().put(1, -7).put(2, 0));
                break;
            case 0x8007: // video focus request
                if (Proto.get(body, 2, FOCUS_PROJECTED) == FOCUS_NATIVE) {
                    sendVideoFocus(false);
                    listener.onExitRequested();
                } else if (surfaceReady) {
                    sendVideoFocus(true);
                }
                break;
            default: // stop and options need no answer
        }
    }

    private void onSensorRequest(int sensor) throws IOException {
        send(CH_SENSOR, 0x8002, new Proto().put(1, 0));
        if (sensor == SENSOR_DRIVING_STATUS) {
            // The unit gives apps no speed or parking brake signal, so there is nothing real to report.
            send(CH_SENSOR, 0x8003, new Proto().put(SENSOR_DRIVING_STATUS, new Proto().put(1, 0)));
        } else if (sensor == SENSOR_NIGHT) {
            lastNight = -1;
            nightRequested = true;
            sendNight();
        }
    }

    /** Dark theme from 18:00 to 07:00: the unit gives apps no light sensor or headlight signal. */
    private void sendNight() {
        int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        int night = hour >= 18 || hour < 7 ? 1 : 0;
        if (night == lastNight) return;
        lastNight = night;
        trySend(CH_SENSOR, 0x8003, new Proto().put(SENSOR_NIGHT, new Proto().put(1, night)));
    }

    private void sendVideoFocus(boolean projected) {
        if (!videoConfigured) return;
        trySend(CH_VIDEO, 0x8008, new Proto().put(1, projected ? FOCUS_PROJECTED : FOCUS_NATIVE).put(2, 1));
    }

    /** Leaving and taking focus makes the phone restart the stream with a keyframe. */
    private void restartVideo() {
        sendVideoFocus(false);
        if (surfaceReady) sendVideoFocus(true);
    }

    /** The phone remembers the vehicle type for each id, so another type needs another id. */
    static String vehicleId(Context context) {
        return Settings.phoneMic(context) ? "auto-simple-1-moto" : "auto-simple-1";
    }

    private Proto describeHeadUnit() {
        boolean phoneMic = Settings.phoneMic(context);
        String id = vehicleId(context);
        Proto sensors = new Proto()
                .put(1, new Proto().put(1, SENSOR_DRIVING_STATUS))
                .put(1, new Proto().put(1, SENSOR_NIGHT));
        // 800x480, 30 fps, no margins, 160 dpi, H.264: the lightest picture Android Auto offers.
        Proto videoConfig = new Proto().put(1, 1).put(2, 2).put(3, 0).put(4, 0).put(5, 160).put(10, 3);
        Proto videoSink = new Proto().put(1, 3).put(4, videoConfig).put(5, 1);
        Proto touch = new Proto().put(2, new Proto().put(1, Video.WIDTH).put(2, Video.HEIGHT));
        Proto voice = new Proto().put(1, 16000).put(2, 16).put(3, 1);
        // Android Auto refuses a head unit without this sink. Music and guidance are not announced,
        // so the phone keeps playing them over Bluetooth at no cost to this app.
        Proto systemAudio = new Proto().put(1, 1).put(2, 2).put(3, voice);
        // Vehicle type 1 is a car, 3 a motorcycle. Only a motorcycle may come without a microphone, and
        // then the phone listens with its own.
        Proto info = new Proto().put(1, Handshake.NAME).put(2, Handshake.NAME).put(3, Handshake.YEAR).put(4, id)
                .put(5, Handshake.NAME).put(6, Handshake.NAME).put(7, "1").put(8, "1").put(9, phoneMic ? 3 : 1);
        Proto all = new Proto()
                .put(1, new Proto().put(1, CH_SENSOR).put(2, sensors))
                .put(1, new Proto().put(1, CH_VIDEO).put(3, videoSink))
                .put(1, new Proto().put(1, CH_INPUT).put(4, touch))
                .put(1, new Proto().put(1, CH_SYSTEM_AUDIO).put(3, systemAudio))
                .put(2, Handshake.NAME).put(3, Handshake.NAME).put(4, Handshake.YEAR).put(5, id)
                .put(6, 0) // left-hand drive
                .put(7, Handshake.NAME).put(8, Handshake.NAME).put(9, "1").put(10, "1")
                .put(11, 0)
                .put(14, "Auto Simple")
                .put(17, info);
        if (!phoneMic) all.put(1, new Proto().put(1, CH_MIC).put(5, new Proto().put(1, 1).put(2, voice)));
        return all;
    }

    // ---- Sending ----

    private void trySend(int ch, int type, Proto body) {
        try {
            send(ch, type, body);
        } catch (IOException e) {
            close("Could not send to the phone");
        }
    }

    private void send(int ch, int type, Proto body) throws IOException {
        if (!secure || closed) return;
        int flags = FIRST | LAST | ENCRYPTED | (ch != CH_CONTROL && type < 0x8000 ? CONTROL : 0);
        synchronized (writeLock) {
            plain.clear();
            plain.putShort((short) type);
            body.writeTo(plain);
            plain.flip();
            wire.clear();
            wire.position(4);
            while (plain.hasRemaining()) {
                if (engine.wrap(plain, wire).getStatus() != SSLEngineResult.Status.OK) {
                    throw new IOException("The secure link failed");
                }
            }
            flushFrame(ch, flags);
        }
    }

    private void writeHandshake(ByteBuffer tls) throws IOException {
        synchronized (writeLock) {
            wire.clear();
            wire.position(4);
            wire.putShort((short) 3);
            wire.put(tls);
            flushFrame(CH_CONTROL, FIRST | LAST);
        }
    }

    /** Fills in the header that was left open at the start of the wire buffer, then writes it all. */
    private void flushFrame(int ch, int flags) throws IOException {
        wire.put(0, (byte) ch);
        wire.put(1, (byte) flags);
        wire.putShort(2, (short) (wire.position() - 4));
        wire.flip();
        while (wire.hasRemaining()) channel.write(wire);
    }

    private void writeRaw(byte[] bytes) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) channel.write(buffer);
    }
}
