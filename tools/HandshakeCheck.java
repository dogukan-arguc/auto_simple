package io.github.autosimple;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;

/**
 * Plays the phone's side of the Bluetooth talk over a local socket. From the repo root, with JDK 17:
 * javac -d build/check app/src/main/java/io/github/autosimple/{Proto,Handshake}.java tools/HandshakeCheck.java
 * java -cp build/check io.github.autosimple.HandshakeCheck
 */
final class HandshakeCheck {
    static DataInputStream in;
    static DataOutputStream out;
    static Handshake talk;
    static Socket phone;
    static Thread unit;
    static volatile String end;

    static void open(final long networkMs, final boolean works) throws Exception {
        ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        phone = new Socket(server.getInetAddress(), server.getLocalPort());
        final Socket link = server.accept();
        server.close();
        phone.setSoTimeout(6000);
        in = new DataInputStream(phone.getInputStream());
        out = new DataOutputStream(phone.getOutputStream());
        talk = new Handshake(link.getInputStream(), link.getOutputStream(), link, new Handshake.Owner() {
            public Handshake.Access openNetwork() throws IOException {
                try { Thread.sleep(networkMs); } catch (InterruptedException e) { throw new IOException(e); }
                if (!works) throw new IOException("no network");
                Handshake.Access a = new Handshake.Access();
                a.ssid = "DIRECT-ab"; a.key = "secret12"; a.bssid = "02:00:00:00:00:01"; a.ip = "192.168.49.1"; a.port = 5288;
                return a;
            }
            public void onStatus(String status) { System.out.println("  status: " + status); }
        }, "id");
        end = null;
        unit = new Thread(() -> end = talk.run());
        unit.start();
    }

    static void send(int type, Proto body) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(body.size());
        body.writeTo(b);
        out.writeShort(b.capacity()); out.writeShort(type); out.write(b.array());
    }

    static ByteBuffer expect(int type) throws IOException {
        int length = in.readUnsignedShort(), got = in.readUnsignedShort();
        byte[] body = new byte[length];
        in.readFully(body);
        check(got == type, "expected message " + type + ", got " + got);
        return ByteBuffer.wrap(body);
    }

    static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }

    static void ends(String reason) throws Exception {
        unit.join(5000);
        check(reason.equals(end), "ended with: " + end);
    }

    public static void main(String[] args) throws Exception {
        System.out.println("normal, with a ping while the network starts");
        open(500, true);
        ByteBuffer version = expect(4);
        check(Proto.get(version, 1, 0) == 4 && Proto.get(version, 2, 0) == 2 && Proto.get(version, 3, 0) == 2, "version");
        send(5, new Proto().put(1, 4).put(2, 1).put(4, 0));
        send(8, new Proto().put(1, 123));
        check(Proto.get(expect(9), 1, 0) == 123, "ping echo");
        check(Proto.get(expect(1), 2, 0) == 5288, "port");
        send(7, new Proto().put(3, 0));
        send(2, new Proto());
        ByteBuffer info = expect(3);
        check(Proto.get(info, 4, 0) == 8 && Proto.get(info, 5, 0) == 1, "security");
        check(new String(info.array(), "UTF-8").contains("DIRECT-ab"), "name");
        send(6, new Proto().put(1, 0));
        talk.connected();
        send(8, new Proto().put(1, 7));
        check(Proto.get(expect(9), 1, 0) == 7, "ping during projection");
        send(2, new Proto()); // must be ignored now
        send(8, new Proto().put(1, 8));
        expect(9);
        phone.close();
        ends("ended");

        System.out.println("phone asks early and never answers the version");
        open(0, true);
        expect(4);
        send(2, new Proto());
        expect(1);
        expect(3);
        send(6, new Proto().put(1, -5));
        ends("the phone could not join our Wi-Fi (code -5)");

        System.out.println("network fails");
        open(100, false);
        expect(4);
        ends("no network");

        System.out.println("phone hangs up");
        open(100, true);
        expect(4);
        phone.close();
        ends("the phone hung up");
        System.out.println("PASS");
    }
}
