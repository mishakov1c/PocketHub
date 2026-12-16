"""Disposable HTTPS WebDAV peer for the signed PocketHub CI upgrade fixture.

Host on loopback only. Supply a leaf certificate for IP 10.0.2.2 already trusted
by the disposable emulator. Do not add trust exceptions to PocketHub.
"""
import argparse
import base64
import hmac
import re
import ssl
from pathlib import Path
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.parse import urlsplit
from xml.sax.saxutils import escape

FOLDER = "/fixture/"
EXPECTED = b"Basic " + base64.b64encode(b"ci-user:ci-disposable")
OBJECT = re.compile(r"/fixture/([A-Za-z0-9_.-]{1,200})\Z")
MAX_BYTES = 2 * 1024 * 1024


class FixtureHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *_args):
        pass

    def send(self, code, body=b"", content_type="application/octet-stream"):
        self.send_response(code)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True
        if body:
            self.wfile.write(body)

    def prepare(self):
        seen = self.headers.get("Authorization", "").encode("ascii", "ignore")
        if not hmac.compare_digest(seen, EXPECTED):
            self.send(401)
            return None
        try:
            size = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            size = -1
        if not 0 <= size <= MAX_BYTES:
            self.send(413)
            return None
        self.connection.settimeout(4)
        parsed = urlsplit(self.path)
        if parsed.query or parsed.fragment:
            self.send(400)
            return None
        return parsed.path, self.rfile.read(size) if size else b""

    def do_PROPFIND(self):
        data = self.prepare()
        if data is None:
            return
        if data[0] != FOLDER or self.headers.get("Depth") != "1":
            self.send(404)
            return

        def row(path, collection=False):
            resource = "<d:collection/>" if collection else ""
            return (f"<d:response><d:href>{escape(path)}</d:href><d:propstat>"
                    f"<d:prop><d:resourcetype>{resource}</d:resourcetype></d:prop>"
                    "<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>")

        if self.server.receipts:
            with self.server.receipts.open("a", encoding="ascii") as out:
                out.write("authenticated PROPFIND\n")
        body = ('<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:">'
                + row(FOLDER, True)
                + "".join(row(FOLDER + name) for name in sorted(self.server.objects))
                + "</d:multistatus>")
        self.send(207, body.encode(), "application/xml")

    def object(self):
        data = self.prepare()
        if data is None:
            return None
        match = OBJECT.fullmatch(data[0])
        if match is None or match[1] in (".", ".."):
            self.send(404)
            return None
        return match[1], data[1]

    def do_GET(self):
        item = self.object()
        if item is not None:
            payload = self.server.objects.get(item[0])
            self.send(404) if payload is None else self.send(200, payload, "application/json")

    def do_PUT(self):
        item = self.object()
        if item is None:
            return
        name, body = item
        if self.headers.get("If-None-Match") != "*":
            self.send(400)
        elif name in self.server.objects:
            self.send(412)
        elif len(self.server.objects) >= 128:
            self.send(507)
        else:
            self.server.objects[name] = body
            self.send(201)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--cert", required=True)
    parser.add_argument("--key", required=True)
    parser.add_argument("--port", type=int, default=8843)
    parser.add_argument("--receipts", type=Path)
    parser.add_argument("--seed", type=Path)
    args = parser.parse_args()
    server = HTTPServer(("127.0.0.1", args.port), FixtureHandler)
    server.objects = {} if args.seed is None else {p.name: p.read_bytes() for p in args.seed.glob('ph*.json')}
    server.receipts = args.receipts
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.minimum_version = ssl.TLSVersion.TLSv1_2
    tls.load_cert_chain(args.cert, args.key)
    server.socket = tls.wrap_socket(server.socket, server_side=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
