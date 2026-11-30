#!/usr/bin/env python3
"""Deterministic PayPal stand-in for the payment-failover harness.

Why a private stub instead of load-tests/paypal-stub.py:
  the repository stub implements order create/get, authorize and refund but NOT
  POST /v2/payments/authorizations/{id}/capture, which is the call this harness
  must fence. It also cannot hold a capture request open. This file keeps the
  same four endpoints, adds capture, and adds a control plane:

    POST /_control/hold      {"hold": true|false}
    POST /_control/release   release a held capture request
    GET  /_control/state     counters used by invariants

Money effect model: one capture id per authorization id, returned for every
retry (PayPal-Request-Id idempotency is approximated by authorization id).
Capture HTTP calls are counted, so a duplicate provider *call* is visible but
does not create a second money effect.
"""

import argparse
import json
import threading
import time
import uuid
from datetime import datetime, timedelta, timezone
from decimal import Decimal
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse

LOCK = threading.Lock()
ORDERS = {}
AUTH_INDEX = {}
CAPTURE_CALLS = []
STATE = {"hold": False, "capture_inflight": False}
RELEASE = threading.Event()
RELEASE.set()  # set == no hold


def _now_iso(seconds=3600):
    return (datetime.now(timezone.utc) + timedelta(seconds=seconds)).strftime("%Y-%m-%dT%H:%M:%SZ")


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass

    def _send(self, status, payload):
        body = json.dumps(payload).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _read_body(self):
        if "chunked" in (self.headers.get("Transfer-Encoding") or "").lower():
            chunks = []
            while True:
                line = self.rfile.readline().strip()
                size = int(line.split(b";", 1)[0], 16)
                if size == 0:
                    self.rfile.readline()
                    break
                chunks.append(self.rfile.read(size))
                self.rfile.read(2)
            return b"".join(chunks)
        length = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(length) if length else b""

    def _read_json(self):
        try:
            return json.loads(self._read_body() or b"{}")
        except json.JSONDecodeError:
            return {}

    def do_GET(self):
        path = urlparse(self.path).path
        print("GET", path, flush=True)
        if path == "/health":
            with LOCK:
                return self._send(200, {"status": "ok", "orders": len(ORDERS),
                                        "capture_calls": len(CAPTURE_CALLS)})
        if path == "/_control/state":
            return self._send(200, self._state())
        if path.startswith("/api/StatisticSearch/"):
            # BOK ECOS USD/KRW daily quote. Fixed SYNTHETIC value, not a measurement.
            today = datetime.now(timezone.utc).strftime("%Y%m%d")
            return self._send(200, {"StatisticSearch": {"row": [{
                "TIME": today, "DATA_VALUE": "1350.00", "STAT_CODE": "731Y001",
                "UNIT_NAME": "1달러"}]}})
        if path.startswith("/v2/checkout/orders/"):
            order_id = path.split("/")[4]
            with LOCK:
                order = ORDERS.get(order_id)
                if order is None:
                    return self._send(404, {"name": "RESOURCE_NOT_FOUND"})
                payload = _order_payload(order)
            return self._send(200, payload)
        return self._send(404, {"name": "NOT_IMPLEMENTED", "path": path})

    def do_POST(self):
        path = urlparse(self.path).path
        print("POST", path, flush=True)
        if path == "/v1/oauth2/token":
            self._read_json()
            return self._send(200, {"access_token": "stub-access-token", "token_type": "Bearer",
                                    "expires_in": 3600})
        if path == "/_control/hold":
            body = self._read_json()
            hold = bool(body.get("hold"))
            with LOCK:
                STATE["hold"] = hold
            if hold:
                RELEASE.clear()
            else:
                RELEASE.set()
            return self._send(200, {"hold": hold})
        if path == "/_control/release":
            RELEASE.set()
            with LOCK:
                STATE["hold"] = False
            return self._send(200, {"released": True})
        if path == "/v2/checkout/orders":
            body = self._read_json()
            units = body.get("purchase_units") or [{}]
            amount = (units[0].get("amount") or {})
            order_id = "STUB-" + uuid.uuid4().hex[:16].upper()
            with LOCK:
                ORDERS[order_id] = {
                    "id": order_id,
                    "amount": _normalize_amount(amount.get("value")),
                    "currency": amount.get("currency_code") or "USD",
                    "status": "CREATED",
                    "authorization_id": None,
                    "capture_id": None,
                    "capture_calls": 0,
                }
            return self._send(201, {
                "id": order_id, "status": "CREATED",
                "links": [
                    {"rel": "approve", "href": "http://127.0.0.1/stub/approve?token=" + order_id},
                    {"rel": "capture", "href": "http://127.0.0.1/stub/capture/" + order_id},
                ],
            })
        if path.startswith("/v2/checkout/orders/") and path.endswith("/authorize"):
            order_id = path.split("/")[4]
            with LOCK:
                order = ORDERS.get(order_id)
                if order is None:
                    return self._send(404, {"name": "RESOURCE_NOT_FOUND"})
                if order["authorization_id"] is None:
                    order["authorization_id"] = "AUTH-" + uuid.uuid4().hex[:16].upper()
                    AUTH_INDEX[order["authorization_id"]] = order_id
                order["status"] = "COMPLETED"
                auth_id = order["authorization_id"]
                amount = {"value": order["amount"], "currency_code": order["currency"]}
            return self._send(201, {
                "id": order_id, "status": "COMPLETED",
                "purchase_units": [{"amount": amount, "payments": {"authorizations": [{
                    "id": auth_id, "status": "CREATED", "amount": amount,
                    "expiration_time": _now_iso(3600)}]}}],
            })
        if path.startswith("/v2/payments/authorizations/") and path.endswith("/capture"):
            auth_id = path.split("/")[4]
            request_id = self.headers.get("PayPal-Request-Id")
            with LOCK:
                order_id = AUTH_INDEX.get(auth_id)
                order = ORDERS.get(order_id) if order_id else None
                if order is None:
                    return self._send(404, {"name": "RESOURCE_NOT_FOUND",
                                            "message": "unknown authorization"})
                CAPTURE_CALLS.append({"authorization_id": auth_id, "request_id": request_id,
                                      "at": time.time()})
                STATE["capture_inflight"] = True
            # The fence: a held capture request stays in flight, so the harness can
            # stop the buyer DB while the provider has the request.
            if not RELEASE.wait(timeout=180):
                with LOCK:
                    STATE["capture_inflight"] = False
                return self._send(500, {"name": "INTERNAL_SERVER_ERROR",
                                        "message": "capture hold timed out"})
            with LOCK:
                STATE["capture_inflight"] = False
                if order["capture_id"] is None:
                    order["capture_id"] = "CAP-" + uuid.uuid4().hex[:16].upper()
                order["status"] = "COMPLETED"
                order["capture_calls"] += 1
                amount = {"value": order["amount"], "currency_code": order["currency"]}
                payload = {
                    "id": order["id"], "status": "COMPLETED",
                    "purchase_units": [{"amount": amount, "payments": {
                        "authorizations": [{"id": order["authorization_id"], "status": "CAPTURED",
                                            "amount": amount}],
                        "captures": [{"id": order["capture_id"], "status": "COMPLETED",
                                      "amount": amount}],
                    }}],
                }
            return self._send(201, payload)
        return self._send(404, {"name": "NOT_IMPLEMENTED", "path": path})

    def _state(self):
        with LOCK:
            orders = []
            for order in ORDERS.values():
                orders.append({
                    "order_id": order["id"],
                    "amount": order["amount"],
                    "currency": order["currency"],
                    "authorization_id": order["authorization_id"],
                    "capture_id": order["capture_id"],
                    "capture_calls": order["capture_calls"],
                })
            return {
                "hold": STATE["hold"],
                "capture_inflight": STATE["capture_inflight"],
                "capture_http_calls": len(CAPTURE_CALLS),
                "capture_calls": list(CAPTURE_CALLS),
                "orders": orders,
                "distinct_capture_ids": len({o["capture_id"] for o in orders if o["capture_id"]}),
            }


