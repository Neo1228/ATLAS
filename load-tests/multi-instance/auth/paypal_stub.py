#!/usr/bin/env python3
# 원본 이관(EXP-118), 이 PR에서 실행하지 않음. 실행 조건은 README.md 참조.
"""Local PayPal Orders v2 / Payments v2 + Frankfurter FX stub (stdlib only, experiment use).

Usage:
  paypal_stub.py [--port 18190] [--authorize-delay-ms N] [--capture-delay-ms N] [--create-delay-ms N]
                 [--get-delay-ms N] [--void-delay-ms N] [--token-delay-ms N] [--jitter-ms N]
                 [--delay-phase after|before] [--krw-rate 1400.00]

What the app's PayPalRestClient calls (atlas-payment/.../provider/paypal/PayPalRestClient.java):
  POST /v1/oauth2/token                           client_credentials (Spring OAuth2 client)
  POST /v2/checkout/orders                        -> PAYER_ACTION_REQUIRED + rel=payer-action link
  GET  /v2/checkout/orders/{id}
  POST /v2/checkout/orders/{id}/authorize         order must be APPROVED
  POST /v2/payments/authorizations/{id}/capture   -> capture COMPLETED (amount echoed)
  POST /v2/payments/authorizations/{id}/void      -> 204
  POST /v2/payments/captures/{id}/refund, GET /v2/payments/refunds/{id}
  POST /v1/notifications/verify-webhook-signature -> SUCCESS
Frankfurter (FrankfurterExchangeRateProvider): GET /v1/latest?base=USD&symbols=KRW

Idempotency: POSTs carrying PayPal-Request-Id are keyed by (operation, request id). A repeat returns the
stored status+body of the first successful (2xx) call without touching state. A repeat that arrives while
the first is still running waits for it (per-key lock) and then gets the same response. 4xx/5xx are not
stored, so a retry after a rejection is evaluated again. (Real PayPal's exact behaviour for in-flight
duplicates and for stored errors is not verified here.)

Buyer approval (what the PayPal page would do):
  GET  /checkoutnow?token={orderId}   approves and 302-redirects to return_url?token=..&PayerID=..
  POST /__stub/approve/{orderId}      approves, returns {"order_id","status","return_url"}
Control:
  GET  /__stub/config, POST /__stub/config {"capture_delay_ms":500,"jitter_ms":50,"delay_phase":"before"}
  GET  /__stub/stats[?detail=1]   per operation: total, distinct_request_ids, replays, inflight_waits, statuses
  POST /__stub/reset[?all=1]      clears counters (all=1 also clears orders/authorizations/captures/cache)
  GET  /__stub/orders/{id}        raw stub order state
"""
import argparse
import json
import random
import threading
import time
import uuid
from collections import defaultdict
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlencode, urlparse

OPS = ("token", "create", "get", "authorize", "capture", "void", "refund", "get_refund", "verify_webhook", "fx")

CONFIG_LOCK = threading.Lock()
CONFIG = {
    "token_delay_ms": 0, "create_delay_ms": 0, "get_delay_ms": 0, "authorize_delay_ms": 0,
    "capture_delay_ms": 0, "void_delay_ms": 0, "refund_delay_ms": 0, "fx_delay_ms": 0,
    "jitter_ms": 0,
    # after: state change happens first, then the response is delayed (provider did it, reply is slow).
    # before: wait first, then change state and reply.
    "delay_phase": "after",
    "krw_rate": "1400.00",
}

STATE = threading.RLock()
ORDERS = {}          # order_id -> dict
AUTHS = {}           # authorization_id -> order_id
CAPTURES = {}        # capture_id -> order_id
REFUNDS = {}         # refund_id -> dict
IDEM = {}            # (op, request_id) -> (status, body)
KEY_LOCKS = defaultdict(threading.Lock)
KEY_LOCKS_GUARD = threading.Lock()

STATS_LOCK = threading.Lock()


def _new_stats():
    return {op: {"total": 0, "replays": 0, "inflight_waits": 0, "statuses": defaultdict(int),
                 "request_ids": defaultdict(int)} for op in OPS}


STATS = _new_stats()
PORT = 18190


def now_iso(delta=timedelta()):
    return (datetime.now(timezone.utc) + delta).strftime("%Y-%m-%dT%H:%M:%SZ")


