"""Plays the phone's side of Android Auto so the app can be tested without a phone.

Usage: python fake_phone.py CERT.pem KEY.pem VIDEO.h264 [seconds] [openssl cipher list]
Waits on port 5277 as the head unit server does. With DIAL=port in the environment it connects to that local
port instead, as a phone does after the Bluetooth talk (first: adb forward tcp:port tcp:5288).
CERT/KEY: any self-signed RSA pair. VIDEO: Annex B H.264, 800x480, one slice per picture.
Exits with an error if the head unit breaks the protocol.
"""
import os, re, socket, ssl, struct, sys, threading, time

CERT, KEY, VIDEO = sys.argv[1:4]
SECONDS = float(sys.argv[4]) if len(sys.argv) > 4 else 20
CIPHERS = sys.argv[5] if len(sys.argv) > 5 else None


def varint(n):
    out = b""
    while n > 127:
        out, n = out + bytes([n & 127 | 128]), n >> 7
    return out + bytes([n])


def pb(*fields):
    return b"".join(varint(f << 3 | 2) + varint(len(v)) + v if isinstance(v, bytes) else varint(f << 3) + varint(v)
                    for f, v in fields)


def parse(data):
    i, out = 0, {}
    def number():
        nonlocal i
        n = shift = 0
        while True:
            b = data[i]; i += 1
            n |= (b & 127) << shift; shift += 7
            if b < 128:
                return n
    while i < len(data):
        tag = number()
        if tag & 7 == 0:
            value = number()
        else:
            assert tag & 7 == 2, "bad wire type"
            size = number(); value = data[i:i + size]; i += size
            assert len(value) == size, "truncated field"
        out.setdefault(tag >> 3, []).append(value)
    return out


