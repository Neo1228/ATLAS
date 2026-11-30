#!/usr/bin/env python3
"""Counting PayPal + BOK ECOS stand-in for the 2-JVM capture re-measurement.

Derived from load-tests/paypal-stub.py (same endpoints, loopback only) and
extended with the two things this measurement needs:

1. POST /v2/payments/authorizations/{id}/capture
   The call the measurement counts. It is idempotent per `PayPal-Request-Id`
   (same request id -> same capture id), like the real provider, but EVERY HTTP
   call is recorded first. Two instances sending the same deterministic request
   id produce two rows, which is exactly the duplicate we count.
2. GET /__stats (and POST /__reset)
   Per-request-id authorize/capture counts plus the raw event list, so the
   driver can report "100 request IDs, N provider calls".

Deterministic latency (no jitter) keeps BEFORE/AFTER comparable:
  PAYPAL_STUB_AUTHORIZE_MS (default 50)  - widens the cross-JVM overlap window
  PAYPAL_STUB_CAPTURE_MS   (default 80)  - keeps the second caller inside it

Endpoints
  POST /v1/oauth2/token
  POST /v2/checkout/orders
  GET  /v2/checkout/orders/{id}
  POST /v2/checkout/orders/{id}/authorize
  POST /v2/payments/authorizations/{id}/capture
  POST /v2/payments/captures/{id}/refund
  GET  /api/StatisticSearch/...   BOK ECOS FX stand-in (fixed 1350 KRW/USD)
  GET  /health | GET /__stats | POST /__reset

Usage: python3 paypal-stub-counting.py --port 18999
"""

import argparse
import json
import os
import socket
import threading
import time
import uuid
from decimal import Decimal, InvalidOperation
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse

AUTHORIZE_MS = int(os.environ.get("PAYPAL_STUB_AUTHORIZE_MS", "50"))
CAPTURE_MS = int(os.environ.get("PAYPAL_STUB_CAPTURE_MS", "80"))
TRACE = os.environ.get("PAYPAL_STUB_TRACE") == "1"

LOCK = threading.Lock()
ORDERS = {}              # orderId -> {amount, currency, status}
ORDER_BY_REFERENCE = {}  # create-order reference_id (owner id) -> orderId
AUTH_BY_ORDER = {}       # orderId -> authId
AUTH_BY_REQUEST = {}     # authorize requestId -> authId
AUTHORIZATIONS = {}      # authId -> {amount, currency, requestId}
CAPTURE_BY_REQUEST = {}  # capture requestId -> captureId
CAPTURE_BY_AUTH = {}     # authId -> captureId
CAPTURES = {}            # captureId -> {amount, currency, authId}
EVENTS = []              # [{phase, requestId, resourceId, ts}]


def _trace(*parts):
    if TRACE:
        print("TRACE", *parts, flush=True)


def _delay(ms):
    if ms > 0:
        time.sleep(ms / 1000.0)


