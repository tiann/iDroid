#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Lightweight interactive web viewer for ikernel's panel link (port 27042)."""

import argparse
import contextlib
import io
import json
import math
import os
import select
import socket
import struct
import threading
import time
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse

from PIL import Image

FRAME, POWER, TOUCH, KEY = 0x42464449, 0x57504449, 0x43544449, 0x594B4449

HTML_PAGE = """<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<title>iDroid (Docker)</title>
<style>
  * { box-sizing: border-box; user-select: none; -webkit-user-select: none; }
  body {
    margin: 0; background: #111; color: #eee; font-family: system-ui, -apple-system, sans-serif;
    display: flex; flex-direction: column; align-items: center; justify-content: center;
    min-height: 100vh; gap: 12px;
  }
  #stage {
    position: relative; background: #000; border-radius: 28px; overflow: hidden;
    box-shadow: 0 20px 60px rgba(0,0,0,0.7), 0 0 0 2px #333;
    max-height: 86vh; display: flex; align-items: center; justify-content: center;
  }
  #screen {
    display: block; max-height: 86vh; max-width: 92vw; width: auto; height: auto;
    touch-action: none; cursor: pointer;
  }
  #status {
    position: absolute; inset: 0; display: flex; align-items: center; justify-content: center;
    background: rgba(0,0,0,0.75); font-size: 15px; padding: 24px; text-align: center;
  }
  .bar { display: flex; gap: 8px; flex-wrap: wrap; justify-content: center; }
  button {
    background: #222; color: #eee; border: 1px solid #444; border-radius: 8px;
    padding: 8px 14px; font-size: 13px; cursor: pointer;
  }
  button:hover { background: #333; }
  .meta { font-size: 12px; color: #888; }
</style>
</head>
<body>
  <div id="stage">
    <img id="screen" alt="iOS screen" draggable="false">
    <div id="status">Booting iOS... waiting for backboardd framebuffer</div>
  </div>
  <div class="bar">
    <button onclick="homeSwipe()">Home Swipe</button>
    <button onclick="sendKey('power')">Wake / Power</button>
    <button onclick="sendKey('volup')">Vol +</button>
    <button onclick="sendKey('voldown')">Vol -</button>
    <button onclick="controlCenter()">Control Center</button>
  </div>
  <div class="meta" id="meta">Connecting...</div>
<script>
const img = document.getElementById('screen');
const statusEl = document.getElementById('status');
const metaEl = document.getElementById('meta');

let down = false;
const sendQueue = [];
let flushing = false;

function coords(e) {
  const r = img.getBoundingClientRect();
  return [
    Math.min(1, Math.max(0, (e.clientX - r.left) / r.width)),
    Math.min(1, Math.max(0, (e.clientY - r.top) / r.height)),
  ];
}

async function flushQueue() {
  if (flushing) return;
  flushing = true;
  try {
    while (sendQueue.length > 0) {
      const item = sendQueue.shift();
      try {
        await fetch(item.path, {
          method: 'POST',
          headers: {'Content-Type': 'application/json'},
          body: JSON.stringify(item.body),
        });
      } catch (_) {}
    }
  } finally {
    flushing = false;
  }
}

function post(path, body) {
  // Coalesce consecutive move events already queued while keeping down/up/cancel strictly ordered.
  if (
    path === '/api/touch' &&
    body.phase === 1 &&
    sendQueue.length > 0 &&
    sendQueue[sendQueue.length - 1].path === '/api/touch' &&
    sendQueue[sendQueue.length - 1].body.phase === 1
  ) {
    sendQueue[sendQueue.length - 1].body = body;
  } else {
    sendQueue.push({path, body});
  }
  flushQueue();
}

img.addEventListener('pointerdown', (e) => {
  e.preventDefault();
  img.setPointerCapture(e.pointerId);
  down = true;
  const [x, y] = coords(e);
  post('/api/touch', {phase: 0, x, y});
});
img.addEventListener('pointermove', (e) => {
  if (!down) return;
  const [x, y] = coords(e);
  post('/api/touch', {phase: 1, x, y});
});
function endPointer(e, phase) {
  if (!down) return;
  down = false;
  const [x, y] = coords(e);
  post('/api/touch', {phase, x, y});
}
img.addEventListener('pointerup', (e) => endPointer(e, 2));
img.addEventListener('pointercancel', (e) => endPointer(e, 3));

function sendKey(name) { post('/api/key', {name}); }
function homeSwipe() { post('/api/swipe', {x0: 0.5, y0: 0.995, x1: 0.5, y1: 0.4, duration: 0.25}); }
function controlCenter() { post('/api/swipe', {x0: 0.85, y0: 0.0, x1: 0.85, y1: 0.45, duration: 0.25}); }

async function pollStatus() {
  try {
    const r = await fetch('/api/status');
    const s = await r.json();
    if (s.connected && s.frames > 0) {
      statusEl.style.display = 'none';
      metaEl.textContent = `Connected | ${s.width}x${s.height} | frame #${s.frames} | panel ${s.power ? 'on' : 'off'}`;
    } else {
      statusEl.style.display = 'flex';
      statusEl.textContent = s.connected
        ? 'Connected to panel link; waiting for first iOS frame...'
        : 'Booting iOS... waiting for backboardd panel link (port 27042)';
      metaEl.textContent = s.connected ? 'Waiting for first frame...' : 'Waiting for backboardd...';
    }
  } catch (e) {
    // The stream does not start again by itself: a page opened anew has one.
    statusEl.style.display = 'flex';
    statusEl.textContent = 'The viewer does not answer. Reload this page once it runs again.';
    metaEl.textContent = 'Not connected';
  }
}

// A hidden tab takes no pictures and asks for no status: the server then encodes nothing and,
// after a while, closes the panel link, so the guest's screen costs nothing while no one looks.
let shown = 0;  // counts the times the tab was shown or hidden: a poll of an earlier time ends
async function poll(time) {
  while (time === shown) {
    await pollStatus();
    await new Promise((done) => setTimeout(done, 1000));
  }
}
function follow() {
  shown++;
  if (document.hidden) {
    img.removeAttribute('src');
  } else {
    img.src = '/stream.mjpg?' + Date.now();
    poll(shown);
  }
}
document.addEventListener('visibilitychange', follow);
follow();
</script>
</body>
</html>
"""