class Phone:
    def __init__(self, sock):
        self.sock, self.lock = sock, threading.Lock()
        self.acks = self.touches = self.pings = 0
        self.focus, self.window = [], 0
        self.changed = threading.Condition()

    def exact(self, n):
        data = b""
        while len(data) < n:
            part = self.sock.recv(n - len(data))
            if not part:
                raise EOFError("head unit disconnected")
            data += part
        return data

    def frame(self):
        ch, flags, size = struct.unpack(">BBH", self.exact(4))
        return ch, flags, self.exact(size)

    def handshake(self):
        assert self.frame() == (0, 3, bytes([0, 1, 0, 1, 0, 1])), "bad version request"
        self.sock.sendall(bytes([0, 3, 0, 8, 0, 2, 0, 1, 0, 7, 0, 0]))
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(CERT, KEY)
        ctx.maximum_version = ssl.TLSVersion.TLSv1_2
        if CIPHERS:
            ctx.set_ciphers(CIPHERS)
        self.rx, self.tx = ssl.MemoryBIO(), ssl.MemoryBIO()
        self.tls = ctx.wrap_bio(self.rx, self.tx, server_side=True)
        while True:
            try:
                self.tls.do_handshake()
                done = True
            except ssl.SSLWantReadError:
                done = False
            out = self.tx.read()
            if out:
                self.sock.sendall(struct.pack(">BBHH", 0, 3, len(out) + 2, 3) + out)
            if done:
                break
            _, _, body = self.frame()
            assert body[:2] == b"\0\3", "expected TLS handshake"
            self.rx.write(body[2:])
        assert self.frame() == (0, 3, bytes([0, 4, 8, 0])), "bad auth complete"
        print("handshake ok", self.tls.cipher()[0], flush=True)

    def send(self, ch, kind, body, control=False, piece=16000):
        data = struct.pack(">H", kind) + body
        pieces = [data[i:i + piece] for i in range(0, len(data), piece)]
        for i, part in enumerate(pieces):
            flags = 8 | (4 if control else 0) | (i == 0) | (2 if i == len(pieces) - 1 else 0)
            with self.lock:
                self.tls.write(part)
                wire = self.tx.read()
                total = struct.pack(">I", len(data)) if flags & 3 == 1 else b""
                self.sock.sendall(struct.pack(">BBH", ch, flags, len(wire)) + total + wire)
            # Another channel's message between two video pieces, as a real phone may do.
            if ch == 2 and i == 0 and len(pieces) > 1:
                self.send(0, 11, pb((1, 77)))

    def receive(self):
        ch, flags, body = self.frame()
        assert flags & 11 == 11, "expected a whole encrypted message"
        with self.lock:
            self.rx.write(body)
            data = b""
            while True:
                try:
                    data += self.tls.read(65536)
                except ssl.SSLWantReadError:
                    break
        return ch, flags, struct.unpack(">H", data[:2])[0], parse(data[2:])

    def expect(self, ch, kind):
        while True:
            got = self.receive()
            if got[0] == ch and got[2] == kind:
                return got[3]
            self.other(*got)

    def other(self, ch, flags, kind, body):
        with self.changed:
            if (ch, kind) == (2, 0x8004):
                assert body[1] == [42], "ack for the wrong session"
                self.acks += body[2][0]
            elif (ch, kind) == (2, 0x8008):
                self.focus.append(body[1][0])
            elif (ch, kind) == (0, 11):
                self.pings += 1
                self.send(0, 12, pb((1, body[1][0])))
            elif (ch, kind) == (3, 0x8001):
                self.touches += 1
                touch = parse(body[3][0])
                print("touch action", touch[3][0], [tuple(parse(p)[k][0] for k in (1, 2, 3)) for p in touch[1]], flush=True)
            elif not (ch, kind) in ((0, 12), (1, 0x8003)):
                print("other message", ch, hex(kind), body, flush=True)
            self.changed.notify_all()

    def setup(self):
        self.send(0, 5, pb((4, b"Fake"), (5, b"Phone")))
        reply = self.expect(0, 6)
        services = {parse(s)[1][0]: parse(s) for s in reply[1]}
        print("services", sorted(services), flush=True)
        for field in range(2, 12):
            assert field in reply, "missing required field %d" % field
        for ch in services:
            self.send(ch, 7, pb((1, 0), (2, ch)), control=True)
            assert self.expect(ch, 8) == {1: [0]}, "channel refused"
        for sensor in services[1][2][0], :
            for s in parse(sensor)[1]:
                self.send(1, 0x8001, pb((1, parse(s)[1][0]), (2, 0)))
                assert self.expect(1, 0x8002) == {1: [0]}
        self.send(2, 0x8000, pb((1, 3)))
        config = self.expect(2, 0x8003)
        assert config[1] == [2], "video sink not ready"
        self.window = config[2][0]

    def stream(self):
        nals = [n for n in re.split(b"\0\0\0?\1", open(VIDEO, "rb").read()) if n]
        csd = b"".join(b"\0\0\0\1" + n for n in nals if n[0] & 31 in (7, 8))
        frames = [b"\0\0\0\1" + n for n in nals if n[0] & 31 in (1, 5)]
        end = time.time() + SECONDS
        sent = index = starts = 0
        longest = 0
        projected = 0
        while time.time() < end:
            with self.changed:
                self.changed.wait_for(lambda: self.focus and self.focus[-1] == 1, timeout=max(0, end - time.time()))
                if not self.focus or self.focus[-1] != 1:
                    break
                restart, projected = projected != len(self.focus), len(self.focus)
            if restart:
                index, starts = 0, starts + 1
                self.send(2, 0x8001, pb((1, 42), (2, 0)))
            if index % len(frames) == 0:
                self.send(2, 1, csd)
            began = time.time()
            with self.changed:
                assert self.changed.wait_for(lambda: sent - self.acks < self.window, 10), "no acknowledgement for 10 s"
            longest = max(longest, time.time() - began)
            # A small piece size forces fragmentation even on small pictures.
            self.send(2, 0, struct.pack(">Q", int(time.time() * 1e6)) + frames[index % len(frames)], piece=1500)
            sent, index = sent + 1, index + 1
            time.sleep(max(0, 1 / 30 - (time.time() - began)))
        with self.changed:
            self.changed.wait_for(lambda: self.acks == sent, 3)
        print("sent %d acked %d starts %d touches %d pings %d longest ack wait %.0f ms focus %s" % (
            sent, self.acks, starts, self.touches, self.pings, longest * 1000, self.focus), flush=True)
        assert sent and self.acks == sent, "frames not acknowledged"

    def run(self):
        self.handshake()
        self.setup()
        failed = []

        def pump():
            try:
                while True:
                    self.other(*self.receive())
            except (EOFError, OSError):
                pass
            except AssertionError as e:
                failed.append(e)

        thread = threading.Thread(target=pump, daemon=True)
        thread.start()
        self.stream()
        self.send(0, 15, pb((1, 1)))
        thread.join(3)
        assert not failed, failed
        print("PASS", flush=True)


if __name__ == "__main__":
    if os.environ.get("DIAL"):
        client = socket.create_connection(("127.0.0.1", int(os.environ["DIAL"])))
    else:
        server = socket.create_server(("127.0.0.1", 5277))
        client, _ = server.accept()
        server.close()
    Phone(client).run()
