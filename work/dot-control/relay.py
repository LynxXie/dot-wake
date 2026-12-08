"""One locally paired Android tablet, with a short queue of allowlisted controls."""

import argparse
import base64
import binascii
import csv
from dataclasses import dataclass
import hashlib
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import ssl
import subprocess
import sys
import threading
import time
import urllib.request
import uuid


ALIASES = frozenset(("chatgpt", "deepseek", "settings", "bluetooth"))
NAVIGATION = frozenset(("home", "back", "recents"))
PACKAGE = re.compile(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+")
COMMAND_ID = re.compile(r"[a-f0-9]{32}")
ERROR_CODE = re.compile(r"[a-z][a-z0-9_]{0,39}")
PRIVATE_NETWORKS = tuple(ipaddress.ip_network(prefix) for prefix in (
    "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16"
))
STATE_DEFAULT = Path(__file__).resolve().with_name(".state")
SCREENSHOT_DIR = Path(__file__).resolve().parents[2] / "outputs/android-tablet-assistant/screenshots"
DEVICE_PATH = "/v1/poll"
ADMIN_PATH = "/v1/control"
MAX_SCREEN_EDGE = 1600
MAX_JPEG_BYTES = 270 * 1024
MAX_TEXT_BYTES = 4096
MAX_ADMIN_BODY = 12288
# Android's JSON encoder can escape '/' in Base64, nearly doubling that field.
MAX_DEVICE_BODY = 768 * 1024
SCREENSHOT_TTL_SECONDS = 45
POSITION_ACTIONS = frozenset(("tap", "swipe", "longpress"))
SCREEN_ACTIONS = (*POSITION_ACTIONS, "input")
JPEG_FRAME_MARKERS = frozenset((0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7,
                               0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF))


def valid_package(value):
    return isinstance(value, str) and len(value) <= 180 and PACKAGE.fullmatch(value) is not None


def valid_id(value):
    return isinstance(value, str) and COMMAND_ID.fullmatch(value) is not None


def valid_command(body):
    if not isinstance(body, dict):
        return False
    action = body.get("action")
    if action in ("status", "battery", "apps"):
        return set(body) == {"action"}
    if action == "screen":
        return set(body) == {"action"} or (set(body) == {"action", "quick"} and body["quick"] is True)
    if action == "open" and set(body) == {"action", "app"}:
        app = body["app"]
        return isinstance(app, str) and (app in ALIASES or valid_package(app))
    if action == "navigate" and set(body) == {"action", "key"}:
        return isinstance(body["key"], str) and body["key"] in NAVIGATION
    if action in POSITION_ACTIONS:
        axes = ("x", "y", "x2", "y2") if action == "swipe" else ("x", "y")
        fields = {"action", "screen_id", *axes}
        if action != "tap":
            fields.add("duration_ms")
        if (set(body) != fields or not valid_id(body["screen_id"])
                or any(type(body[axis]) is not int or not 0 <= body[axis] < MAX_SCREEN_EDGE for axis in axes)):
            return False
        if action == "tap":
            return True
        if action == "swipe" and (body["x"], body["y"]) == (body["x2"], body["y2"]):
            return False
        shortest = 150 if action == "swipe" else 500
        return type(body["duration_ms"]) is int and shortest <= body["duration_ms"] <= 1200
    if action == "input" and set(body) == {"action", "screen_id", "text"}:
        value = body["text"]
        if not valid_id(body["screen_id"]) or not isinstance(value, str) or not 0 < len(value) <= MAX_TEXT_BYTES:
            return False
        try:
            return len(value.encode("utf-8")) <= MAX_TEXT_BYTES and all(
                ch in "\n\t" or (ord(ch) >= 32 and ord(ch) != 127) for ch in value
            )
        except UnicodeEncodeError:
            return False
    return False


def valid_app_list(apps):
    if not isinstance(apps, list) or len(apps) > 120:
        return False
    for app in apps:
        if not isinstance(app, dict) or set(app) != {"package", "label"}:
            return False
        if not valid_package(app["package"]) or not isinstance(app["label"], str):
            return False
        label = app["label"]
        if not 1 <= len(label) <= 96 or not label.isprintable():
            return False
    return True


def valid_ack_shape(ack):
    return (isinstance(ack, dict)
            and set(ack) <= {"id", "ok", "error", "battery", "charging", "apps", "screen_id", "width", "height", "jpeg"}
            and valid_id(ack.get("id"))
            and type(ack.get("ok")) is bool)


def jpeg_dimensions(image):
    """Read validated JPEG frame dimensions without decoding the uploaded pixels."""
    if not image.startswith(b"\xff\xd8") or not image.endswith(b"\xff\xd9"):
        return None
    pos, dimensions, end = 2, None, len(image) - 2
    while pos < end and image[pos] == 0xFF:
        while pos < end and image[pos] == 0xFF:
            pos += 1
        if pos + 3 > end:
            return None
        marker = image[pos]
        if marker < 0xC0 or marker == 0xD8 or marker == 0xD9 or 0xD0 <= marker <= 0xD7:
            return None
        pos += 1
        length = int.from_bytes(image[pos:pos + 2], "big")
        if length < 2 or pos + length > end:
            return None
        if marker in JPEG_FRAME_MARKERS:
            if dimensions is not None or length < 11 or image[pos + 2] != 8:
                return None
            components = image[pos + 7]
            if not 1 <= components <= 4 or length != 8 + 3 * components:
                return None
            height = int.from_bytes(image[pos + 3:pos + 5], "big")
            width = int.from_bytes(image[pos + 5:pos + 7], "big")
            dimensions = width, height
        elif marker == 0xDA:
            if length < 8 or length != 6 + 2 * image[pos + 2] or pos + length >= end:
                return None
            return dimensions
        pos += length
    return None


def screen_response(ack):
    screen_id, width, height, encoded = (ack.get(key) for key in ("screen_id", "width", "height", "jpeg"))
    invalid = {"ok": False, "error": "invalid_device_response"}
    if not valid_id(screen_id) or any(type(edge) is not int or not 1 <= edge <= MAX_SCREEN_EDGE for edge in (width, height)):
        return invalid
    if not isinstance(encoded, str) or not 1 <= len(encoded) <= 4 * ((MAX_JPEG_BYTES + 2) // 3):
        return invalid
    try:
        image = base64.b64decode(encoded, validate=True)
    except (binascii.Error, ValueError):
        return invalid
    if len(image) > MAX_JPEG_BYTES or jpeg_dimensions(image) != (width, height):
        return invalid
    temporary = None
    try:
        if SCREENSHOT_DIR.resolve() != SCREENSHOT_DIR.absolute():
            raise OSError("Redirected screenshots directory")
        SCREENSHOT_DIR.mkdir(parents=True, exist_ok=True)
        destination = SCREENSHOT_DIR / f"tablet-screen-{uuid.uuid4().hex}.jpg"
        part_file = destination.with_suffix(".part")
        with part_file.open("xb") as output:
            temporary = part_file
            output.write(image)
        temporary.rename(destination)
    except (OSError, RuntimeError):
        return {"ok": False, "error": "screenshot_write_failed"}
    finally:
        if temporary:
            try:
                temporary.unlink(missing_ok=True)
            except OSError:
                pass
    return {"ok": True, "screen_id": screen_id, "width": width, "height": height, "path": str(destination)}


def ack_result(command, ack):
    if not ack["ok"]:
        error = ack.get("error")
        if not isinstance(error, str) or ERROR_CODE.fullmatch(error) is None:
            error = "device_failed"
        return {"ok": False, "error": error}
    if command["action"] == "status":
        battery, charging = ack.get("battery"), ack.get("charging")
        if type(battery) is not int or not 0 <= battery <= 100 or type(charging) is not bool:
            return {"ok": False, "error": "invalid_device_response"}
        return {"ok": True, "battery": battery, "charging": charging}
    if command["action"] == "battery":
        battery = ack.get("battery")
        if type(battery) is not int or not 0 <= battery <= 100:
            return {"ok": False, "error": "invalid_device_response"}
        return {"ok": True, "battery": battery}
    if command["action"] == "apps":
        apps = ack.get("apps")
        if not valid_app_list(apps):
            return {"ok": False, "error": "invalid_device_response"}
        return {"ok": True, "apps": apps}
    if command["action"] == "screen":
        return screen_response(ack)
    return {"ok": True}


@dataclass
class Pending:
    command: dict
    deadline: float
    delivered: bool = False
    result: dict | None = None


@dataclass
class ScreenToken:
    id: str
    width: int
    height: int
    deadline: float


class Relay:
    def __init__(self, *, command_seconds=30, poll_seconds=20):
        self.condition = threading.Condition()
        self.pending = None
        self.screen = None
        self.command_seconds = command_seconds
        self.poll_seconds = poll_seconds

    def screen_error(self, command, now):
        if self.screen is None or self.screen.id != command["screen_id"] or now >= self.screen.deadline:
            return "stale_screen"
        if command["action"] in POSITION_ACTIONS:
            axes = (("x", "y"), ("x2", "y2")) if command["action"] == "swipe" else (("x", "y"),)
            if any(command[x] >= self.screen.width or command[y] >= self.screen.height for x, y in axes):
                return f'{command["action"]}_outside_screen'
        return None

    def submit(self, body):
        with self.condition:
            if self.pending is not None:
                return {"ok": False, "error": "relay_busy"}
            now = time.monotonic()
            if body["action"] in SCREEN_ACTIONS and (error := self.screen_error(body, now)):
                return {"ok": False, "error": error}
            task = Pending({"id": uuid.uuid4().hex, **body}, now + self.command_seconds)
            self.pending = task
            self.condition.notify_all()
            self.condition.wait_for(lambda: task.result is not None, self.command_seconds)
            if self.pending is task:
                self.pending = None
                self.condition.notify_all()
            if task.result is not None:
                return task.result
            return {"ok": False, "error": "unconfirmed" if task.delivered else "tablet_not_polling"}

    def poll(self, ack):
        with self.condition:
            task = self.pending
            if (task is not None and task.delivered and ack and ack["id"] == task.command["id"]
                    and time.monotonic() < task.deadline):
                task.result = ack_result(task.command, ack)
                if task.command["action"] == "screen" and task.result["ok"]:
                    response = task.result
                    self.screen = ScreenToken(response["screen_id"], response["width"], response["height"],
                                              time.monotonic() + SCREENSHOT_TTL_SECONDS)
                self.pending = None
                self.condition.notify_all()

            end = time.monotonic() + self.poll_seconds
            while True:
                now = time.monotonic()
                task = self.pending
                if task is not None and now < task.deadline:
                    if not task.delivered:
                        action = task.command["action"]
                        if action in SCREEN_ACTIONS and (error := self.screen_error(task.command, now)):
                            task.result = {"ok": False, "error": error}
                            self.pending = None
                            self.condition.notify_all()
                            continue
                        if action in (*SCREEN_ACTIONS, "screen", "open", "navigate"):
                            self.screen = None
                    task.delivered = True
                    return task.command
                if now >= end:
                    return None
                self.condition.wait(end - now)


class RelayHttpServer(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, address, relay, token, *, device=False, tls=None):
        self.relay, self.token, self.device, self.tls = relay, token, device, tls
        self.slots = threading.BoundedSemaphore(6)
        super().__init__(address, RelayHandler)

    def process_request(self, request, client_address):
        if not self.slots.acquire(blocking=False):
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, client_address)
        except BaseException:
            self.slots.release()
            raise

    def process_request_thread(self, request, client_address):
        try:
            request.settimeout(5)
            if self.tls is not None:
                request = self.tls.wrap_socket(request, server_side=True)
            super().process_request_thread(request, client_address)
        except OSError:
            self.shutdown_request(request)
        finally:
            self.slots.release()

    def handle_error(self, request, client_address):
        # A disconnect or faulty client never logs request content.
        pass


class RelayHandler(BaseHTTPRequestHandler):
    def log_message(self, format, *args):
        pass

    def respond(self, status, body):
        encoded = json.dumps(body, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(encoded)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(encoded)

    def do_POST(self):
        expected_path = DEVICE_PATH if self.server.device else ADMIN_PATH
        if self.path != expected_path:
            self.respond(HTTPStatus.NOT_FOUND, {"error": "not_found"})
            return
        header = self.headers.get("Authorization", "")
        expected = f"Bearer {self.server.token}"
        if len(header) != len(expected) or not header.isascii() or not secrets.compare_digest(header, expected):
            self.respond(HTTPStatus.UNAUTHORIZED, {"error": "unauthorized"})
            return
        limit = MAX_DEVICE_BODY if self.server.device else MAX_ADMIN_BODY
        length_header = self.headers.get("Content-Length", "")
        if (self.headers.get("Transfer-Encoding") or not re.fullmatch(r"[0-9]{1,6}", length_header)
                or not 1 <= int(length_header) <= limit or self.headers.get_content_type() != "application/json"):
            self.respond(HTTPStatus.BAD_REQUEST, {"error": "invalid_request"})
            return
        try:
            body = json.loads(self.rfile.read(int(length_header)).decode("utf-8"))
        except (ValueError, RecursionError):
            self.respond(HTTPStatus.BAD_REQUEST, {"error": "invalid_json"})
            return

        if self.server.device:
            if not isinstance(body, dict) or set(body) - {"ack"} or ("ack" in body and not valid_ack_shape(body["ack"])):
                self.respond(HTTPStatus.BAD_REQUEST, {"error": "invalid_ack"})
                return
            self.respond(HTTPStatus.OK, {"command": self.server.relay.poll(body.get("ack"))})
        elif not valid_command(body):
            self.respond(HTTPStatus.BAD_REQUEST, {"ok": False, "error": "invalid_command"})
        else:
            self.respond(HTTPStatus.OK, self.server.relay.submit(body))


def local_secret():
    return secrets.token_urlsafe(32)


def pin_for(cert_file):
    der = ssl.PEM_cert_to_DER_cert(cert_file.read_text(encoding="ascii"))
    return base64.urlsafe_b64encode(hashlib.sha256(der).digest()).decode("ascii").rstrip("=")


def write_private_json(path, body):
    temp = path.with_suffix(".json.tmp")
    with temp.open("w", encoding="utf-8") as output:
        if os.name != "nt":
            os.chmod(temp, 0o600)
        json.dump(body, output, ensure_ascii=False, indent=2)
        output.write("\n")
    temp.replace(path)


def private_directory(state_dir):
    if state_dir.is_symlink() or getattr(state_dir, "is_junction", lambda: False)():
        raise ValueError("Refusing a redirected relay state directory.")
    state_dir.mkdir(parents=True, mode=0o700, exist_ok=True)
    if any(state_dir.iterdir()):
        raise ValueError("Choose an empty private directory when initializing a relay.")
    if os.name != "nt":
        state_dir.chmod(0o700)
        return
    windows_system = Path(os.environ["SystemRoot"]) / "System32"
    current_user = subprocess.check_output([str(windows_system / "whoami.exe"), "/user", "/fo", "csv", "/nh"])
    sid = next(csv.reader(current_user.decode("ascii", errors="replace").strip().splitlines()))[-1].strip()
    if not re.fullmatch(r"S-1-[0-9]+(?:-[0-9]+)+", sid):
        raise ValueError("Could not identify current Windows user SID.")
    icacls = str(windows_system / "icacls.exe")
    subprocess.run([icacls, str(state_dir), "/reset"], check=True,
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    subprocess.run([icacls, str(state_dir), "/inheritance:r", "/grant:r", f"*{sid}:(OI)(CI)F", "*S-1-5-18:(OI)(CI)F"],
                   check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def pick_openssl(path):
    git_openssl = Path(os.environ.get("ProgramFiles", r"C:\Program Files")) / "Git/usr/bin/openssl.exe"
    if path:
        selected = Path(path).resolve()
    elif os.name == "nt" and git_openssl.is_file():
        selected = git_openssl
    else:
        located = shutil.which("openssl")
        selected = Path(located) if located else None
    if selected is None or not selected.is_file():
        raise ValueError("OpenSSL not found. Specify a trusted binary with --openssl.")
    return selected


def validate_lan_ip(value):
    ip = ipaddress.IPv4Address(value)
    if not any(ip in network for network in PRIVATE_NETWORKS):
        raise ValueError("Use one private IPv4 address assigned to this computer.")
    return str(ip)


def initialize(args):
    lan_ip = validate_lan_ip(args.lan_ip)
    openssl = pick_openssl(args.openssl)
    state_dir = args.state_dir.absolute()
    config_file = state_dir / "relay.json"
    if config_file.exists():
        raise ValueError("Relay already initialized. Reuse its state or choose another private directory.")
    if args.port == args.admin_port:
        raise ValueError("Device and admin ports must be different.")
    private_directory(state_dir)
    key, cert = state_dir / "key.pem", state_dir / "cert.pem"
    subprocess.run([str(openssl), "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256",
                    "-sha256", "-nodes", "-days", "365", "-subj", "/CN=DotTabletRelay",
                    "-addext", f"subjectAltName=IP:{lan_ip}", "-out", str(cert), "-keyout", str(key)],
                   check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    if os.name != "nt":
        key.chmod(0o600)
    device_token, admin_token = local_secret(), local_secret()
    pair_file = state_dir / "tablet-pair.json"
    write_private_json(pair_file, {"endpoint": f"https://{lan_ip}:{args.port}{DEVICE_PATH}",
                                   "pin": pin_for(cert), "token": device_token})
    write_private_json(config_file, {"lan_ip": lan_ip, "port": args.port, "admin_port": args.admin_port,
                                     "device_token": device_token, "admin_token": admin_token})
    print(f"Pairing file saved privately at {pair_file}")


def read_config(state_dir):
    return json.loads((state_dir / "relay.json").read_text(encoding="utf-8"))


def copy_pairing(args):
    if os.name != "nt" or not args.clipboard:
        raise ValueError("Pairing data can be copied only with the explicit Windows --clipboard option.")
    state = (args.state_dir / "tablet-pair.json").read_bytes()
    editor = Path(os.environ["SystemRoot"]) / "System32/WindowsPowerShell/v1.0/powershell.exe"
    subprocess.run([str(editor), "-NoProfile", "-NonInteractive", "-Command",
                    "Set-Clipboard -Value ([Console]::In.ReadToEnd())"], input=state,
                   check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    print("Pairing copied. Paste it only into your tablet's Dot Wake setup.")


def run_server(state_dir):
    config = read_config(state_dir)
    lan_ip = validate_lan_ip(config["lan_ip"])
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(state_dir / "cert.pem", state_dir / "key.pem")
    relay = Relay()
    with RelayHttpServer((lan_ip, config["port"]), relay, config["device_token"], device=True, tls=context) as device:
        with RelayHttpServer(("127.0.0.1", config["admin_port"]), relay, config["admin_token"]) as admin:
            admin_thread = threading.Thread(target=admin.serve_forever, daemon=True)
            admin_thread.start()
            print(f"Dot relay listening on https://{lan_ip}:{config['port']}{DEVICE_PATH}", flush=True)
            try:
                device.serve_forever()
            finally:
                admin.shutdown()
                admin_thread.join()


def send_command(args):
    body = {"action": args.action}
    for field in ("app", "key", "screen_id", "x", "y", "x2", "y2", "duration_ms"):
        value = getattr(args, field)
        if value is not None:
            body[field] = value
    if args.quick:
        body["quick"] = True
    if args.text_stdin:
        encoded = sys.stdin.buffer.readline(4 * ((MAX_TEXT_BYTES + 2) // 3) + 3).rstrip(b"\r\n")
        body["text"] = base64.b64decode(encoded, validate=True).decode("utf-8")
    if not valid_command(body):
        raise ValueError("Invalid command arguments.")
    config = read_config(args.state_dir)
    request = urllib.request.Request(f"http://127.0.0.1:{config['admin_port']}{ADMIN_PATH}",
                                     method="POST", data=json.dumps(body, ensure_ascii=False).encode("utf-8"),
                                     headers={"Authorization": f"Bearer {config['admin_token']}",
                                              "Content-Type": "application/json"})
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    with opener.open(request, timeout=37) as response:
        result = json.load(response)
    print(json.dumps(result, ensure_ascii=False, separators=(",", ":")))
    return 0 if result["ok"] else 1


def port(value):
    parsed = int(value)
    if 1024 <= parsed <= 65535:
        return parsed
    raise argparse.ArgumentTypeError("Port must be between 1024 and 65535.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", type=Path, default=STATE_DEFAULT)
    commands = parser.add_subparsers(dest="command", required=True)
    init = commands.add_parser("init")
    init.add_argument("--lan-ip", required=True)
    init.add_argument("--port", type=port, default=47861)
    init.add_argument("--admin-port", type=port, default=47862)
    init.add_argument("--openssl")
    pair = commands.add_parser("pair")
    pair.add_argument("--clipboard", action="store_true", required=True)
    commands.add_parser("serve")
    control = commands.add_parser("send")
    control.add_argument("--action", choices=("status", "battery", "apps", "open", "navigate", "screen", *SCREEN_ACTIONS), required=True)
    control.add_argument("--text-stdin", action="store_true")
    control.add_argument("--app")
    control.add_argument("--key", choices=sorted(NAVIGATION))
    control.add_argument("--screen-id")
    control.add_argument("--x", type=int)
    control.add_argument("--y", type=int)
    control.add_argument("--x2", type=int)
    control.add_argument("--y2", type=int)
    control.add_argument("--duration-ms", type=int)
    control.add_argument("--quick", action="store_true")
    args = parser.parse_args()
    try:
        if args.command == "init":
            initialize(args)
        elif args.command == "pair":
            copy_pairing(args)
        elif args.command == "serve":
            run_server(args.state_dir)
        else:
            return send_command(args)
    except KeyboardInterrupt:
        return 0
    except (KeyError, OSError, ValueError, subprocess.SubprocessError) as exc:
        if isinstance(exc, subprocess.SubprocessError):
            print("Relay setup command failed.", file=sys.stderr)
        else:
            print(f"Relay: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