KEY_CODES = {
    "power": (0x0C, 0x30),
    "volup": (0x0C, 0xE9),
    "voldown": (0x0C, 0xEA),
    "home": (0x0C, 0x40),
}


STALL = 30.0  # seconds the panel link may pause within a record


def recv_exact(sock: socket.socket, n: int) -> bytes:
    buf = bytearray(n)
    recv_into(sock, memoryview(buf))
    return bytes(buf)


def recv_into(sock: socket.socket, view: memoryview) -> None:
    """Fills `view` from the socket: no copy beyond the kernel's own."""
    got = 0
    n = len(view)
    while got < n:
        r = sock.recv_into(view[got:], min(1 << 20, n - got))
        if r == 0:
            raise EOFError("panel link closed")
        got += r


def recv_into_first(sock: socket.socket, buf: bytearray) -> None:
    """Reads a 16-byte header. A timeout before its first byte is passed on (the caller's chance
    to look at the clock); once it has begun, the rest is waited for."""
    view = memoryview(buf)
    r = sock.recv_into(view)
    if r == 0:
        raise EOFError("panel link closed")
    if r < len(buf):
        sock.settimeout(STALL)
        try:
            recv_into(sock, view[r:])
        except socket.timeout as e:  # part of a header is lost: only a new link is in step again
            raise EOFError("panel link stalled within a header") from e


def peer_closed(sock: socket.socket) -> bool:
    """Whether the other end of an HTTP connection has gone (nothing more is read from it)."""
    try:
        if not select.select([sock], [], [], 0)[0]:
            return False
        return sock.recv(1, socket.MSG_PEEK) == b""
    except (OSError, ValueError):
        return True