def new_id(prefix):
    return prefix + uuid.uuid4().hex[:15].upper()


def record(op, status, request_id=None, replay=False, waited=False):
    with STATS_LOCK:
        s = STATS[op]
        s["total"] += 1
        s["statuses"][str(status)] += 1
        if request_id:
            s["request_ids"][request_id] += 1
        if replay:
            s["replays"] += 1
        if waited:
            s["inflight_waits"] += 1


def stats_view(detail):
    with STATS_LOCK:
        out = {}
        for op, s in STATS.items():
            row = {"total": s["total"], "distinct_request_ids": len(s["request_ids"]),
                   "replays": s["replays"], "inflight_waits": s["inflight_waits"],
                   "statuses": dict(s["statuses"])}
            if detail:
                row["per_request_id"] = dict(s["request_ids"])
            out[op] = row
    with STATE:
        out["_state"] = {"orders": len(ORDERS), "authorizations": len(AUTHS), "captures": len(CAPTURES)}
    return out


def delay(op):
    with CONFIG_LOCK:
        base = int(CONFIG.get(op + "_delay_ms", 0) or 0)
        jitter = int(CONFIG.get("jitter_ms", 0) or 0)
    total = base + (random.uniform(0, jitter) if jitter > 0 else 0)
    if total > 0:
        time.sleep(total / 1000.0)


def delay_phase():
    with CONFIG_LOCK:
        return CONFIG.get("delay_phase", "after")


def error(status, name, issue, message=None):
    return status, {"name": name, "message": message or issue, "debug_id": uuid.uuid4().hex[:13],
                    "details": [{"issue": issue, "description": message or issue}]}


def unprocessable(issue):
    return error(422, "UNPROCESSABLE_ENTITY", issue)


def not_found():
    return error(404, "RESOURCE_NOT_FOUND", "INVALID_RESOURCE_ID")


# ---- PayPal representations -------------------------------------------------------------

def auth_repr(order):
    a = order["authorization"]
    return {"id": a["id"], "status": a["status"], "amount": dict(order["amount"]),
            "expiration_time": a["expiration_time"], "create_time": a["create_time"],
            "update_time": a["update_time"],
            "links": [{"href": f"http://127.0.0.1:{PORT}/v2/payments/authorizations/{a['id']}",
                       "rel": "self", "method": "GET"}]}


def capture_repr(order):
    c = order["capture"]
    return {"id": c["id"], "status": c["status"], "amount": dict(c["amount"]), "final_capture": True,
            "create_time": c["create_time"], "update_time": c["create_time"],
            "supplementary_data": {"related_ids": {"order_id": order["id"],
                                                    "authorization_id": order["authorization"]["id"]}},
            "links": [{"href": f"http://127.0.0.1:{PORT}/v2/payments/captures/{c['id']}",
                       "rel": "self", "method": "GET"}]}


def order_repr(order):
    unit = {"reference_id": order["reference_id"], "amount": dict(order["amount"])}
    payments = {}
    if order["authorization"]:
        payments["authorizations"] = [auth_repr(order)]
    if order["capture"]:
        payments["captures"] = [capture_repr(order)]
    if payments:
        unit["payments"] = payments
    links = [{"href": f"http://127.0.0.1:{PORT}/v2/checkout/orders/{order['id']}", "rel": "self",
              "method": "GET"}]
    if order["status"] in ("CREATED", "PAYER_ACTION_REQUIRED"):
        links.append({"href": f"http://127.0.0.1:{PORT}/checkoutnow?token={order['id']}",
                      "rel": "payer-action", "method": "GET"})
    body = {"id": order["id"], "intent": "AUTHORIZE", "status": order["status"], "purchase_units": [unit],
            "create_time": order["create_time"], "links": links}
    if order["status"] != "PAYER_ACTION_REQUIRED":
        body["payer"] = {"payer_id": "STUBPAYER0001", "email_address": "buyer@example.test"}
    return body


# ---- operations (called with STATE held) ---------------------------------------------------

