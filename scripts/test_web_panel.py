# SPDX-License-Identifier: GPL-3.0-or-later
"""Tests of docker/web-panel.py: control requests, and what the viewer costs with no one looking."""

import contextlib
import http.client
from http.server import ThreadingHTTPServer
import importlib.util
from pathlib import Path
import socket
import struct
import sys
import threading
import time
import types
import unittest
from unittest import mock

# The panel only uses Pillow when decoding frames; provide the module for the parse tests.
if "PIL" not in sys.modules:
    pil = types.ModuleType("PIL")
    image = types.ModuleType("PIL.Image")
    image.Image = object
    pil.Image = image
    sys.modules["PIL"] = pil
    sys.modules["PIL.Image"] = image

spec = importlib.util.spec_from_file_location(
    "web_panel", Path(__file__).resolve().parent.parent / "docker" / "web-panel.py")
web_panel = importlib.util.module_from_spec(spec)
spec.loader.exec_module(web_panel)


class ContentLength(unittest.TestCase):
    def test_valid_lengths(self):
        self.assertEqual(web_panel.parse_content_length("0"), 0)
        self.assertEqual(web_panel.parse_content_length(" 42 "), 42)

    def test_invalid_and_oversized(self):
        for bad in (None, "", "  ", "-1", "abc", "1.5", "+1", "1_0", "١٢"):
            with self.assertRaises(web_panel.InvalidContentLength, msg=repr(bad)):
                web_panel.parse_content_length(bad)
        with self.assertRaises(web_panel.ContentTooLarge):
            web_panel.parse_content_length(str(web_panel.MAX_CONTROL_BODY + 1))

    def test_many_digits(self):
        # Python 3.11+ refuses int() on very long digit strings with a ValueError of its own;
        # parse_content_length must raise its own errors (and handle zero padding) instead.
        with self.assertRaises(web_panel.ContentTooLarge):
            web_panel.parse_content_length("9" * 10000)
        self.assertEqual(web_panel.parse_content_length("0" * 10000), 0)
        self.assertEqual(web_panel.parse_content_length("0" * 5000 + "7"), 7)



class ControlBody(unittest.TestCase):
    """A control request the panel cannot carry out is answered, with the reason."""

    class Bridge:
        connected = True

        def __init__(self):
            self.calls = []

        def in_use(self):
            return contextlib.nullcontext()

        def touch(self, phase, x, y, finger=1):
            self.calls.append(("touch", phase, x, y))
            return True

        def key(self, name):
            self.calls.append(("key", name))
            return True

        def swipe(self, x0, y0, x1, y1, duration=0.25):
            self.calls.append(("swipe", x0, y0, x1, y1, duration))

    def post(self, path, body):
        import email.message
        import io
        bridge = self.Bridge()
        handler_class = web_panel.make_handler(bridge)
        handler = object.__new__(handler_class)
        handler.path = path
        headers = email.message.Message()
        headers["Content-Length"] = str(len(body))
        handler.headers = headers
        handler.rfile = io.BytesIO(body)
        handler.wfile = io.BytesIO()
        handler._same_origin_ok = lambda: True
        seen = {}
        handler.send_error = lambda code, message=None: seen.update(error=(int(code), message))
        handler.send_response = lambda code: seen.update(response=int(code))
        handler.send_header = lambda *args: None
        handler.end_headers = lambda: None
        handler.do_POST()
        return seen, bridge.calls

    def test_a_body_that_is_not_an_object_is_refused(self):
        for body in (b"[]", b"null", b'"hi"', b"3"):
            with self.subTest(body=body):
                seen, calls = self.post("/api/touch", body)
                self.assertEqual(seen.get("error", (None,))[0], 400)
                self.assertEqual(calls, [])

    def test_values_the_panel_cannot_use_are_refused(self):
        for body in (b'{"x": "abc"}', b'{"x": null}', b'{"phase": -1}', b'{"phase": 9}',
                     b'{"x": 1e300}', b'{"x": NaN}', b'{"y": Infinity}'):
            with self.subTest(body=body):
                seen, calls = self.post("/api/touch", body)
                self.assertEqual(seen.get("error", (None,))[0], 400)
                self.assertEqual(calls, [])

    def test_an_unknown_key_is_refused_instead_of_answered(self):
        seen, calls = self.post("/api/key", b'{"name": "nope"}')
        self.assertEqual(seen.get("error", (None,))[0], 400)
        self.assertEqual(calls, [])

    def test_a_good_body_still_reaches_the_panel(self):
        seen, calls = self.post("/api/touch", b'{"phase": 0, "x": 0.25, "y": 0.5}')
        self.assertEqual(seen.get("response"), 204)
        self.assertEqual(calls, [("touch", 0, 0.25, 0.5)])
        seen, calls = self.post("/api/key", b'{"name": "power"}')
        self.assertEqual(seen.get("response"), 204)
        self.assertEqual(calls, [("key", "power")])