def env_int(name: str, default: int, lo: int, hi: int) -> int:
    try:
        return max(lo, min(hi, int(os.environ.get(name, default))))
    except ValueError:
        return default


class PanelBridge:
    """The panel link's client. Three things keep its cost down on a host whose CPU is also the
    guest's GPU:

    - a frame is turned into a JPEG only when a viewer takes it (no viewer: no scaling, no
      encoding), and at most IDROID_WEB_FPS times a second for each stream;
    - with no request for IDROID_WEB_IDLE seconds the link is closed, so ikernel stops reading
      the picture out and sending it (4 bytes a pixel for every changed frame); the next
      request opens it again;
    - the picture is received into one of two buffers, and copied only to be encoded.
    """

    def __init__(self, host: str, port: int):
        self.host = host
        self.port = port
        self.max_fps = env_int("IDROID_WEB_FPS", 30, 1, 60)
        self.idle_after = env_int("IDROID_WEB_IDLE", 15, 0, 86400)  # 0: never close the link
        self.lock = threading.Lock()
        self.cond = threading.Condition(self.lock)
        self.sock: socket.socket | None = None
        self.send_lock = threading.Lock()
        self.input_lock = threading.Lock()
        self.encode_lock = threading.Lock()
        self.connected = False
        self.power = True
        self.width = 0
        self.height = 0
        self.frames = 0
        self.encoded = 0  # JPEGs made (for /api/status: how many frames a viewer took)
        self.raw: bytearray | None = None  # the newest frame, RGBA (under lock)
        self.raw_seq = 0
        self.jpeg: bytes | None = None  # the JPEG of frame jpeg_seq (under lock)
        self.jpeg_seq = -1
        self.last_use = time.monotonic()
        self.streams = 0
        self.users = 0  # streams and control requests under way: the link stays open for them

    def start(self) -> None:
        t = threading.Thread(target=self._loop, daemon=True)
        t.start()

    def touch_use(self) -> None:
        """A request came: the link is wanted (and opened again if it was closed)."""
        with self.cond:
            self.last_use = time.monotonic()
            self.cond.notify_all()

    @contextlib.contextmanager
    def in_use(self, stream: bool = False):
        """Keeps the link wanted for as long as a stream or a gesture takes; the idle time
        starts when it ends."""
        with self.cond:
            self.users += 1
            self.streams += stream
            self.cond.notify_all()
        try:
            yield
        finally:
            with self.cond:
                self.users -= 1
                self.streams -= stream
                self.last_use = time.monotonic()

    def _wanted(self) -> bool:
        return (
            self.idle_after == 0
            or self.users > 0
            or time.monotonic() - self.last_use < self.idle_after
        )

    def wait_connected(self, timeout: float = 3.0) -> bool:
        """For an input that arrives while the link is closed: wait for it to open."""
        end = time.monotonic() + timeout
        with self.cond:
            while not self.connected:
                left = end - time.monotonic()
                if left <= 0:
                    return False
                self.cond.wait(timeout=left)
        return True

    def _loop(self) -> None:
        spare: bytearray | None = None
        while True:
            with self.cond:
                while not self._wanted():
                    self.cond.wait()
            s = None
            try:
                s = socket.create_connection((self.host, self.port), timeout=5.0)
                s.settimeout(1.0)
                with self.cond:
                    self.sock = s
                    self.connected = True
                    self.cond.notify_all()
                hdr = bytearray(16)
                while True:
                    try:
                        s.settimeout(1.0)
                        recv_into_first(s, hdr)
                    except socket.timeout:
                        with self.lock:
                            if not self._wanted():
                                raise EOFError("idle: closing the panel link")
                        continue
                    s.settimeout(STALL)
                    magic, a, b, c = struct.unpack("<4I", hdr)
                    if magic == FRAME:
                        n = a * b * 4
                        if spare is None or len(spare) != n:
                            spare = bytearray(n)
                        recv_into(s, memoryview(spare))
                        with self.cond:
                            # Swap buffers: the frame just read becomes the newest, and the one
                            # it replaces is read into next (an encoder copies what it takes).
                            spare, self.raw = self.raw, spare
                            self.width = a
                            self.height = b
                            self.frames += 1
                            self.raw_seq = self.frames
                            idle = not self._wanted()
                            self.cond.notify_all()
                        if idle:
                            raise EOFError("idle: closing the panel link")
                    elif magic == POWER:
                        with self.lock:
                            self.power = bool(a)
            except Exception:
                with self.cond:
                    self.connected = False
                    self.sock = None
                    # The picture held is no longer the screen's: the next client of the link
                    # is sent the picture as it is then, and a viewer waits for that one.
                    spare = None
                    self.raw = None
                    self.jpeg = None
                    self.jpeg_seq = -1
                    self.cond.notify_all()
                if s is not None:
                    try:
                        s.close()
                    except Exception:
                        pass
                time.sleep(1.0)

    def latest_jpeg(self) -> tuple[bytes | None, int]:
        """The newest frame as a JPEG and its number, encoding it if no one has yet."""
        with self.encode_lock:
            with self.lock:
                if self.raw is None:
                    return None, 0
                if self.jpeg_seq == self.raw_seq:
                    return self.jpeg, self.jpeg_seq
                seq, w, h = self.raw_seq, self.width, self.height
                # A copy, made under the lock: frombuffer maps the buffer without copying it,
                # and the receiver reads a later frame into it once the lock is released.
                img = Image.frombuffer("RGB", (w, h), self.raw, "raw", "RGBX", 0, 1).copy()
            if w > 720:
                nh = max(1, int(h * 720 / w))
                img = img.resize((720, nh), Image.Resampling.BILINEAR)
            out = io.BytesIO()
            img.save(out, format="JPEG", quality=82)
            jpg = out.getvalue()
            with self.lock:
                self.jpeg = jpg
                self.jpeg_seq = seq
                self.encoded += 1
            return jpg, seq

    def send_raw(self, data: bytes) -> bool:
        with self.lock:
            s = self.sock
        if s is None:
            return False
        try:
            with self.send_lock:
                s.sendall(data)
            return True
        except Exception:
            return False

    def _send_touch(self, phase: int, x: float, y: float, finger: int = 1) -> bool:
        return self.send_raw(struct.pack("<IIIff", TOUCH, finger, phase, float(x), float(y)))

    def touch(self, phase: int, x: float, y: float, finger: int = 1) -> bool:
        with self.input_lock:
            return self._send_touch(phase, x, y, finger)

    def key(self, name: str) -> bool:
        if name not in KEY_CODES:
            return False
        page, usage = KEY_CODES[name]
        with self.input_lock:
            ok = self.send_raw(struct.pack("<IIIII", KEY, page, usage, 1, 0))
            if not ok:
                return False
            time.sleep(0.06)
            return self.send_raw(struct.pack("<IIIII", KEY, page, usage, 0, 0))

    def swipe(self, x0: float, y0: float, x1: float, y1: float, duration: float = 0.25) -> None:
        duration = max(0.02, min(float(duration), 5.0))
        steps = max(2, int(duration * 60))
        with self.input_lock:
            if not self._send_touch(0, x0, y0):
                return
            for i in range(1, steps + 1):
                t = i / steps
                time.sleep(duration / steps)
                self._send_touch(1, x0 + (x1 - x0) * t, y0 + (y1 - y0) * t)
            self._send_touch(2, x1, y1)