def _amount_of(body):
    """Keep the exact decimal value: the app validates it with BigDecimal."""
    total = Decimal("0")
    currency = "KRW"
    for unit in body.get("purchase_units", []) or []:
        money = unit.get("amount", {}) or {}
        try:
            total += Decimal(str(money.get("value", "0") or "0"))
        except (InvalidOperation, ValueError):
            pass
        currency = money.get("currency_code", currency)
    text = format(total, "f")
    if "." in text:
        text = text.rstrip("0").rstrip(".")
    return (text or "0"), currency


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        if os.environ.get("PAYPAL_STUB_VERBOSE") == "1":
            super().log_message(fmt, *args)

    def _send(self, status, payload):
        body = json.dumps(payload).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _read_body(self):
        # The app's JDK HTTP client sends JSON bodies chunked (no Content-Length).
        if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
            data = b""
            while True:
                line = self.rfile.readline().strip()
                size = int(line.split(b";")[0], 16)
                if size == 0:
                    self.rfile.readline()
                    break
                data += self.rfile.read(size)
                self.rfile.read(2)
            return data
        length = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(length) if length else b""

    def _read_json(self):
        raw = self._read_body()
        if not raw:
            return {}
        try:
            return json.loads(raw)
        except json.JSONDecodeError:
            return {}

    def _request_id(self):
        value = self.headers.get("PayPal-Request-Id")
        return value if value else "NO-REQUEST-ID-" + uuid.uuid4().hex[:8]

    # ---------- POST ----------

    def do_POST(self):
        path = urlparse(self.path).path

        if path == "/v1/oauth2/token":
            self._read_json()
            return self._send(200, {
                "access_token": "stub-access-token",
                "token_type": "Bearer",
                "expires_in": 3600,
            })

        if path == "/__reset":
            with LOCK:
                ORDERS.clear(); ORDER_BY_REFERENCE.clear(); AUTH_BY_ORDER.clear(); AUTH_BY_REQUEST.clear()
                AUTHORIZATIONS.clear(); CAPTURE_BY_REQUEST.clear()
                CAPTURE_BY_AUTH.clear(); CAPTURES.clear(); EVENTS.clear()
            return self._send(200, {"reset": True})

        if path == "/v2/checkout/orders":
            body = self._read_json()
            amount, currency = _amount_of(body)
            units = body.get("purchase_units") or [{}]
            reference = (units[0] or {}).get("reference_id")
            order_id = "STUB-" + uuid.uuid4().hex[:16].upper()
            with LOCK:
                ORDERS[order_id] = {"amount": amount, "currency": currency,
                                    "status": "CREATED"}
                if reference:
                    ORDER_BY_REFERENCE[str(reference)] = order_id
            _trace("create", order_id, amount, currency)
            return self._send(201, {
                "id": order_id,
                "status": "CREATED",
                "links": [
                    {"rel": "approve", "href": "http://127.0.0.1/stub/approve/" + order_id},
                    {"rel": "capture", "href": "http://127.0.0.1/stub/capture/" + order_id},
                ],
            })

        if path.startswith("/v2/checkout/orders/") and path.endswith("/authorize"):
            _delay(AUTHORIZE_MS)
            self._read_json()
            order_id = path.split("/")[4]
            request_id = self._request_id()
            with LOCK:
                order = ORDERS.get(order_id)
            if order is None:
                return self._send(404, {"name": "RESOURCE_NOT_FOUND"})
            with LOCK:
                auth_id = AUTH_BY_REQUEST.get(request_id) or AUTH_BY_ORDER.get(order_id)
                if auth_id is None:
                    auth_id = "AUTH-" + uuid.uuid4().hex[:16].upper()
                AUTH_BY_REQUEST.setdefault(request_id, auth_id)
                AUTH_BY_ORDER.setdefault(order_id, auth_id)
                AUTHORIZATIONS[auth_id] = {"amount": order["amount"],
                                           "currency": order["currency"],
                                           "requestId": request_id}
                EVENTS.append({"phase": "authorize", "requestId": request_id,
                               "resourceId": auth_id,
                               "ts": round(time.time() * 1000)})
            _trace("authorize", request_id, order_id, auth_id)
            return self._send(201, {
                "id": order_id,
                "status": "COMPLETED",
                "purchase_units": [{
                    "payments": {"authorizations": [{
                        "id": auth_id,
                        "status": "CREATED",
                        "expiration_time": "2099-01-01T00:00:00Z",
                        "amount": {"value": str(order["amount"]),
                                   "currency_code": order["currency"]},
                    }]},
                }],
            })

        if path.startswith("/v2/payments/authorizations/") and path.endswith("/capture"):
            _delay(CAPTURE_MS)
            amount = self._read_json().get("amount", {}) or {}
            auth_id = path.split("/")[4]
            request_id = self._request_id()
            with LOCK:
                auth = AUTHORIZATIONS.get(auth_id)
                capture_id = None
                duplicate_owner = False
                if auth is not None:
                    capture_id = CAPTURE_BY_REQUEST.get(request_id)
                    owner = CAPTURE_BY_AUTH.get(auth_id)
                    if capture_id is None and owner is not None:
                        # Real PayPal returns 422 for a different Request-Id on
                        # an already captured authorization. The row is still
                        # recorded, so the duplicate call is counted.
                        duplicate_owner = True
                    if capture_id is None and owner is None:
                        capture_id = "CAP-" + uuid.uuid4().hex[:16].upper()
                        CAPTURE_BY_REQUEST.setdefault(request_id, capture_id)
                        CAPTURE_BY_AUTH[auth_id] = capture_id
                        CAPTURES[capture_id] = {"amount": auth["amount"],
                                                "currency": auth["currency"],
                                                "authId": auth_id}
                    EVENTS.append({"phase": "capture", "requestId": request_id,
                                   "resourceId": capture_id or "REJECTED",
                                   "ts": round(time.time() * 1000)})
            _trace("capture", request_id, auth_id, amount.get("value"),
                   "422" if duplicate_owner else "201", capture_id)
            if auth is None:
                return self._send(404, {"name": "RESOURCE_NOT_FOUND"})
            if duplicate_owner:
                return self._send(422, {"name": "AUTHORIZATION_ALREADY_CAPTURED"})
            return self._send(201, {
                "id": capture_id,
                "status": "COMPLETED",
                "amount": {
                    "value": str(amount.get("value", auth["amount"])),
                    "currency_code": amount.get("currency_code", auth["currency"]),
                },
            })

        if path.startswith("/v2/payments/captures/") and path.endswith("/refund"):
            self._read_json()
            capture_id = path.split("/")[4]
            return self._send(201, {
                "id": "REF-" + uuid.uuid4().hex[:16].upper(),
                "status": "COMPLETED",
                "capture_id": capture_id,
            })

        return self._send(404, {"name": "NOT_IMPLEMENTED", "path": path})

    # ---------- GET ----------

    def do_GET(self):
        path = urlparse(self.path).path

        if path == "/health":
            with LOCK:
                return self._send(200, {"status": "ok",
                                        "orders": len(ORDERS),
                                        "events": len(EVENTS)})

        if path == "/__orders":
            with LOCK:
                return self._send(200, dict(ORDER_BY_REFERENCE))

        if path == "/__stats":
            with LOCK:
                capture_by_request = {}
                authorize_by_request = {}
                for event in EVENTS:
                    if event["phase"] == "capture":
                        target = capture_by_request
                    elif event["phase"] == "authorize":
                        target = authorize_by_request
                    else:
                        continue
                    target[event["requestId"]] = target.get(event["requestId"], 0) + 1
                payload = {
                    "counts": {
                        "capture": sum(capture_by_request.values()),
                        "authorize": sum(authorize_by_request.values()),
                    },
                    "captureByRequest": capture_by_request,
                    "authorizeByRequest": authorize_by_request,
                    "captures": [e for e in EVENTS if e["phase"] == "capture"],
                    "authorizes": [e for e in EVENTS if e["phase"] == "authorize"],
                }
            return self._send(200, payload)

        if path.startswith("/api/StatisticSearch/"):
            today = time.strftime("%Y%m%d", time.gmtime())
            return self._send(200, {
                "StatisticSearch": {
                    "row": [{
                        "TIME": today,
                        "DATA_VALUE": "1350.00",
                        "STAT_CODE": "731Y001",
                        "UNIT_NAME": "1달러",
                    }],
                },
            })

        if path.startswith("/v2/checkout/orders/"):
            order_id = path.split("/")[4]
            with LOCK:
                order = ORDERS.get(order_id)
                auth_id = AUTH_BY_ORDER.get(order_id)
                capture_id = CAPTURE_BY_AUTH.get(auth_id) if auth_id else None
            if order is None:
                return self._send(404, {"name": "RESOURCE_NOT_FOUND"})
            payments = {}
            if auth_id:
                payments["authorizations"] = [{
                    "id": auth_id,
                    "status": "CAPTURED" if capture_id else "CREATED",
                    "expiration_time": "2099-01-01T00:00:00Z",
                    "amount": {"value": str(order["amount"]),
                               "currency_code": order["currency"]},
                }]
            if capture_id:
                payments["captures"] = [{
                    "id": capture_id,
                    "status": "COMPLETED",
                    "amount": {"value": str(order["amount"]),
                               "currency_code": order["currency"]},
                }]
            unit = {"amount": {"value": str(order["amount"]),
                               "currency_code": order["currency"]}}
            if payments:
                unit["payments"] = payments
            status = "APPROVED" if auth_id is None else "COMPLETED"
            _trace("get-order", order_id, status, order["amount"], order["currency"],
                   "auth" if auth_id else "no-auth", "capture" if capture_id else "no-capture")
            return self._send(200, {
                "id": order_id,
                "status": status,
                "purchase_units": [unit],
            })

        return self._send(404, {"name": "NOT_IMPLEMENTED", "path": path})


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=18699)
    args = parser.parse_args()

    servers = []
    ThreadingHTTPServer.address_family = socket.AF_INET
    ThreadingHTTPServer.daemon_threads = True
    servers.append(ThreadingHTTPServer(("0.0.0.0", args.port), Handler))
    try:
        ThreadingHTTPServer6 = type("ThreadingHTTPServer6", (ThreadingHTTPServer,), {})
        ThreadingHTTPServer6.address_family = socket.AF_INET6
        v6 = ThreadingHTTPServer6(("::", args.port), Handler)
        threading.Thread(target=v6.serve_forever, daemon=True).start()
        servers.append(v6)
    except OSError:
        pass
    print(f"paypal-stub-counting listening on :{args.port} "
          f"(authorize={AUTHORIZE_MS}ms capture={CAPTURE_MS}ms)", flush=True)
    servers[0].serve_forever()


if __name__ == "__main__":
    main()