ONE_FRAME = struct.pack("<4I", web_panel.FRAME, 2, 1, 0) + bytes(8)


class FakePanel:
    """The panel link's server: sends a 2x1 picture every 20 ms to whoever is connected, or
    `first` and then nothing (a still screen)."""

    def __init__(self, first=None):
        self.first = first
        self.listener = socket.create_server(("127.0.0.1", 0))
        self.port = self.listener.getsockname()[1]
        self.clients = 0  # connections taken so far
        self.open = 0
        threading.Thread(target=self._serve, daemon=True).start()

    def _serve(self):
        while True:
            try:
                conn, _ = self.listener.accept()
            except OSError:
                return
            self.clients += 1
            self.open += 1
            try:
                if self.first is not None:
                    conn.sendall(self.first)
                    while conn.recv(4096):
                        pass
                    continue
                while True:
                    conn.sendall(ONE_FRAME)
                    time.sleep(0.02)
            except OSError:
                pass
            finally:
                conn.close()
                self.open -= 1


class FakeImage:
    """Stands in for PIL.Image, which the test machine need not have."""

    @staticmethod
    def frombuffer(mode, size, data, *args):
        return FakeImage()

    def copy(self):
        return self

    def save(self, out, **kwargs):
        out.write(b"jpeg")


class NoViewer(unittest.TestCase):
    def setUp(self):
        self.panel = FakePanel()
        self.addCleanup(self.panel.listener.close)
        patcher = mock.patch.object(web_panel, "Image", FakeImage)
        patcher.start()
        self.addCleanup(patcher.stop)

    def bridge(self, idle, panel=None, fps=30):
        env = {"IDROID_WEB_IDLE": str(idle), "IDROID_WEB_FPS": str(fps)}
        with mock.patch.dict("os.environ", env):
            bridge = web_panel.PanelBridge("127.0.0.1", (panel or self.panel).port)
        bridge.start()
        return bridge

    def still_panel(self, first=ONE_FRAME):
        panel = FakePanel(first)
        self.addCleanup(panel.listener.close)
        return panel

    def stream(self, bridge):
        """A viewer's connection with its stream begun."""
        server = ThreadingHTTPServer(("127.0.0.1", 0), web_panel.make_handler(bridge))
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        viewer = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=10)
        self.addCleanup(viewer.close)
        viewer.request("GET", "/stream.mjpg?1")
        response = viewer.getresponse()
        self.assertEqual(response.status, 200)
        return viewer, response

    def until(self, what, timeout=10.0):
        end = time.monotonic() + timeout
        while not what():
            self.assertLess(time.monotonic(), end, "timed out")
            time.sleep(0.01)

    def test_no_viewer_no_encoding(self):
        bridge = self.bridge(0)
        self.until(lambda: bridge.frames >= 5)
        self.assertEqual(bridge.encoded, 0)
        self.assertEqual(bridge.latest_jpeg()[0], b"jpeg")
        self.assertEqual(bridge.encoded, 1)

    def test_viewers_of_one_frame_share_its_jpeg(self):
        bridge = web_panel.PanelBridge("127.0.0.1", self.panel.port)  # not started
        bridge.raw, bridge.raw_seq, bridge.width, bridge.height = bytearray(8), 1, 2, 1
        self.assertEqual(bridge.latest_jpeg(), (b"jpeg", 1))
        self.assertEqual(bridge.latest_jpeg(), (b"jpeg", 1))
        self.assertEqual(bridge.encoded, 1)
        bridge.raw_seq = 2
        self.assertEqual(bridge.latest_jpeg(), (b"jpeg", 2))
        self.assertEqual(bridge.encoded, 2)

    def test_the_link_closes_without_a_viewer_and_opens_for_the_next(self):
        bridge = self.bridge(1)
        self.until(lambda: bridge.frames > 0)
        self.until(lambda: not bridge.connected and self.panel.open == 0)
        frames = bridge.frames
        time.sleep(0.3)
        self.assertEqual(bridge.frames, frames)
        self.assertEqual(bridge.latest_jpeg(), (None, 0))  # never an old picture
        bridge.touch_use()
        self.assertTrue(bridge.wait_connected(5.0))
        self.until(lambda: bridge.frames > frames)
        self.assertEqual(self.panel.clients, 2)

    def test_a_stream_keeps_the_link_open(self):
        bridge = self.bridge(1)
        with bridge.in_use(stream=True):
            self.until(lambda: bridge.frames > 0)
            time.sleep(1.5)
            self.assertTrue(bridge.connected)
            self.assertEqual(self.panel.clients, 1)

    def test_a_viewer_gone_from_a_still_screen_is_noticed(self):
        panel = self.still_panel()
        bridge = self.bridge(1, panel)
        viewer, response = self.stream(bridge)
        response.readline()
        self.assertEqual(bridge.streams, 1)
        response.close()
        viewer.close()
        self.until(lambda: bridge.streams == 0)
        self.until(lambda: not bridge.connected and panel.open == 0)

    def test_a_gone_viewer_is_noticed_while_others_ask_for_the_status(self):
        bridge = self.bridge(0, self.still_panel())
        viewer, response = self.stream(bridge)
        response.readline()
        self.until(lambda: bridge.encoded == 1)
        response.close()
        viewer.close()
        end = time.monotonic() + 5
        while bridge.streams and time.monotonic() < end:
            bridge.touch_use()  # wakes the stream before its wait times out
            time.sleep(0.05)
        self.assertEqual(bridge.streams, 0)

    def test_a_viewer_still_there_keeps_a_still_screen(self):
        bridge = self.bridge(1, self.still_panel())
        _, response = self.stream(bridge)
        response.readline()
        time.sleep(2.5)
        self.assertEqual(bridge.streams, 1)
        self.assertTrue(bridge.connected)

    def test_a_gesture_longer_than_the_idle_time_keeps_the_link(self):
        bridge = self.bridge(1)
        self.until(lambda: bridge.connected)
        with bridge.in_use():
            bridge.swipe(0.5, 0.9, 0.5, 0.1, duration=2.5)
            self.assertTrue(bridge.connected)
        self.assertEqual(self.panel.clients, 1)
        self.until(lambda: not bridge.connected)

    def test_the_rate_holds_after_a_still_time(self):
        bridge = self.bridge(0, self.still_panel(), fps=2)
        _, response = self.stream(bridge)
        response.readline()
        self.until(lambda: bridge.encoded == 1)
        time.sleep(0.7)  # longer than one frame's time
        with bridge.cond:
            bridge.raw_seq += 1
            bridge.cond.notify_all()
        self.until(lambda: bridge.encoded == 2)
        with bridge.cond:
            bridge.raw_seq += 1
            bridge.cond.notify_all()
        time.sleep(0.25)
        self.assertEqual(bridge.encoded, 2)
        self.until(lambda: bridge.encoded == 3)

    def test_the_encoder_takes_a_copy_under_the_lock(self):
        bridge = web_panel.PanelBridge("127.0.0.1", self.panel.port)  # not started
        bridge.raw, bridge.raw_seq, bridge.width, bridge.height = bytearray(8), 1, 2, 1
        copied = []

        def copy(image):
            copied.append(bridge.lock.locked())
            return image

        with mock.patch.object(FakeImage, "copy", copy):
            bridge.latest_jpeg()
        self.assertEqual(copied, [True])

    def test_a_stall_within_a_header_ends_the_link(self):
        ours, theirs = socket.socketpair()
        self.addCleanup(ours.close)
        self.addCleanup(theirs.close)
        ours.settimeout(0.05)
        with self.assertRaises(socket.timeout):  # nothing yet: look at the clock, ask again
            web_panel.recv_into_first(ours, bytearray(16))
        theirs.sendall(b"IDFB")
        with mock.patch.object(web_panel, "STALL", 0.05), self.assertRaises(EOFError):
            web_panel.recv_into_first(ours, bytearray(16))

    def test_zero_never_closes_the_link(self):
        bridge = self.bridge(0)
        bridge.last_use -= 3600
        self.until(lambda: bridge.frames >= 5)
        self.assertTrue(bridge.connected)


if __name__ == "__main__":
    unittest.main()