def _normalize_amount(value):
    if value is None:
        return "0.00"
    try:
        return format(Decimal(str(value)).quantize(Decimal("0.01")), "f")
    except Exception:
        return str(value)


def _order_payload(order):
    amount = {"value": order["amount"], "currency_code": order["currency"]}
    unit = {"amount": amount}
    # Buyer approval is modelled as already granted: before authorize the order
    # reads APPROVED, which is exactly the transition completeApproval expects.
    if order["authorization_id"] is None:
        status = "APPROVED"
    else:
        payments = {"authorizations": [{
            "id": order["authorization_id"],
            "status": "CREATED" if order["capture_id"] is None else "CAPTURED",
            "amount": amount, "expiration_time": _now_iso(3600)}]}
        if order["capture_id"] is not None:
            payments["captures"] = [{
                "id": order["capture_id"], "status": "COMPLETED", "amount": amount}]
        unit["payments"] = payments
        status = "COMPLETED"
    return {"id": order["id"], "status": status,
            "purchase_units": [unit],
            "links": [{"rel": "self", "href": "/v2/checkout/orders/" + order["id"]}]}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=8099)
    parser.add_argument("--host", default="127.0.0.1")
    args = parser.parse_args()
    server = ThreadingHTTPServer((args.host, args.port), Handler)
    print(f"paypal-stub listening on {args.host}:{args.port}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
