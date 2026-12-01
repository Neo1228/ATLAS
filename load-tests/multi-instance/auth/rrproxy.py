#!/usr/bin/env python3
# 원본 이관(EXP-118), 이 PR에서 실행하지 않음. 실행 조건은 README.md 참조.
"""Round-robin HTTP reverse proxy for multi-instance experiments (local only).

Usage: rrproxy.py <listen_port> <backend_port> [<backend_port> ...]
Each request goes to the next backend. The response carries X-Backend so a
driver can see which instance served it. X-Forwarded-For sent by the driver is
passed through unchanged (it stands for the client address a real LB would set);
when absent the proxy sets it to the peer address, like the front proxy that
ClientOrigin relies on.
"""
import http.client
import itertools
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

LISTEN = int(sys.argv[1])
BACKENDS = [int(p) for p in sys.argv[2:]]
_cycle = itertools.cycle(range(len(BACKENDS)))
_lock = threading.Lock()
HOP = {"connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade", "te", "trailer"}


def next_backend():
    with _lock:
        return next(_cycle)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def _proxy(self):
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length else None
        pinned = self.headers.get("X-Pin-Backend")
        headers = {k: v for k, v in self.headers.items() if k.lower() not in HOP and k.lower() != "x-pin-backend"}
        if "X-Forwarded-For" not in self.headers:
            headers["X-Forwarded-For"] = self.client_address[0]
        start = next_backend()
        candidates = [int(pinned)] if pinned else BACKENDS[start:] + BACKENDS[:start]
        data, status, out, port = b"no backend", 502, [("Content-Type", "text/plain")], candidates[0]
        for port in candidates:
            conn = http.client.HTTPConnection("127.0.0.1", port, timeout=60)
            try:
                conn.connect()
            except OSError:  # backend not listening (starting or stopped): nothing was sent, try the next one
                conn.close()
                continue
            try:
                conn.request(self.command, self.path, body=body, headers=headers)
                resp = conn.getresponse()
                data = resp.read()
                status = resp.status
                out = [(k, v) for k, v in resp.getheaders() if k.lower() not in HOP and k.lower() != "content-length"]
            except Exception as exc:  # failed after sending: report like an LB would
                data, status, out = ("proxy error: %s" % exc).encode(), 502, [("Content-Type", "text/plain")]
            finally:
                conn.close()
            break
        self.send_response(status)
        for k, v in out:
            self.send_header(k, v)
        self.send_header("X-Backend", str(port))
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    do_GET = do_POST = do_PUT = do_DELETE = do_PATCH = _proxy


class Server(ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 512


if __name__ == "__main__":
    print("rrproxy listening on %d -> %s" % (LISTEN, BACKENDS), flush=True)
    Server(("127.0.0.1", LISTEN), Handler).serve_forever()
