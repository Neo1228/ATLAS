#!/usr/bin/env python3
"""PayPal + BOK ECOS stand-in with an injectable fault mode.

Derived from load-tests/multi-instance/paypal-stub-counting.py. The payment
endpoints and the per-`PayPal-Request-Id` idempotency are unchanged; what is
added is a small admin surface the fault matrix drives:

  POST /__admin/fault  {"mode":"none|timeout|5xx", "phases":["authorize","capture"],
                        "delayMs":12000, "status":500, "probability":1.0}
  GET  /__admin/fault
  GET  /__stats        per-request-id call counts, money effects, injected faults
  POST /__reset        clears orders, counts and the fault mode

`timeout` sleeps `delayMs` before answering 504 so the application's PayPal read
timeout fires; `5xx` answers `status` immediately with a PayPal-shaped error.
Only provider phases receive the fault: the buyer database is not touched.

The stub is single-host and idempotent per request id like the real provider; a
second capture call with the same `PayPal-Request-Id` returns the same capture
id, while a second call with a different request id on a captured authorization
returns 422. Every HTTP call is counted before idempotency is applied, so a
duplicate call is visible even when the provider absorbs it.

Usage: python3 paypal_stub.py --port 18799
"""

import argparse
import json
import os
import threading
import time
import uuid
from decimal import Decimal
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse

AUTHORIZE_MS = int(os.environ.get("PAYPAL_STUB_AUTHORIZE_MS", "20"))
CAPTURE_MS = int(os.environ.get("PAYPAL_STUB_CAPTURE_MS", "20"))
MAX_EVENTS = 20000

LOCK = threading.Lock()
ORDERS = {}
ORDER_BY_REFERENCE = {}
AUTH_BY_ORDER = {}
AUTH_BY_REQUEST = {}
AUTHORIZATIONS = {}
CAPTURE_BY_REQUEST = {}
CAPTURE_BY_AUTH = {}
CAPTURES = {}
EVENTS = []
FAULT = {"mode": "none", "phases": ["authorize", "capture"], "delayMs": 12000,
         "status": 500, "probability": 1.0}
INJECTED = 0


def _delay(ms):
    if ms > 0:
        time.sleep(ms / 1000.0)


def _amount_of(body):
    units = body.get("purchase_units") or [{}]
    amount = (units[0] or {}).get("amount") or {}
    return Decimal(str(amount.get("value", "0"))), amount.get("currency_code", "KRW")


def _record(phase, request_id, resource_id, outcome="ok"):
    global INJECTED
    with LOCK:
        if len(EVENTS) < MAX_EVENTS:
            EVENTS.append({"phase": phase, "requestId": request_id,
                           "resourceId": resource_id, "outcome": outcome,
                           "ts": round(time.time() * 1000)})


def _fault_for(phase):
    with LOCK:
        if FAULT["mode"] == "none" or phase not in FAULT["phases"]:
            return None
        return dict(FAULT)