def op_create(body):
    try:
        unit = body["purchase_units"][0]
        amount = unit["amount"]
        exp = body.get("payment_source", {}).get("paypal", {}).get("experience_context", {})
        float(amount["value"])
    except (KeyError, IndexError, TypeError, ValueError, AttributeError):
        return error(400, "INVALID_REQUEST", "MISSING_REQUIRED_PARAMETER")
    oid = new_id("5O")
    ORDERS[oid] = {"id": oid, "status": "PAYER_ACTION_REQUIRED", "reference_id": unit.get("reference_id", "default"),
                   "amount": {"currency_code": amount["currency_code"], "value": amount["value"]},
                   "return_url": exp.get("return_url"), "cancel_url": exp.get("cancel_url"),
                   "authorization": None, "capture": None, "create_time": now_iso()}
    return 200, order_repr(ORDERS[oid])


def op_authorize(order_id):
    order = ORDERS.get(order_id)
    if order is None:
        return not_found()
    if order["authorization"] is not None:
        return unprocessable("ORDER_ALREADY_AUTHORIZED")
    if order["status"] != "APPROVED":
        return unprocessable("ORDER_NOT_APPROVED")
    ts = now_iso()
    order["authorization"] = {"id": new_id("AU"), "status": "CREATED", "create_time": ts, "update_time": ts,
                              "expiration_time": now_iso(timedelta(days=29))}
    order["status"] = "COMPLETED"
    AUTHS[order["authorization"]["id"]] = order_id
    return 201, order_repr(order)


def op_capture(auth_id, body):
    order = ORDERS.get(AUTHS.get(auth_id))
    if order is None:
        return not_found()
    a = order["authorization"]
    if a["status"] == "CAPTURED":
        return unprocessable("AUTHORIZATION_ALREADY_CAPTURED")
    if a["status"] == "VOIDED":
        return unprocessable("AUTHORIZATION_VOIDED")
    amount = (body or {}).get("amount") or order["amount"]
    ts = now_iso()
    order["capture"] = {"id": new_id("CA"), "status": "COMPLETED", "create_time": ts,
                        "amount": {"currency_code": amount.get("currency_code", order["amount"]["currency_code"]),
                                   "value": amount.get("value", order["amount"]["value"])}}
    a["status"] = "CAPTURED"
    a["update_time"] = ts
    CAPTURES[order["capture"]["id"]] = order["id"]
    return 201, capture_repr(order)


def op_void(auth_id):
    order = ORDERS.get(AUTHS.get(auth_id))
    if order is None:
        return not_found()
    a = order["authorization"]
    if a["status"] == "VOIDED":
        return unprocessable("PREVIOUSLY_VOIDED")
    if a["status"] == "CAPTURED":
        return unprocessable("AUTHORIZATION_ALREADY_CAPTURED")
    a["status"] = "VOIDED"
    a["update_time"] = now_iso()
    order["status"] = "VOIDED"
    return 204, None


def op_refund(capture_id, body):
    order = ORDERS.get(CAPTURES.get(capture_id))
    if order is None:
        return not_found()
    amount = (body or {}).get("amount") or order["capture"]["amount"]
    rid = new_id("RF")
    REFUNDS[rid] = {"id": rid, "status": "COMPLETED", "amount": {"currency_code": amount["currency_code"],
                                                                "value": amount["value"]}}
    order["capture"]["status"] = "REFUNDED"
    return 201, dict(REFUNDS[rid])


