"""EXP-222 로컬 시험 라우터. 요청을 재시도하지 않으며 승인·결제 경로를 만들지 않는다."""
import hashlib
import http.client
import json
import re
import secrets
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import quote
from uuid import UUID


def digest(value):
    return hashlib.sha256(value.encode()).hexdigest()[:16]


def request(port, method, path, headers=None, body=None, timeout=5):
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=timeout)
    try:
        conn.request(method, path, body=body, headers=headers or {})
        response = conn.getresponse()
        return response.status, response.read()
    finally:
        conn.close()


class Events:
    def __init__(self, path):
        self.start = time.monotonic_ns()
        self.lock = threading.Lock()
        self.events = []
        self.file = path.open("x", encoding="utf-8")

    def add(self, kind, **fields):
        with self.lock:
            event = dict(ns=time.monotonic_ns() - self.start, event=kind, **fields)
            self.events.append(event)
            self.file.write(json.dumps(event) + "\n")
            self.file.flush()

    def snapshot(self):
        with self.lock:
            return self.events.copy()


class Router:
    def __init__(self, events):
        self.events = events
        self.key = secrets.token_hex(16)
        self.lock = threading.Lock()
        self.nodes = []
        self.generation = self.counter = 0
        self.buyers = {}
        self.products = {}
        self.orders = {}
        self.local = threading.local()
        self.connections = set()
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.server.router = self
        self.port = self.server.server_port
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()
        for conn in self.connections:
            conn.close()

    def route(self, nodes):
        with self.lock:
            self.nodes = list(nodes)
            self.generation += 1
            self.events.add("route", nodes=[node.name for node in self.nodes], generation=self.generation)

    def reserve(self, session, stage, force=None, hold=None):
        # 같은 downstream 연결이어도 요청 단위로 대상을 다시 선택한다.
        fresh = int(session[1:]) % 2 == 0
        ref, jwt = self.buyers[session]
        seller, sku = self.products[session[0]]
        path = "/api/buyers/" + quote(ref, safe="") + "/cart"
        headers = {"Authorization": "Bearer " + jwt, "Content-Type": "application/json"}
        body = None
        if stage == "cart":
            method, path, body = "PUT", path + "/items/" + seller + "/" + sku, b'{"quantity":1}'
        elif stage == "checkout":
            method, path = "POST", path + "/checkout"
            headers["Idempotency-Key"] = "drain-1337-" + session
        elif stage.startswith("get"):
            method, path = "GET", "/api/checkouts/" + self.orders[session]
        else:
            raise ValueError("invalid stage")
        seq = hold or (session + "_" + stage)
        headers["X-Drain-Seq"] = seq
        begin = time.monotonic_ns()
        with self.lock:
            node = force or self.nodes[self.counter % len(self.nodes)]
            self.counter += 1
            self.events.add("assign", seq=seq, session=session, stage=stage, node=node.name,
                            fresh=fresh, generation=self.generation, queue_ns=time.monotonic_ns() - begin)
        pool = getattr(self.local, "pool", {})
        self.local.pool = pool
        conn = None if fresh else pool.get(node.http)
        reused = conn is not None and conn.sock is not None
        if conn is None:
            conn = http.client.HTTPConnection("127.0.0.1", node.http, timeout=55)
            if not fresh:
                pool[node.http] = conn
                with self.lock:
                    self.connections.add(conn)
        if fresh:
            headers["Connection"] = "close"
        try:
            conn.request(method, path, body=body, headers=headers)
            response = conn.getresponse()
            raw = response.read()
            request_id = response.getheader("X-Request-ID")
            success = response.status == 200
            state, checkout = None, None
            if success and stage != "cart":
                payload = json.loads(raw)
                state = payload["state"]
                value = str(UUID(payload["checkoutId"]))
                if stage == "checkout":
                    self.orders[session] = value
                elif self.orders[session] != value:
                    raise ValueError("checkout mismatch")
                checkout = digest(value)
            self.events.add("received", seq=seq, status=response.status, request_id=request_id,
                            reused=reused, state=state, checkout=checkout, elapsed_ns=time.monotonic_ns() - begin)
            return response.status, state
        except (OSError, http.client.HTTPException, ValueError, KeyError) as ex:
            conn.close()
            self.events.add("loss", seq=seq, reason=type(ex).__name__, elapsed_ns=time.monotonic_ns() - begin)
            return 502, None
        finally:
            if fresh:
                conn.close()


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def do_GET(self):
        router = self.server.router
        match = re.fullmatch(r"/([wm][0-9]{1,4})/(cart|checkout|get[0-9]{1,2})", self.path)
        if not secrets.compare_digest(self.headers.get("X-Drain-Key", ""), router.key) or not match or match[1] not in router.buyers:
            self.send_error(404)
            return
        session, stage = match.groups()
        try:
            status, state = router.reserve(session, stage)
        except KeyError:
            self.send_error(409)
            return
        data = json.dumps({"state": state}).encode()
        try:
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
        except OSError:
            router.events.add("downstream_loss", seq=session + "_" + stage)
