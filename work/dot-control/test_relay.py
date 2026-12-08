"""Exercise the Windows relay over loopback without an Android device."""

import base64
import concurrent.futures
import hashlib
import http.client
import json
from pathlib import Path
import ssl
import subprocess
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

from relay import ADMIN_PATH, DEVICE_PATH, Relay, RelayHttpServer, local_secret, pick_openssl, pin_for


TEST_SCREEN_ID = "0123456789abcdef0123456789abcdef"
TEST_JPEG = ("/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAoHBwgHBgoICAgLCgoLDhgQDg0NDh0VFhEYIx8lJCIfIiEmKzcvJik0"
             "KSEiMEExNDk7Pj4+JS5ESUM8SDc9Pjv/wAALCAAHAAkBAREA/8QAFQABAQAAAAAAAAAAAAAAAAAAAAb/xAAUEAE"
             "AAAAAAAAAAAAAAAAAAAAA/9oACAEBAAA/AKof/9k=")


class RelayIntegrationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.scratch = tempfile.TemporaryDirectory(dir=Path(__file__).parent)
        cls.addClassCleanup(cls.scratch.cleanup)
        cert, key = [Path(cls.scratch.name) / name for name in ("cert.pem", "key.pem")]
        subprocess.run([str(pick_openssl(None)), "req", "-x509", "-newkey", "ec", "-pkeyopt",
                        "ec_paramgen_curve:P-256", "-nodes", "-days", "1", "-subj", "/CN=DotRelayTest",
                        "-addext", "subjectAltName=IP:127.0.0.1", "-out", str(cert), "-keyout", str(key)],
                       check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        cls.server_tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        cls.server_tls.minimum_version = ssl.TLSVersion.TLSv1_2
        cls.server_tls.load_cert_chain(cert, key)
        cls.client_tls = ssl.create_default_context(cafile=str(cert))
        cls.expected_pin = pin_for(cert)

    def setUp(self):
        service = self.relay = Relay(command_seconds=0.60, poll_seconds=0.15)
        self.device_key, self.admin_key = local_secret(), local_secret()
        self.admin = RelayHttpServer(("127.0.0.1", 0), service, self.admin_key)
        self.device = RelayHttpServer(("127.0.0.1", 0), service, self.device_key,
                                      device=True, tls=self.server_tls)
        for server in (self.admin, self.device):
            threading.Thread(target=server.serve_forever, args=(0.01,), daemon=True).start()
            self.addCleanup(server.server_close)
            self.addCleanup(server.shutdown)

    def request(self, server, path, token, payload):
        if server is self.device:
            connection = http.client.HTTPSConnection("127.0.0.1", server.server_port, timeout=4,
                                                      context=self.client_tls)
        else:
            connection = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=4)
        try:
            connection.connect()
            if server is self.device:
                cert_hash = hashlib.sha256(connection.sock.getpeercert(binary_form=True)).digest()
                pin = base64.urlsafe_b64encode(cert_hash).decode().rstrip("=")
                self.assertEqual(pin, self.expected_pin)
            connection.request("POST", path, json.dumps(payload),
                               {"Authorization": f"Bearer {token}", "Content-Type": "application/json"})
            response = connection.getresponse()
            return response.status, json.load(response)
        finally:
            connection.close()

    def through_tablet(self, command, fields, expected=None):
        with concurrent.futures.ThreadPoolExecutor() as executor:
            waiting = executor.submit(self.request, self.admin, ADMIN_PATH, self.admin_key, command)
            status, first = self.request(self.device, DEVICE_PATH, self.device_key, {})
            self.assertEqual(status, 200)
            self.assertIsNotNone(first["command"])
            self.assertEqual(first["command"], {"id": first["command"]["id"], **command})
            self.assertEqual(self.request(self.device, DEVICE_PATH, self.device_key, {}), (200, first))
            ack = {"ack": {"id": first["command"]["id"], "ok": True, **fields}}
            self.assertEqual(self.request(self.device, DEVICE_PATH, self.device_key, ack), (200, {"command": None}))
            self.assertEqual(waiting.result(), (200, expected if expected is not None else {"ok": True, **fields}))
            self.assertEqual(self.request(self.device, DEVICE_PATH, self.device_key, ack), (200, {"command": None}))

    def test_status_apps_and_fixed_actions(self):
        self.through_tablet({"action": "status"}, {"battery": 83, "charging": True})
        self.through_tablet({"action": "apps"}, {"apps": [{"package": "com.zui.settings", "label": "设置"}]})
        self.through_tablet({"action": "open", "app": "com.deepseek.chat"}, {})
        self.through_tablet({"action": "navigate", "key": "back"}, {})

    def test_battery_returns_only_the_percentage(self):
        self.through_tablet({"action": "battery"}, {"battery": 83}, {"ok": True, "battery": 83})
        self.through_tablet({"action": "battery"}, {"battery": 0, "charging": True}, {"ok": True, "battery": 0})
        self.through_tablet({"action": "battery"}, {"battery": True}, {"ok": False, "error": "invalid_device_response"})

    def test_reject_wrong_endpoint_or_secret_and_shell_forms(self):
        self.assertEqual(self.request(self.device, DEVICE_PATH, self.admin_key, {})[0], 401)
        self.assertEqual(self.request(self.admin, ADMIN_PATH, self.device_key, {"action": "status"})[0], 401)
        self.assertEqual(self.request(self.device, ADMIN_PATH, self.device_key, {"action": "status"})[0], 404)
        for body in ({"action": "shell", "args": "test"}, {"action": "open", "app": "com.foo; echo bad"},
                     {"action": "open", "app": ["settings"]}, {"action": "navigate", "key": "settings"},
                     {"action": "status", "args": "bad"}):
            self.assertEqual(self.request(self.admin, ADMIN_PATH, self.admin_key, body)[0], 400)

    def test_expired_undelivered_command_is_removed(self):
        response = self.request(self.admin, ADMIN_PATH, self.admin_key, {"action": "status"})
        self.assertEqual(response, (200, {"ok": False, "error": "tablet_not_polling"}))
        self.assertEqual(self.request(self.device, DEVICE_PATH, self.device_key, {}), (200, {"command": None}))

    def capture(self, *, quick=False, **overrides):
        with concurrent.futures.ThreadPoolExecutor() as executor:
            request = {"action": "screen", "quick": True} if quick else {"action": "screen"}
            waiting = executor.submit(self.request, self.admin, ADMIN_PATH, self.admin_key, request)
            _, response = self.request(self.device, DEVICE_PATH, self.device_key, {})
            command = response["command"]
            self.assertEqual(command["action"], "screen")
            self.assertEqual(command.get("quick", False), quick)
            ack_fields = {"screen_id": TEST_SCREEN_ID, "width": 9, "height": 7, "jpeg": TEST_JPEG}
            ack_fields.update(overrides)
            ack = {"ack": {"id": command["id"], "ok": True, **ack_fields}}
            self.assertEqual(self.request(self.device, DEVICE_PATH, self.device_key, ack), (200, {"command": None}))
            self.assertEqual(self.request(self.device, DEVICE_PATH, self.device_key, ack), (200, {"command": None}))
            status, result = waiting.result()
            self.assertEqual(status, 200)
            return result

    def test_screen_write_bounds_and_one_tap(self):
        with tempfile.TemporaryDirectory(dir=self.scratch.name) as folder:
            screenshot_dir = Path(folder) / "screenshots"
            with patch("relay.SCREENSHOT_DIR", screenshot_dir):
                response = self.capture()
            self.assertEqual(set(response), {"ok", "path", "screen_id", "width", "height"})
            self.assertEqual((response["ok"], response["screen_id"], response["width"], response["height"]),
                             (True, TEST_SCREEN_ID, 9, 7))
            path = Path(response["path"])
            self.assertEqual(path.parent, screenshot_dir)
            self.assertEqual(path.read_bytes(), base64.b64decode(TEST_JPEG))
            self.assertEqual(list(screenshot_dir.iterdir()), [path])
            tap = {"action": "tap", "screen_id": TEST_SCREEN_ID, "x": 0, "y": 6}
            self.assertEqual(self.request(self.admin, ADMIN_PATH, self.admin_key, {**tap, "y": 7}),
                             (200, {"ok": False, "error": "tap_outside_screen"}))
            self.through_tablet(tap, {})
            self.assertEqual(self.request(self.admin, ADMIN_PATH, self.admin_key, tap),
                             (200, {"ok": False, "error": "stale_screen"}))

    def test_invalid_images_and_stale_tokens(self):
        with tempfile.TemporaryDirectory(dir=self.scratch.name) as folder:
            screenshot_dir = Path(folder) / "screenshots"
            with patch("relay.SCREENSHOT_DIR", screenshot_dir):
                for bad in ({"width": 8}, {"jpeg": "aGVsbG8="}, {"jpeg": "¤"}, {"width": 1601},
                            {"screen_id": "../../unsafe"}, {"jpeg": TEST_JPEG + "\n"}):
                    self.assertEqual(self.capture(**bad), {"ok": False, "error": "invalid_device_response"})
                self.assertFalse(screenshot_dir.exists())
                self.assertTrue(self.capture()["ok"])
            self.relay.screen.deadline = time.monotonic() - 1
            self.assertEqual(self.request(self.admin, ADMIN_PATH, self.admin_key,
                                          {"action": "tap", "screen_id": TEST_SCREEN_ID, "x": 0, "y": 0}),
                             (200, {"ok": False, "error": "stale_screen"}))

    def test_gestures_require_valid_coordinates_and_consume_screen(self):
        swipe = {"action": "swipe", "screen_id": TEST_SCREEN_ID, "x": 1, "y": 6,
                 "x2": 4, "y2": 1, "duration_ms": 350}
        longpress = {"action": "longpress", "screen_id": TEST_SCREEN_ID, "x": 1, "y": 2, "duration_ms": 600}
        for invalid in ({**swipe, "x2": True}, {**swipe, "x2": 1, "y2": 6},
                        {**swipe, "duration_ms": 0}, {**longpress, "duration_ms": 499},
                        {"action": "screen", "quick": 1}):
            self.assertEqual(self.request(self.admin, ADMIN_PATH, self.admin_key, invalid)[0], 400)
        with patch("relay.SCREENSHOT_DIR", Path(self.scratch.name) / "gesture-screen"):
            self.assertTrue(self.capture(quick=True)["ok"])
            self.assertEqual(self.request(self.admin, ADMIN_PATH, self.admin_key, {**swipe, "y2": 7}),
                             (200, {"ok": False, "error": "swipe_outside_screen"}))
            self.through_tablet(swipe, {})
            self.assertEqual(self.request(self.admin, ADMIN_PATH, self.admin_key, longpress),
                             (200, {"ok": False, "error": "stale_screen"}))
            self.assertTrue(self.capture()["ok"])
            self.through_tablet(longpress, {})
            self.assertEqual(self.request(self.admin, ADMIN_PATH, self.admin_key, swipe),
                             (200, {"ok": False, "error": "stale_screen"}))

    def test_unicode_input_and_consumed_screen(self):
        command = {"action": "input", "screen_id": TEST_SCREEN_ID, "text": "中文\nLatin 🙂\t" * 140}
        self.assertEqual(self.request(self.admin, ADMIN_PATH, self.admin_key, command),
                         (200, {"ok": False, "error": "stale_screen"}))
        for invalid in ({"text": ""}, {"text": "\x00"}, {"text": "字" * 1400}, {"screen_id": "invalid"}, {"x": 0}):
            self.assertEqual(self.request(self.admin, ADMIN_PATH, self.admin_key, {**command, **invalid})[0], 400)
        with patch("relay.SCREENSHOT_DIR", Path(self.scratch.name) / "input-screen"):
            self.assertTrue(self.capture()["ok"])
        self.through_tablet(command, {})
        self.assertEqual(self.request(self.admin, ADMIN_PATH, self.admin_key, command),
                         (200, {"ok": False, "error": "stale_screen"}))


if __name__ == "__main__":
    unittest.main()
