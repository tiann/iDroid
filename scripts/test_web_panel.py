# SPDX-License-Identifier: GPL-3.0-or-later
"""HTTP and WebSocket tests for the Docker viewer. No guest or firmware needed."""

import base64
import http.client
import importlib.util
import io
import json
from pathlib import Path
import queue
import socket
import struct
import sys
import threading
import types
import unittest

try:
    from PIL import Image
except ImportError:  # The control and transport tests don't need a JPEG encoder.
    Image = None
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
        def __init__(self):
            self.calls = []

        def touch(self, phase, x, y, finger=1, owner=None):
            self.calls.append(("touch", phase, x, y, finger))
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
                     b'{"x": 1e300}', b'{"x": NaN}', b'{"y": Infinity}', b'{"finger": true}',
                     b'{"finger": -1}', b'{"finger": 1.2}', b'{"finger": 5}', b'{"finger": "2"}'):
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
        self.assertEqual(calls, [("touch", 0, 0.25, 0.5, 1)])
        for finger in range(5):
            seen, calls = self.post("/api/touch", json.dumps({"phase": 1, "finger": finger}).encode())
            self.assertEqual(seen.get("response"), 204)
            self.assertEqual(calls, [("touch", 1, 0.5, 0.5, finger)])
        seen, calls = self.post("/api/key", b'{"name": "power"}')
        self.assertEqual(seen.get("response"), 204)
        self.assertEqual(calls, [("key", "power")])