MAX_CONTROL_BODY = 1 << 20


class InvalidContentLength(ValueError):
    pass


class ContentTooLarge(ValueError):
    pass


class InvalidControl(ValueError):
    """A control request whose body names something the panel cannot use."""


def control_number(data: dict, key: str, default, low: float, high: float):
    """The number `key` of a control body, or InvalidControl saying what is wrong with it."""
    value = data.get(key, default)
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise InvalidControl(f"{key} is not a number")
    if not math.isfinite(value) or not low <= value <= high:
        raise InvalidControl(f"{key} is outside {low:g}..{high:g}")
    return value


def parse_content_length(value: str | None) -> int:
    """Length of a JSON control request; reject missing, invalid, negative or huge values."""
    if value is None:
        raise InvalidContentLength("missing Content-Length")
    value = value.strip()
    if not value or not value.isascii() or not value.isdigit():
        raise InvalidContentLength("invalid Content-Length")
    # Bound the digits before int(): Python 3.11+ refuses very long digit strings itself
    # (ValueError, not our error type), and leading zeros count toward that limit. A body
    # over MAX_CONTROL_BODY is rejected whatever the remaining digits are.
    digits = value.lstrip("0") or "0"
    if len(digits) > len(str(MAX_CONTROL_BODY)):
        raise ContentTooLarge("control request body too large")
    length = int(digits)
    if length > MAX_CONTROL_BODY:
        raise ContentTooLarge("control request body too large")
    return length