def _inject(phase, request_id):
    """Returns an HTTP status to answer with, or None when the call proceeds."""
    global INJECTED
    fault = _fault_for(phase)
    if fault is None:
        return None
    with LOCK:
        INJECTED += 1
    if fault["mode"] == "timeout":
        _record(phase, request_id, "TIMEOUT", "timeout")
        _delay(int(fault.get("delayMs", 12000)))
        return 504
    if fault["mode"] == "5xx":
        _record(phase, request_id, "INJECTED_5XX", "5xx")
        return int(fault.get("status", 500))
    return None


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        if os.environ.get("PAYPAL_STUB_TRACE") == "1":
            print(fmt % args, flush=True)

    def _send(self, status, payload):
        raw = json.dumps(payload).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        try:
            self.wfile.write(raw)
        except BrokenPipeError:
            pass

    def _read_body(self):
        # Spring's RestClient sends the create-order body with chunked transfer
        # encoding (no Content-Length). Reading only Content-Length made the stub
        # store amount 0 and the app reject the approval as an amount mismatch.
        if "chunked" in (self.headers.get("Transfer-Encoding") or "").lower():
            chunks = []
            while True:
                line = self.rfile.readline().strip()
                size = int(line.split(b";")[0] or b"0", 16)
                if size == 0:
                    self.rfile.readline()
                    break
                chunks.append(self.rfile.read(size))
                self.rfile.read(2)
            return b"".join(chunks)
        length = int(self.headers.get("Content-Length", "0") or 0)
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
        return self.headers.get("PayPal-Request-Id") or ("STUB-REQ-" + uuid.uuid4().hex[:16].upper())

    # ---------------------------------------------------------------- POST --
    def do_POST(self):
        global INJECTED
        path = urlparse(self.path).path

        if path == "/v1/oauth2/token":
            self._read_body()
            return self._send(200, {"access_token": "stub-access-token",
                                    "token_type": "Bearer", "expires_in": 3600})

        if path == "/__reset":
            with LOCK:
                INJECTED = 0
                ORDERS.clear(); ORDER_BY_REFERENCE.clear(); AUTH_BY_ORDER.clear()
                AUTH_BY_REQUEST.clear(); AUTHORIZATIONS.clear(); CAPTURE_BY_REQUEST.clear()
                CAPTURE_BY_AUTH.clear(); CAPTURES.clear(); EVENTS.clear()
                FAULT.clear()
                FAULT.update({"mode": "none", "phases": ["authorize", "capture"],
                              "delayMs": 12000, "status": 500, "probability": 1.0})
            return self._send(200, {"reset": True})

        if path == "/__admin/fault":
            body = self._read_json()
            mode = body.get("mode", "none")
            if mode not in ("none", "timeout", "5xx"):
                return self._send(400, {"error": "mode must be none, timeout or 5xx"})
            with LOCK:
                FAULT.update({
                    "mode": mode,
                    "phases": body.get("phases", ["authorize", "capture"]),
                    "delayMs": int(body.get("delayMs", 12000)),
                    "status": int(body.get("status", 500)),
                    "probability": float(body.get("probability", 1.0)),
                })
                return self._send(200, dict(FAULT))

        if path == "/v2/checkout/orders":
            body = self._read_json()
            status = _inject("create", self._request_id())
            if status:
                return self._send(status, {"name": "INTERNAL_SERVER_ERROR",
                                           "message": "injected provider fault"})
            amount, currency = _amount_of(body)
            units = body.get("purchase_units") or [{}]
            reference = (units[0] or {}).get("reference_id")
            order_id = "STUB-" + uuid.uuid4().hex[:16].upper()
            with LOCK:
                ORDERS[order_id] = {"amount": amount, "currency": currency, "status": "CREATED"}
                if reference:
                    ORDER_BY_REFERENCE[str(reference)] = order_id
            _record("create", self._request_id(), order_id)
            return self._send(201, {
                "id": order_id,
                "status": "CREATED",
                "links": [
                    {"rel": "approve", "href": "http://127.0.0.1/stub/approve/" + order_id},
                    {"rel": "capture", "href": "http://127.0.0.1/stub/capture/" + order_id},
                ],
            })

        if path.startswith("/v2/checkout/orders/") and path.endswith("/authorize"):
            order_id = path.split("/")[4]
            request_id = self._request_id()
            self._read_body()
            status = _inject("authorize", request_id)
            if status:
                return self._send(status, {"name": "INTERNAL_SERVER_ERROR",
                                           "message": "injected provider fault"})
            _delay(AUTHORIZE_MS)
            with LOCK:
                order = ORDERS.get(order_id)
            if order is None:
                _record("authorize", request_id, "NOT_FOUND", "404")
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
            _record("authorize", request_id, auth_id)
            return self._send(201, {
                "id": order_id,
                "status": "COMPLETED",
                "purchase_units": [{"payments": {"authorizations": [{
                    "id": auth_id,
                    "status": "CREATED",
                    "expiration_time": "2099-01-01T00:00:00Z",
                    "amount": {"value": str(order["amount"]),
                               "currency_code": order["currency"]},
                }]}}],
            })

        if path.startswith("/v2/payments/authorizations/") and path.endswith("/capture"):
            auth_id = path.split("/")[4]
            request_id = self._request_id()
            amount = (self._read_json().get("amount") or {})
            status = _inject("capture", request_id)
            if status:
                return self._send(status, {"name": "INTERNAL_SERVER_ERROR",
                                           "message": "injected provider fault"})
            _delay(CAPTURE_MS)
            duplicate_owner = False
            capture_id = None
            with LOCK:
                auth = AUTHORIZATIONS.get(auth_id)
                if auth is not None:
                    capture_id = CAPTURE_BY_REQUEST.get(request_id)
                    owner = CAPTURE_BY_AUTH.get(auth_id)
                    if capture_id is None and owner is not None:
                        duplicate_owner = True
                    if capture_id is None and owner is None:
                        capture_id = "CAP-" + uuid.uuid4().hex[:16].upper()
                        CAPTURE_BY_REQUEST.setdefault(request_id, capture_id)
                        CAPTURE_BY_AUTH[auth_id] = capture_id
                        CAPTURES[capture_id] = {"amount": auth["amount"],
                                                "currency": auth["currency"],
                                                "authId": auth_id}
            _record("capture", request_id, capture_id or "REJECTED",
                    "422" if duplicate_owner else "ok")
            if auth is None:
                return self._send(404, {"name": "RESOURCE_NOT_FOUND"})
            if duplicate_owner:
                return self._send(422, {"name": "AUTHORIZATION_ALREADY_CAPTURED"})
            return self._send(201, {
                "id": capture_id,
                "status": "COMPLETED",
                "amount": {"value": str(amount.get("value", auth["amount"])),
                           "currency_code": amount.get("currency_code", auth["currency"])},
            })

        if path.startswith("/v2/payments/captures/") and path.endswith("/refund"):
            self._read_json()
            capture_id = path.split("/")[4]
            return self._send(201, {"id": "REF-" + uuid.uuid4().hex[:16].upper(),
                                    "status": "COMPLETED", "capture_id": capture_id})

        if path.startswith("/v2/payments/authorizations/") and path.endswith("/void"):
            self._read_json()
            return self._send(204, {})

        return self._send(404, {"name": "NOT_IMPLEMENTED", "path": path})

    # ----------------------------------------------------------------- GET --
    def do_GET(self):
        path = urlparse(self.path).path

        if path == "/health":
            with LOCK:
                return self._send(200, {"status": "ok", "orders": len(ORDERS),
                                        "events": len(EVENTS)})

        if path == "/__admin/fault":
            with LOCK:
                return self._send(200, dict(FAULT))

        if path == "/__orders":
            with LOCK:
                return self._send(200, dict(ORDER_BY_REFERENCE))

        if path == "/__stats":
            with LOCK:
                capture_by_request = {}
                authorize_by_request = {}
                for event in EVENTS:
                    if event["phase"] == "capture":
                        capture_by_request[event["requestId"]] = \
                            capture_by_request.get(event["requestId"], 0) + 1
                    elif event["phase"] == "authorize":
                        authorize_by_request[event["requestId"]] = \
                            authorize_by_request.get(event["requestId"], 0) + 1
                payload = {
                    "counts": {
                        "capture": sum(capture_by_request.values()),
                        "authorize": sum(authorize_by_request.values()),
                        "injected": INJECTED,
                    },
                    "captureByRequest": capture_by_request,
                    "authorizeByRequest": authorize_by_request,
                    "moneyEffects": len(CAPTURES),
                    "capturesByAuth": {k: v for k, v in CAPTURE_BY_AUTH.items()},
                    "deadEvents": len(EVENTS),
                }
            return self._send(200, payload)

        if path.startswith("/api/StatisticSearch/"):
            today = time.strftime("%Y%m%d", time.gmtime())
            return self._send(200, {"StatisticSearch": {"row": [{
                "TIME": today, "DATA_VALUE": "1350.00",
                "STAT_CODE": "731Y001", "UNIT_NAME": "1달러"}]}})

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
                    "id": capture_id, "status": "COMPLETED",
                    "amount": {"value": str(order["amount"]),
                               "currency_code": order["currency"]},
                }]
            unit = {"amount": {"value": str(order["amount"]),
                               "currency_code": order["currency"]}}
            if payments:
                unit["payments"] = payments
            return self._send(200, {
                "id": order_id,
                "status": "APPROVED" if auth_id is None else "COMPLETED",
                "purchase_units": [unit],
            })

        return self._send(404, {"name": "NOT_IMPLEMENTED", "path": path})


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=18799)
    args = parser.parse_args()
    server = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    server.daemon_threads = True
    print(f"paypal stub on 127.0.0.1:{args.port}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
