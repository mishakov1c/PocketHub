"""Disposable, loopback-only WebDAV fixture. No external storage or credentials."""
import argparse
import base64
import hmac
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import re
import socket
import ssl
import threading
from urllib.parse import quote, unquote, urlsplit
from xml.etree import ElementTree as ET

ROOT = "/sync-lab/"
MAX_OBJECT = 1024 * 1024
MAX_FILES = 256
MAX_DEPTH = 5
MAX_COLLECTIONS = 64
DAV = "{DAV:}"
STAGE = {"reminder-stage-v1", "shopping-stage-v1", "stage", "lists-stage-v1"}
LEAF = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,190}\Z")


class State:
    def __init__(self, ignore_put_condition=False, drop_move_response_once=False):
        self.lock = threading.Lock()
        self.files = {}
        self.dirs = {()}
        self.ignore_put_condition = ignore_put_condition
        self.drop_move_response_once = drop_move_response_once


def safe_path(path):
    value = urlsplit(path)
    if value.scheme or value.netloc or value.query or value.fragment or not value.path.startswith(ROOT):
        return None
    raw = value.path[len(ROOT):]
    if raw.endswith("/"):
        raw = raw[:-1]
    segments = raw.split("/") if raw else []
    if len(segments) > MAX_DEPTH:
        return None
    decoded = []
    for segment in segments:
        try:
            text = unquote(segment, errors="strict")
        except UnicodeError:
            return None
        if not LEAF.fullmatch(text) or text in {".", ".."}:
            return None
        decoded.append(text)
    return tuple(decoded)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.0"

    def setup(self):
        super().setup()
        self.connection.settimeout(5)

    def parse_request(self):
        if not super().parse_request():
            return False
        if self.server.fixture_auth:
            expected = "Basic " + base64.b64encode(b"sync-lab:synthetic-fixture-only").decode("ascii")
            supplied = self.headers.get("Authorization", "")
            if not hmac.compare_digest(supplied.encode("latin1"), expected.encode("ascii")):
                self.send_bytes(401, extra={"WWW-Authenticate": 'Basic realm="synthetic-sync-lab"'})
                return False
        return True

    def log_message(self, *unused):
        # Never retain paths, headers, requests, payloads or client identifiers.
        pass

    def send_bytes(self, status, body=b"", media="application/octet-stream", extra=None):
        # Disposable CI evidence: HTTP methods/status only, no host, credential, path or data.
        if self.server.fixture_auth:
            print("Synthetic DAV " + (self.command if self.command in
                ("GET", "HEAD", "OPTIONS", "PROPFIND", "MKCOL", "PUT", "MOVE") else "OTHER") +
                " " + str(status), flush=True)
        self.send_response(status)
        # This fixture is HTTP/1.0 and deliberately closes each response.
        # Explicit framing prevents optimistic pooled HTTP/1.1 clients from
        # attempting a second request on the already-closed test socket.
        self.send_header("Connection", "close")
        self.close_connection = True
        self.send_header("Content-Type", media)
        self.send_header("Content-Length", str(len(body)))
        for key, value in (extra or {}).items():
            self.send_header(key, value)
        self.end_headers()
        if self.command != "HEAD" and body:
            self.wfile.write(body)

    def parse_path(self):
        try:
            return safe_path(self.path)
        except ValueError:
            return None

    def read_small(self, required=False):
        try:
            raw = self.headers.get("Content-Length")
            size = int(raw) if raw is not None else (None if required else 0)
            if size is None:
                self.send_bytes(411)
                return None
            if size < 0 or size > MAX_OBJECT or self.headers.get("Transfer-Encoding"):
                self.send_bytes(413)
                return None
            data = self.rfile.read(size)
            if len(data) == size:
                return data
        except (ValueError, OSError):
            pass
        self.send_bytes(400)
        return None

    def do_OPTIONS(self):
        self.send_bytes(200, extra={"DAV": "1", "Allow": "OPTIONS, PROPFIND, MKCOL, GET, HEAD, PUT, MOVE"})

    def do_PROPFIND(self):
        key = self.parse_path()
        depth = self.headers.get("Depth", "1")
        if key is None or depth not in ("0", "1"):
            self.send_bytes(400)
            return
        if self.read_small() is None:
            return
        with self.server.state.lock:
            dirs, files = self.server.state.dirs, self.server.state.files
            if key not in dirs and key not in files:
                self.send_bytes(404)
                return
            found = [(key, key in dirs)]
            if depth == "1" and key in dirs:
                found.extend((p, True) for p in dirs if p and p[:-1] == key)
                found.extend((p, False) for p in files if p[:-1] == key)
        body = ET.Element(DAV + "multistatus")
        for path, folder in sorted(found):
            response = ET.SubElement(body, DAV + "response")
            ET.SubElement(response, DAV + "href").text = ROOT + "/".join(map(quote, path)) + (
                "/" if path and folder else "")
            propstat = ET.SubElement(response, DAV + "propstat")
            typ = ET.SubElement(ET.SubElement(propstat, DAV + "prop"), DAV + "resourcetype")
            if folder:
                ET.SubElement(typ, DAV + "collection")
            ET.SubElement(propstat, DAV + "status").text = "HTTP/1.1 200 OK"
        self.send_bytes(207, ET.tostring(body, encoding="utf-8", xml_declaration=True), "application/xml")

    def do_MKCOL(self):
        key = self.parse_path()
        if not key or self.headers.get("Content-Length", "0") != "0":
            self.send_bytes(400)
            return
        state = self.server.state
        with state.lock:
            if key in state.dirs or key in state.files:
                result = 405
            elif key[:-1] not in state.dirs:
                result = 409
            elif len(state.dirs) >= MAX_COLLECTIONS:
                result = 507
            else:
                state.dirs.add(key)
                result = 201
        self.send_bytes(result)

    def do_GET(self):
        key = self.parse_path()
        with self.server.state.lock:
            value = self.server.state.files.get(key)
        self.send_bytes(404 if value is None else 200, b"" if value is None else value)

    do_HEAD = do_GET

    def do_PUT(self):
        key = self.parse_path()
        if not key:
            self.send_bytes(400)
            return
        data = self.read_small(required=True)
        if data is None:
            return
        state = self.server.state
        with state.lock:
            if key[:-1] not in state.dirs or key in state.dirs:
                result = 409
            elif (not state.ignore_put_condition and self.headers.get("If-None-Match") == "*"
                  and key in state.files):
                result = 412
            elif key not in state.files and len(state.files) >= MAX_FILES:
                result = 507
            else:
                state.files[key] = data
                result = 201
        self.send_bytes(result)

    def do_MOVE(self):
        key = self.parse_path()
        try:
            value = urlsplit(self.headers.get("Destination", ""))
            same_authority = value.netloc.lower() == self.headers.get("Host", "").lower()
            target = safe_path(value.path) if (
                value.scheme in ("http", "https") and same_authority
                and not value.query and not value.fragment
            ) else None
        except ValueError:
            target = None
        if (not key or not target or key == target or self.headers.get("Overwrite") != "F"
                or self.headers.get("Content-Length", "0") != "0"):
            self.send_bytes(400)
            return
        state = self.server.state
        drop = False
        with state.lock:
            if key not in state.files:
                result = 404
            elif target[:-1] not in state.dirs:
                result = 409
            elif target in state.files or target in state.dirs:
                result = 412
            else:
                state.files[target] = state.files.pop(key)
                result = 201
                drop = state.drop_move_response_once
                state.drop_move_response_once = False
        if drop:
            self.close_connection = True
            self.connection.shutdown(socket.SHUT_RDWR)
            return
        self.send_bytes(result)


class Server(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, port=8443, state=None, tls=None, fixture_auth=False):
        self.fixture_auth = fixture_auth
        self.state = state or State()
        super().__init__(("127.0.0.1", port), Handler)
        if tls is not None:
            self.socket = tls.wrap_socket(self.socket, server_side=True)

    def handle_error(self, request, client_address):
        # Client disconnects may be intentional; avoid unredacted tracebacks.
        pass


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=8443)
    parser.add_argument("--cert", required=True)
    parser.add_argument("--key", required=True)
    parser.add_argument("--ignore-put-condition", action="store_true")
    parser.add_argument("--drop-move-response-once", action="store_true")
    args = parser.parse_args()
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.minimum_version = ssl.TLSVersion.TLSv1_2
    tls.load_cert_chain(args.cert, args.key)
    with Server(args.port, State(args.ignore_put_condition, args.drop_move_response_once), tls, fixture_auth=True) as server:
        print("Synthetic WebDAV listening on HTTPS loopback port " + str(server.server_port), flush=True)
        server.serve_forever()


if __name__ == "__main__":
    main()
