#!/usr/bin/env python3
"""Faux téléphone PACAM, pour essayer le plugin sans appareil.

  python3 tests/faux_telephone.py [--codec hevc] [--size 1280x720] [--rotation 90] [--approve 3]
  --adb      simule aussi adb sur le port 5037
  --usbmux P simule aussi le service Apple sur le port P
"""
import argparse, json, math, socket, struct, subprocess, sys, threading, time

ap = argparse.ArgumentParser()
ap.add_argument("--port", type=int, default=5757)
ap.add_argument("--codec", default="h264")
ap.add_argument("--size", default="1280x720")
ap.add_argument("--fps", type=int, default=30)
ap.add_argument("--rotation", type=int, default=0)
ap.add_argument("--approve", type=float, default=0)
ap.add_argument("--state", default="ok")
ap.add_argument("--adb", action="store_true")
ap.add_argument("--usbmux", type=int, default=0)
ap.add_argument("--drop-after", type=float, default=0, help="coupe la liaison après N secondes")
a = ap.parse_args()
W, H = map(int, a.size.split("x"))


def log(*x):
    print(*x, flush=True)


def encode():
    enc = {"h264": ["-c:v", "libx264", "-x264-params", f"aud=1:keyint={a.fps*2}:bframes=0:scenecut=0"],
           "hevc": ["-c:v", "libx265", "-x265-params", f"aud=1:keyint={a.fps*2}:bframes=0:scenecut=0:repeat-headers=1:log-level=error"]}[a.codec]
    out = subprocess.run(["ffmpeg", "-loglevel", "error", "-f", "lavfi", "-i",
                          f"testsrc2=size={W}x{H}:rate={a.fps}", "-t", "4", "-pix_fmt", "yuv420p", *enc,
                          "-preset", "ultrafast", "-f", a.codec, "-"], capture_output=True, check=True).stdout
    aud = b"\x00\x00\x00\x01\x09" if a.codec == "h264" else b"\x00\x00\x00\x01\x46\x01"
    return [aud + p for p in out.split(aud)[1:]]


AUS = encode()
log(f"{len(AUS)} images prêtes")


def pkt(t, body=b"", pts=0, flags=0):
    return b"PC" + bytes([t, flags]) + struct.pack(">IQ", len(body), pts) + body


def rx(c, n):
    b = b""
    while len(b) < n:
        d = c.recv(n - len(b))
        if not d:
            raise ConnectionError
        b += d
    return b


def client(c):
    lock = threading.Lock()
    alive = [True]
    ready = threading.Event()

    def send(*x, **k):
        with lock:
            c.sendall(pkt(*x, **k))

    def reader():
        try:
            while True:
                h = rx(c, 16)
                n = struct.unpack(">I", h[4:8])[0]
                b = rx(c, n)
                if h[2] == 19:
                    send(6)
                else:
                    log("reçu", h[2], b.decode())
                if h[2] == 16:
                    ready.set()
        except Exception:
            alive[0] = False
            ready.set()
            log("client parti")

    threading.Thread(target=reader, daemon=True).start()
    ready.wait()
    hello = lambda s: json.dumps(dict(app="PACAM", proto=1, name="Faux téléphone", platform="test", state=s)).encode()
    try:
        if a.approve:
            send(1, hello("waiting"))
            time.sleep(a.approve)
        send(1, hello(a.state))
        if a.state != "ok":
            return
        send(2, json.dumps(dict(codec=a.codec, width=W, height=H, fps=a.fps, rotation=a.rotation,
                                audioRate=48000, audioChannels=1)).encode())
        t0 = time.monotonic()
        base = 5_000_000
        i = 0
        step = 48000 // a.fps
        while alive[0]:
            pts = base + i * 1_000_000 // a.fps
            send(3, AUS[i % len(AUS)], pts=pts, flags=1 if i % (a.fps * 2) == 0 else 0)
            s = b"".join(struct.pack("<h", int(8000 * math.sin(2 * math.pi * 440 * (i * step + k) / 48000))) for k in range(step))
            send(4, s, pts=pts)
            i += 1
            if a.drop_after and time.monotonic() - t0 > a.drop_after:
                log("coupure volontaire")
                c.shutdown(2)
                return
            time.sleep(max(0, t0 + i / a.fps - time.monotonic()))
    except OSError:
        pass
    finally:
        c.close()


def serve(port, fn, host="0.0.0.0"):
    s = socket.socket()
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    s.bind((host, port))
    s.listen(5)

    def loop():
        while True:
            c, addr = s.accept()
            threading.Thread(target=fn, args=(c,), daemon=True).start()
    threading.Thread(target=loop, daemon=True).start()


def adb(c):
    try:
        while True:
            q = rx(c, int(rx(c, 4), 16)).decode()
            log("adb", q)
            if q == "host:devices-l":
                b = b"ABC123                 device product:x model:Pixel_Test device:x transport_id:1\n"
                c.sendall(b"OKAY%04x" % len(b) + b)
                return c.close()
            c.sendall(b"OKAY")
            if q == f"tcp:{a.port}":
                return client(c)
    except (ConnectionError, ValueError):
        pass


def mux(c):
    try:
        while True:
            n, v, t, tag = struct.unpack("<4I", rx(c, 16))
            x = rx(c, n - 16).decode()

            def rep(xml):
                xml = ('<?xml version="1.0"?>\n<plist version="1.0">\n<dict>' + xml + "</dict>\n</plist>").encode()
                c.sendall(struct.pack("<4I", len(xml) + 16, 1, 8, tag) + xml)
            if "ListDevices" in x:
                d = lambda i, k: (f"<dict>\n<key>DeviceID</key>\n<integer>{i}</integer>\n<key>MessageType</key><string>Attached</string>"
                                  f"<key>Properties</key>\n<dict>\n<key>ConnectionType</key>\n<string>{k}</string>\n"
                                  f"<key>DeviceID</key>\n<integer>{i}</integer>\n<key>SerialNumber</key>\n<string>00008020-XR</string></dict></dict>")
                rep("<key>DeviceList</key><array>" + d(3, "Network") + d(7, "USB") + "</array>")
            else:
                ok = "<integer>7</integer>" in x and f"<integer>{socket.htons(a.port)}</integer>" in x
                log("usbmux connexion", ok)
                rep(f"<key>MessageType</key><string>Result</string><key>Number</key><integer>{0 if ok else 3}</integer>")
                if ok:
                    return client(c)
    except ConnectionError:
        pass


serve(a.port, client)
if a.adb:
    serve(5037, adb, "127.0.0.1")
if a.usbmux:
    serve(a.usbmux, mux, "127.0.0.1")
while True:
    time.sleep(1)