class Viewer(unittest.TestCase):
    def setUp(self):
        self.bridge = web_panel.PanelBridge("127.0.0.1", 0)
        self.server = web_panel.ThreadingHTTPServer(("127.0.0.1", 0), web_panel.make_handler(self.bridge))
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)
        threading.Thread(target=self.server.serve_forever, args=(0.01,), daemon=True).start()
        self.host = "%s:%d" % self.server.server_address

    def publish(self, n):
        with self.bridge.cond:
            self.bridge.connected = True
            self.bridge.frames = n
            self.bridge.jpeg = f"jpeg-{n}".encode()
            self.bridge.cond.notify_all()

    def get(self, path):
        conn = http.client.HTTPConnection(self.host, timeout=2)
        self.addCleanup(conn.close)
        conn.request("GET", path)
        response = conn.getresponse()
        self.addCleanup(response.close)
        return response

    def test_snapshot_in_first_response_and_complete_static_mjpeg_frame(self):
        self.assertNotIn(b"data:image/jpeg;base64,", self.get("/").read())
        self.publish(7)
        page = self.get("/")
        self.assertEqual(page.getheader("Cache-Control"), "no-store")
        self.assertIn(b'data-frame="7" src="data:image/jpeg;base64,' + base64.b64encode(b"jpeg-7"), page.read())
        self.assertEqual(self.get("/frame.jpg").read(), b"jpeg-7")
        stream = self.get("/stream.mjpg")
        frame = b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: 6\r\n\r\njpeg-7\r\n--frame\r\n"
        self.assertEqual(stream.read(len(frame)), frame)
        browser = self.get("/stream.mjpg?browser")
        headers = b"--frame\r\nContent-Type: image/jpeg\r\n\r\n"
        frame = headers + b"jpeg-7\r\n" + headers
        self.assertEqual(browser.read(len(frame)), frame)

    @unittest.skipUnless(Image, "requires Pillow")
    def test_width_limit_preserves_aspect_ratio_and_rgb_order(self):
        rgba = bytearray([200, 40, 10, 0] * 32 * 64)
        for limit, size in ((16, (16, 32)), (720, (32, 64))):
            jpg = web_panel.encode_frame(rgba, 32, 64, limit)
            with Image.open(io.BytesIO(jpg)) as img:
                self.assertEqual(img.size, size)
                self.assertGreater(img.getpixel((0, 0))[0], 190)

    def connect(self, path="/ws", origin="http://{host}"):
        if web_panel.WSConnection is None:
            self.skipTest("requires wsproto")
        self.events = web_panel.events
        self.client = web_panel.WSConnection(web_panel.ConnectionType.CLIENT)
        self.sock = socket.create_connection(self.server.server_address, timeout=2)
        self.addCleanup(self.sock.close)
        headers = [(b"origin", origin.format(host=self.host).encode())] if origin else []
        self.send(self.events.Request(host=self.host, target=path, extra_headers=headers))
        self.incoming = self.read_events()
        return next(self.incoming)

    def send(self, event):
        self.sock.sendall(self.client.send(event))

    def read_events(self):
        while data := self.sock.recv(8192):
            self.client.receive_data(data)
            yield from self.client.events()

    def test_requires_matching_origin(self):
        for origin in (None, "null", "https://elsewhere.test"):
            with self.subTest(origin=origin):
                self.assertEqual(self.connect(origin=origin).status_code, 403)

    def test_snapshot_not_resent_and_disconnect_visible(self):
        self.publish(1)
        self.assertIsInstance(self.connect("/ws?since=1"), self.events.AcceptConnection)
        self.assertEqual(json.loads(next(self.incoming).data)["frames"], 1)
        self.publish(2)
        self.assertEqual(json.loads(next(self.incoming).data)["frames"], 2)
        self.assertEqual(next(self.incoming).data, b"jpeg-2")
        with self.bridge.cond:
            self.bridge.connected = False
            self.bridge.jpeg = None
            self.bridge.cond.notify_all()
        status = json.loads(next(self.incoming).data)
        self.assertFalse(status["connected"])
        self.assertEqual(status["frames"], 0)

    def test_full_video_window_allows_input_and_skips_old_frames(self):
        calls = queue.Queue()
        self.bridge._send_touch = lambda *args: calls.put(args) or True
        self.connect()
        self.assertFalse(json.loads(next(self.incoming).data)["connected"])
        for n in range(1, web_panel.WebViewer.WINDOW + 1):
            self.publish(n)
            self.assertEqual(json.loads(next(self.incoming).data)["frames"], n)
            self.assertEqual(next(self.incoming).data, f"jpeg-{n}".encode())
        self.publish(42)
        for phase in (0, 1, 2, 0):
            body = json.dumps({"path": "/api/touch", "body": {"phase": phase}})
            self.send(self.events.TextMessage(data=body[:12], message_finished=False))
            self.send(self.events.TextMessage(data=body[12:]))
        self.assertEqual([calls.get(timeout=2)[0] for _ in range(4)], [0, 1, 2, 0])
        self.send(self.events.TextMessage(data="ping"))
        self.assertEqual(next(self.incoming).data, "pong")
        self.publish(99)
        self.send(self.events.TextMessage(data="ack"))
        self.assertEqual(json.loads(next(self.incoming).data)["frames"], 99)
        self.assertEqual(next(self.incoming).data, b"jpeg-99")
        self.sock.close()
        self.assertEqual(calls.get(timeout=2), (3, 0.5, 0.5, 1))

    def test_swipe_keeps_acks_and_pings_flowing_without_reordering_input(self):
        started, finish = threading.Event(), threading.Event()
        self.addCleanup(finish.set)
        calls = queue.Queue()

        def swipe(*args):
            started.set()
            finish.wait(timeout=5)
            calls.put('swipe')

        self.bridge.swipe = swipe
        self.bridge.key = calls.put
        self.connect()
        next(self.incoming)  # initial status
        self.send(self.events.TextMessage(data='{"path":"/api/swipe","body":{}}'))
        self.assertTrue(started.wait(timeout=2))
        self.send(self.events.TextMessage(data='{"path":"/api/key","body":{"name":"power"}}'))
        for n in range(1, web_panel.WebViewer.WINDOW + 3):
            self.publish(n)
            self.assertEqual(json.loads(next(self.incoming).data)["frames"], n)
            self.assertEqual(next(self.incoming).data, f"jpeg-{n}".encode())
            self.send(self.events.TextMessage(data="ack"))
        self.send(self.events.TextMessage(data="ping"))
        self.assertEqual(next(self.incoming).data, "pong")
        self.assertTrue(calls.empty())
        finish.set()
        self.assertEqual([calls.get(timeout=2) for _ in range(2)], ['swipe', 'power'])

    def test_disconnect_only_cancels_that_websockets_contacts(self):
        calls = queue.Queue()
        self.bridge._send_touch = lambda *args: calls.put(args) or True
        self.connect()
        next(self.incoming)
        old = self.sock
        self.send(self.events.TextMessage(data='{"path":"/api/touch","body":{"finger":0}}'))
        self.assertEqual(calls.get(timeout=2), (0, 0.5, 0.5, 0))
        self.connect()
        next(self.incoming)
        self.send(self.events.TextMessage(data='{"path":"/api/touch","body":{"finger":0}}'))
        self.send(self.events.TextMessage(data='{"path":"/api/touch","body":{"finger":1}}'))
        self.assertEqual(calls.get(timeout=2), (0, 0.5, 0.5, 1))
        old.close()
        self.assertEqual(calls.get(timeout=2), (3, 0.5, 0.5, 0))
        self.send(self.events.TextMessage(data='{"path":"/api/touch","body":{"finger":1,"phase":2}}'))
        self.assertEqual(calls.get(timeout=2), (2, 0.5, 0.5, 1))

    def test_multitouch_reuses_slots_and_cancels_only_held_contacts(self):
        records = queue.Queue()
        self.bridge.send_raw = lambda data: records.put(struct.unpack("<IIIff", data)) or True
        self.connect()
        next(self.incoming)
        for finger, phase, x in ([(n, 0, n / 8) for n in range(5)] +
                                 [(3, 1, 0.75), (0, 2, 0.25), (0, 0, 1), (2, 3, 0.5)]):
            msg = {"path": "/api/touch", "body": {"finger": finger, "phase": phase, "x": x}}
            self.send(self.events.TextMessage(data=json.dumps(msg)))
            self.assertEqual(records.get(timeout=2), (web_panel.TOUCH, finger, phase, x, 0.5))
        self.sock.close()
        self.assertCountEqual([records.get(timeout=2) for _ in range(4)], [
            (web_panel.TOUCH, finger, 3, x, 0.5) for finger, x in [(0, 1), (1, 0.125), (3, 0.75), (4, 0.5)]
        ])

    def test_a_second_viewer_and_swipe_cannot_end_another_viewers_contact(self):
        calls = []
        self.bridge._send_touch = lambda *args: calls.append(args) or True
        one, two = object(), object()
        self.assertTrue(self.bridge.touch(0, 0.1, 0.2, 0, one))
        self.assertFalse(self.bridge.touch(0, 0.3, 0.4, 0, two))
        self.assertFalse(self.bridge.touch(2, 0.3, 0.4, 0, two))
        self.bridge.cancel_touches(two)
        self.bridge.swipe(0.5, 1, 0.5, 0.4, 0.02)
        self.assertTrue(all(c[-1] == 1 for c in calls[1:]))
        self.bridge.cancel_touches(one)
        self.assertEqual(calls[-1], (3, 0.1, 0.2, 0))
        self.assertEqual(self.bridge.contacts, {})

    def test_new_http_gesture_replaces_abandoned_contact(self):
        calls = []
        self.bridge._send_touch = lambda *args: calls.append(args) or True
        for phase in (0, 1, 0, 2):
            web_panel.dispatch_control(self.bridge, '/api/touch', {'phase': phase, 'finger': 4})
        self.assertEqual([(p, f) for p, _, _, f in calls], [(0, 4), (1, 4), (3, 4), (0, 4), (2, 4)])

    def test_invalid_messages_never_reach_the_panel(self):
        calls = []
        self.bridge.touch = lambda *args: calls.append(args)
        for text, code in [('null', 1008), ('{"path":"/api/touch","body":{"x":2}}', 1008),
                            ('{"path":"/api/touch","body":{"finger":5}}', 1008),
                            ('{"path":"/api/unknown","body":{}}', 1008), ('a' * 4097, 1009)]:
            with self.subTest(code=code):
                self.connect()
                next(self.incoming)  # initial status
                self.send(self.events.TextMessage(data=text))
                self.assertEqual(next(self.incoming).code, code)
                self.assertEqual(calls, [])


if __name__ == "__main__":
    unittest.main()