def _host_matches(url_header: str, host_header: str) -> bool:
    parsed = urlparse(url_header)
    if parsed.scheme not in ("http", "https") or not parsed.netloc:
        return False
    return parsed.netloc.lower() == host_header.strip().lower()


def _reject_constant(name: str):
    raise InvalidControl(f"{name} is not a number the panel can use")


def make_handler(bridge: PanelBridge):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt, *args):
            pass

        def _same_origin_ok(self) -> bool:
            host = self.headers.get("Host", "").strip()
            if not host:
                return False
            sec_fetch_site = self.headers.get("Sec-Fetch-Site")
            if sec_fetch_site is not None and sec_fetch_site.strip().lower() != "same-origin":
                return False
            origin = self.headers.get("Origin")
            if origin is not None:
                if origin.strip().lower() == "null" or not _host_matches(origin, host):
                    return False
            else:
                referer = self.headers.get("Referer")
                if referer is not None and not _host_matches(referer, host):
                    return False
            ctype = self.headers.get("Content-Type", "").split(";", 1)[0].strip().lower()
            if ctype != "application/json":
                return False
            return True

        def _stream(self):
            last_seq = -1
            gap = 1.0 / bridge.max_fps
            while True:
                with bridge.cond:
                    while bridge.raw_seq == last_seq or bridge.raw is None:
                        # A still screen sends nothing, and so no write tells that the viewer
                        # has gone: look for it, also when another request woke this one.
                        bridge.cond.wait(timeout=1.0)
                        if peer_closed(self.connection):
                            return
                began = time.monotonic()
                jpg, last_seq = bridge.latest_jpeg()
                if not jpg:
                    continue
                self.wfile.write(
                    b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: "
                    + str(len(jpg)).encode()
                    + b"\r\n\r\n"
                    + jpg
                    + b"\r\n"
                )
                self.wfile.flush()
                # At most max_fps frames a second: the frames that arrive meanwhile are never
                # encoded, and the newest is taken next.
                left = gap - (time.monotonic() - began)
                if left > 0:
                    time.sleep(left)

        def do_GET(self):
            bridge.touch_use()
            if self.path in ("/", "/index.html"):
                body = HTML_PAGE.encode("utf-8")
                self.send_response(HTTPStatus.OK)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
            elif self.path == "/api/status":
                with bridge.lock:
                    payload = json.dumps(
                        {
                            "connected": bridge.connected,
                            "power": bridge.power,
                            "width": bridge.width,
                            "height": bridge.height,
                            "frames": bridge.frames,
                            "encoded": bridge.encoded,
                            "streams": bridge.streams,
                        }
                    ).encode("utf-8")
                self.send_response(HTTPStatus.OK)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)
            elif self.path == "/frame.jpg":
                if bridge.raw is None:
                    bridge.wait_connected(3.0)
                    end = time.monotonic() + 3.0
                    with bridge.cond:
                        # A new client of the link is sent the picture as it is.
                        while bridge.raw is None and time.monotonic() < end:
                            bridge.cond.wait(timeout=0.5)
                jpg, _ = bridge.latest_jpeg()
                if not jpg:
                    self.send_error(HTTPStatus.SERVICE_UNAVAILABLE, "no frame yet")
                    return
                self.send_response(HTTPStatus.OK)
                self.send_header("Content-Type", "image/jpeg")
                self.send_header("Content-Length", str(len(jpg)))
                self.end_headers()
                self.wfile.write(jpg)
            elif self.path.split("?", 1)[0] == "/stream.mjpg":
                self.close_connection = True
                self.send_response(HTTPStatus.OK)
                self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=frame")
                self.send_header("Cache-Control", "no-store")
                self.send_header("Connection", "close")
                self.end_headers()
                with bridge.in_use(stream=True):
                    try:
                        self._stream()
                    except Exception:
                        pass
            else:
                self.send_error(HTTPStatus.NOT_FOUND)

        def do_POST(self):
            if not self._same_origin_ok():
                self.send_error(HTTPStatus.FORBIDDEN, "cross-origin or non-JSON control request rejected")
                return
            try:
                n = parse_content_length(self.headers.get("Content-Length"))
            except ContentTooLarge as e:
                self.send_error(HTTPStatus.REQUEST_ENTITY_TOO_LARGE, str(e))
                return
            except InvalidContentLength as e:
                self.send_error(HTTPStatus.BAD_REQUEST, str(e))
                return
            raw = self.rfile.read(n) if n > 0 else b""
            try:
                # NaN and Infinity are not JSON, and the panel cannot use them.
                data = json.loads(raw.decode("utf-8"), parse_constant=_reject_constant)
            except InvalidControl as e:
                self.send_error(HTTPStatus.BAD_REQUEST, str(e))
                return
            except Exception:
                self.send_error(HTTPStatus.BAD_REQUEST, "control body is not JSON")
                return
            if not isinstance(data, dict):
                self.send_error(HTTPStatus.BAD_REQUEST, "control body is not a JSON object")
                return
            with bridge.in_use():
                if not bridge.connected:
                    bridge.wait_connected(3.0)  # the link was closed for want of a viewer
                self._control(data)

        def _control(self, data: dict):
            try:
                if self.path == "/api/touch":
                    phase = int(control_number(data, "phase", 0, 0, 3))
                    bridge.touch(phase, control_number(data, "x", 0.5, 0.0, 1.0),
                                 control_number(data, "y", 0.5, 0.0, 1.0))
                elif self.path == "/api/key":
                    name = data.get("name", "")
                    if not isinstance(name, str) or name not in KEY_CODES:
                        raise InvalidControl(f"unknown key: {name!r}")
                    bridge.key(name)
                elif self.path == "/api/swipe":
                    bridge.swipe(
                        control_number(data, "x0", 0.5, 0.0, 1.0),
                        control_number(data, "y0", 0.99, 0.0, 1.0),
                        control_number(data, "x1", 0.5, 0.0, 1.0),
                        control_number(data, "y1", 0.4, 0.0, 1.0),
                        control_number(data, "duration", 0.25, 0.0, 60.0),
                    )
                else:
                    self.send_error(HTTPStatus.NOT_FOUND)
                    return
            except InvalidControl as e:
                self.send_error(HTTPStatus.BAD_REQUEST, str(e))
                return
            self.send_response(HTTPStatus.NO_CONTENT)
            self.send_header("Content-Length", "0")
            self.end_headers()

    return Handler


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--panel-host", default="127.0.0.1")
    ap.add_argument("--panel-port", type=int, default=27042)
    ap.add_argument("--listen-host", default="0.0.0.0")
    ap.add_argument("--listen-port", type=int, default=8080)
    args = ap.parse_args()

    bridge = PanelBridge(args.panel_host, args.panel_port)
    bridge.start()
    srv = ThreadingHTTPServer((args.listen_host, args.listen_port), make_handler(bridge))
    print(f"[web-panel] listening on http://{args.listen_host}:{args.listen_port}", flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()