def approve(order_id):
    with STATE:
        order = ORDERS.get(order_id)
        if order is None:
            return None
        if order["status"] in ("CREATED", "PAYER_ACTION_REQUIRED"):
            order["status"] = "APPROVED"
        return order


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def _send(self, status, body=None, headers=()):
        data = b"" if body is None else json.dumps(body).encode()
        self.send_response(status)
        if body is not None:
            self.send_header("Content-Type", "application/json")
        for k, v in headers:
            self.send_header(k, v)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        if data:
            self.wfile.write(data)

    def _body(self):
        # Spring's JdkClientHttpRequestFactory may stream the body with Transfer-Encoding: chunked.
        if "chunked" in (self.headers.get("Transfer-Encoding") or "").lower():
            chunks = []
            while True:
                size = int(self.rfile.readline().split(b";")[0].strip() or b"0", 16)
                if size == 0:
                    while self.rfile.readline() not in (b"\r\n", b"\n", b""):
                        pass
                    break
                chunks.append(self.rfile.read(size))
                self.rfile.readline()
            raw = b"".join(chunks)
        else:
            length = int(self.headers.get("Content-Length") or 0)
            raw = self.rfile.read(length) if length else b""
        if not raw:
            return {}
        ctype = self.headers.get("Content-Type", "")
        if "json" in ctype:
            try:
                return json.loads(raw)
            except ValueError:
                return None
        return {k: v[0] for k, v in parse_qs(raw.decode()).items()}

    def _bearer_ok(self):
        return (self.headers.get("Authorization") or "").startswith("Bearer ")

    def _idempotent(self, op, run):
        """Run a mutating PayPal call with PayPal-Request-Id semantics and configured delay."""
        rid = self.headers.get("PayPal-Request-Id")
        if not rid:
            status, body = self._timed(op, run)
            record(op, status)
            return self._send(status, body)
        key = (op, rid)
        with KEY_LOCKS_GUARD:
            lock = KEY_LOCKS[key]
        waited = not lock.acquire(blocking=False)
        if waited:
            lock.acquire()
        try:
            cached = IDEM.get(key)
            if cached is not None:
                record(op, cached[0], rid, replay=True, waited=waited)
                return self._send(*cached)
            status, body = self._timed(op, run)
            if 200 <= status < 300:
                IDEM[key] = (status, body)
            record(op, status, rid, waited=waited)
        finally:
            lock.release()
        return self._send(status, body)

    def _timed(self, op, run):
        phase = delay_phase()
        if phase == "before":
            delay(op)
        with STATE:
            result = run()
        if phase != "before":
            delay(op)
        return result

    # ---- routing ----
    def do_GET(self):
        url = urlparse(self.path)
        parts = [p for p in url.path.split("/") if p]
        q = parse_qs(url.query)
        if url.path == "/v1/latest":
            delay("fx")
            record("fx", 200)
            with CONFIG_LOCK:
                rate = CONFIG["krw_rate"]
            return self._send(200, {"amount": 1.0, "base": "USD",
                                    "date": datetime.now(timezone.utc).date().isoformat(),
                                    "rates": {"KRW": float(rate)}})
        if url.path == "/checkoutnow":
            oid = (q.get("token") or [""])[0]
            order = approve(oid)
            if order is None:
                return self._send(404, {"error": "unknown order"})
            target = order["return_url"] or ""
            sep = "&" if "?" in target else "?"
            loc = target + sep + urlencode({"token": oid, "PayerID": "STUBPAYER0001"})
            return self._send(302, {"redirect": loc}, [("Location", loc)])
        if parts[:2] == ["__stub", "config"]:
            with CONFIG_LOCK:
                return self._send(200, dict(CONFIG))
        if parts[:2] == ["__stub", "stats"]:
            return self._send(200, stats_view(bool(q.get("detail"))))
        if len(parts) == 3 and parts[:2] == ["__stub", "orders"]:
            with STATE:
                order = ORDERS.get(parts[2])
                return self._send(200, order) if order else self._send(404, {"error": "unknown order"})
        if not self._bearer_ok():
            return self._send(*error(401, "AUTHENTICATION_FAILURE", "INVALID_TOKEN"))
        if len(parts) == 4 and parts[:3] == ["v2", "checkout", "orders"]:
            delay("get")
            with STATE:
                order = ORDERS.get(parts[3])
                status, body = (200, order_repr(order)) if order else not_found()
            record("get", status)
            return self._send(status, body)
        if len(parts) == 4 and parts[:3] == ["v2", "payments", "authorizations"]:
            with STATE:
                order = ORDERS.get(AUTHS.get(parts[3]))
                return self._send(200, auth_repr(order)) if order else self._send(*not_found())
        if len(parts) == 4 and parts[:3] == ["v2", "payments", "captures"]:
            with STATE:
                order = ORDERS.get(CAPTURES.get(parts[3]))
                return self._send(200, capture_repr(order)) if order else self._send(*not_found())
        if len(parts) == 4 and parts[:3] == ["v2", "payments", "refunds"]:
            with STATE:
                refund = REFUNDS.get(parts[3])
                status, body = (200, dict(refund)) if refund else not_found()
            record("get_refund", status)
            return self._send(status, body)
        return self._send(404, {"error": "no route", "path": url.path})

    def do_POST(self):
        url = urlparse(self.path)
        parts = [p for p in url.path.split("/") if p]
        q = parse_qs(url.query)
        body = self._body()
        if parts[:1] == ["__stub"]:
            return self._control(parts, q, body)
        if url.path == "/v1/oauth2/token":
            delay("token")
            if not (self.headers.get("Authorization") or "").startswith("Basic ") \
                    or (body or {}).get("grant_type") != "client_credentials":
                record("token", 401)
                return self._send(401, {"error": "invalid_client", "error_description": "Client Authentication failed"})
            record("token", 200)
            return self._send(200, {"scope": "https://uri.paypal.com/services/payments/payment",
                                    "access_token": "A21AA" + uuid.uuid4().hex, "token_type": "Bearer",
                                    "app_id": "APP-STUB", "expires_in": 32400, "nonce": uuid.uuid4().hex})
        if not self._bearer_ok():
            return self._send(*error(401, "AUTHENTICATION_FAILURE", "INVALID_TOKEN"))
        if body is None:
            return self._send(*error(400, "INVALID_REQUEST", "MALFORMED_REQUEST_JSON"))
        if url.path == "/v2/checkout/orders":
            return self._idempotent("create", lambda: op_create(body))
        if len(parts) == 5 and parts[:3] == ["v2", "checkout", "orders"] and parts[4] == "authorize":
            return self._idempotent("authorize", lambda: op_authorize(parts[3]))
        if len(parts) == 5 and parts[:3] == ["v2", "payments", "authorizations"] and parts[4] == "capture":
            return self._idempotent("capture", lambda: op_capture(parts[3], body))
        if len(parts) == 5 and parts[:3] == ["v2", "payments", "authorizations"] and parts[4] == "void":
            return self._idempotent("void", lambda: op_void(parts[3]))
        if len(parts) == 5 and parts[:3] == ["v2", "payments", "captures"] and parts[4] == "refund":
            return self._idempotent("refund", lambda: op_refund(parts[3], body))
        if url.path == "/v1/notifications/verify-webhook-signature":
            record("verify_webhook", 200)
            return self._send(200, {"verification_status": "SUCCESS"})
        return self._send(404, {"error": "no route", "path": url.path})

    def _control(self, parts, q, body):
        global STATS
        if parts[1:2] == ["config"]:
            if not isinstance(body, dict):
                return self._send(400, {"error": "JSON object required"})
            with CONFIG_LOCK:
                for k, v in body.items():
                    if k not in CONFIG:
                        return self._send(400, {"error": "unknown key " + k, "keys": sorted(CONFIG)})
                    if k == "delay_phase" and v not in ("before", "after"):
                        return self._send(400, {"error": "delay_phase must be before|after"})
                    CONFIG[k] = v
                return self._send(200, dict(CONFIG))
        if parts[1:2] == ["reset"]:
            with STATS_LOCK:
                STATS = _new_stats()
            if q.get("all"):
                with STATE:
                    ORDERS.clear(); AUTHS.clear(); CAPTURES.clear(); REFUNDS.clear(); IDEM.clear()
                with KEY_LOCKS_GUARD:
                    KEY_LOCKS.clear()
            return self._send(200, {"reset": "all" if q.get("all") else "stats"})
        if len(parts) == 3 and parts[1] == "approve":
            order = approve(parts[2])
            if order is None:
                return self._send(404, {"error": "unknown order"})
            return self._send(200, {"order_id": order["id"], "status": order["status"],
                                    "return_url": order["return_url"]})
        return self._send(404, {"error": "no control route"})


class Server(ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 512


def main():
    global PORT
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--port", type=int, default=18190)
    for op in ("token", "create", "get", "authorize", "capture", "void", "refund", "fx"):
        p.add_argument(f"--{op}-delay-ms", type=int, default=0)
    p.add_argument("--jitter-ms", type=int, default=0)
    p.add_argument("--delay-phase", choices=("after", "before"), default="after")
    p.add_argument("--krw-rate", default="1400.00")
    a = p.parse_args()
    PORT = a.port
    for op in ("token", "create", "get", "authorize", "capture", "void", "refund", "fx"):
        CONFIG[f"{op}_delay_ms"] = getattr(a, f"{op}_delay_ms")
    CONFIG.update(jitter_ms=a.jitter_ms, delay_phase=a.delay_phase, krw_rate=a.krw_rate)
    print(f"paypal_stub listening on 127.0.0.1:{PORT} config={json.dumps(CONFIG)}", flush=True)
    Server(("127.0.0.1", PORT), Handler).serve_forever()


if __name__ == "__main__":
    main()
