package io.github.autosimple;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;

/**
 * The talk over Bluetooth that sends the phone to our Wi-Fi network. Knows nothing about Bluetooth
 * itself, so tools/HandshakeCheck.java can test it on a computer.
 *
 * Every message is a 2 byte length, a 2 byte type and a protobuf body.
 */
final class Handshake {
    /** Where the phone should connect. */
    static final class Access {
        String ssid, key, bssid, ip;
        int port;
    }

    interface Owner {
        /** Prepares the network. May take many seconds. */
        Access openNetwork() throws IOException;
        void onStatus(String status);
    }

    /** How we introduce ourselves, here and in the session. */
    static final String NAME = "AutoSimple", YEAR = "2026";

    private static final int START_REQUEST = 1, INFO_REQUEST = 2, INFO_RESPONSE = 3, VERSION_REQUEST = 4,
            VERSION_RESPONSE = 5, CONNECT_STATUS = 6, START_RESPONSE = 7, PING = 8, PONG = 9;
    private static final int VERSION_WAIT_MS = 3000;
    /** How long the phone may take to join the network and connect. */
    private static final int JOIN_LIMIT_MS = 45_000;

    private final DataInputStream in;
    private final OutputStream out;
    private final Closeable link;
    private final Owner owner;
    private final String vehicleId;

    // Guarded by this.
    private Access access;
    private boolean versionAnswered;
    private boolean infoWanted;
    private boolean startSent;
    private boolean finished;
    private String failure;

    Handshake(InputStream in, OutputStream out, Closeable link, Owner owner, String vehicleId) {
        this.in = new DataInputStream(in);
        this.out = out;
        this.link = link;
        this.owner = owner;
        this.vehicleId = vehicleId;
    }

    /**
     * Blocks until the link closes. The link stays open during projection too: the phone pings over
     * it, and calls again by itself after it closes.
     *
     * @return why it ended
     */
    String run() {
        try {
            Proto car = new Proto().put(1, NAME).put(2, NAME).put(3, YEAR).put(4, vehicleId)
                    .put(5, NAME).put(6, NAME).put(7, "1").put(8, "1");
            // Protocol 4.2, both Wi-Fi bands.
            send(VERSION_REQUEST, new Proto().put(1, 4).put(2, 2).put(3, 2).put(5, car));
            new Thread(new Runnable() {
                public void run() { invite(); }
            }, "aa-invite").start();
            while (true) {
                int length = in.readUnsignedShort();
                int type = in.readUnsignedShort();
                byte[] body = new byte[length];
                in.readFully(body);
                onMessage(type, body);
            }
        } catch (IOException e) {
            synchronized (this) {
                String reason = failure != null ? failure : finished ? "ended" : "the phone hung up";
                finished = true;
                notifyAll();
                return reason;
            }
        } finally {
            closeLink();
        }
    }

    /** The phone reached us over Wi-Fi. */
    synchronized void connected() {
        finished = true;
        notifyAll();
    }

    /** Runs beside the reader, because the phone's pings need answers while the network starts. */
    private void invite() {
        try {
            Access ready = owner.openNetwork();
            synchronized (this) {
                long end = System.nanoTime() + VERSION_WAIT_MS * 1_000_000L;
                while (!versionAnswered && !finished && waitUntil(end)) { /* the phone may never answer */ }
                if (finished) return;
                access = ready;
                startSent = true;
                send(START_REQUEST, new Proto().put(1, ready.ip).put(2, ready.port).put(3, 0));
                if (infoWanted) sendAccess();
                end = System.nanoTime() + JOIN_LIMIT_MS * 1_000_000L;
                while (!finished && waitUntil(end)) { /* until connected() or the link closes */ }
                if (!finished) throw new IOException("the phone did not connect over Wi-Fi");
            }
        } catch (IOException | RuntimeException e) { // vendor Wi-Fi code may throw anything
            fail(e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    /** Call while synchronized. False once the time has passed. */
    private boolean waitUntil(long end) throws IOException {
        long left = (end - System.nanoTime()) / 1_000_000;
        if (left <= 0) return false;
        try {
            wait(left);
        } catch (InterruptedException e) {
            throw new IOException("interrupted");
        }
        return true;
    }

    private void onMessage(int type, byte[] body) throws IOException {
        switch (type) {
            case VERSION_RESPONSE: {
                long status = Proto.get(ByteBuffer.wrap(body), 4, 0);
                if (status != 0) owner.onStatus("the phone answered with code " + (int) status + ", trying anyway");
                synchronized (this) {
                    versionAnswered = true;
                    notifyAll();
                }
                break;
            }
            case INFO_REQUEST:
                synchronized (this) {
                    infoWanted = true;
                    if (startSent && !finished) sendAccess();
                }
                break;
            case START_RESPONSE:
                check(body, 3, "the phone refused our address");
                break;
            case CONNECT_STATUS:
                check(body, 1, "the phone could not join our Wi-Fi");
                owner.onStatus("the phone joined, waiting for Android Auto");
                break;
            case PING:
                send(PONG, body, body.length);
                break;
            default: // nothing else needs an answer
        }
    }

    private void check(byte[] body, int field, String problem) throws IOException {
        long status = Proto.get(ByteBuffer.wrap(body), field, 0);
        if (status == 0) return;
        fail(problem + " (code " + (int) status + ")");
        throw new IOException();
    }

    private void sendAccess() throws IOException {
        owner.onStatus("sending the phone to our Wi-Fi " + access.ssid);
        // All five fields always: the phone may refuse the message otherwise. 8: WPA2, 1: may change.
        send(INFO_RESPONSE, new Proto().put(1, access.ssid).put(2, access.key).put(3, access.bssid).put(4, 8).put(5, 1));
    }

    private void fail(String reason) {
        synchronized (this) {
            if (finished) return;
            finished = true;
            failure = reason;
            notifyAll();
        }
        closeLink();
    }

    private void closeLink() {
        try {
            link.close();
        } catch (IOException ignored) {
            // Already gone.
        }
    }

    private void send(int type, Proto body) throws IOException {
        ByteBuffer bytes = ByteBuffer.allocate(body.size());
        body.writeTo(bytes);
        send(type, bytes.array(), body.size());
    }

    private void send(int type, byte[] body, int length) throws IOException {
        ByteBuffer message = ByteBuffer.allocate(4 + length);
        message.putShort((short) length).putShort((short) type).put(body, 0, length);
        synchronized (out) {
            out.write(message.array());
            out.flush();
        }
    }
}
