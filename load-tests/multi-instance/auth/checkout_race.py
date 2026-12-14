#!/usr/bin/env python3
# 원본 이관(EXP-118), 이 PR에서 실행하지 않음. 실행 조건은 README.md 참조.
"""Cart checkout -> PayPal (stub) approval -> two concurrent completions through a round-robin proxy.

Python 3 stdlib only. Migrated copy of the EXP-118 P cell harness; not executed in this PR.
ATLAS_MIA_OUT is the experiment artifact root and per-trial TSV goes to <ATLAS_MIA_OUT>/out/.

  checkout_race.py --base http://127.0.0.1:18100 --trials 20 --mode double-return --settle-seconds 10
  checkout_race.py --base http://127.0.0.1:18100 --trials 20 --mode return-plus-reconcile --offset-ms 50

Setup per run: one seller (+ product + SKU with enough stock) and one buyer per trial, created through the
public API. Email verification is done in the DB (UPDATE user_account SET email_verified_at) because the
experiment has no SMTP; signup only queues the mail in the notification outbox.

Per trial: PUT cart item -> POST cart/checkout -> POST /api/checkouts/{id}/payment -> approve at the stub
(GET payer-action link, read the 302 Location = app return URL) -> two requests released by one barrier:
  double-return          GET /api/checkouts/{id}/payment/return?token=..   x2
  return-plus-reconcile  GET .../payment/return  +  POST /api/checkouts/{id}/reconcile (Idempotency-Key)
After all trials and --settle-seconds, final states are read from the DB.
Output: one JSON summary line on stdout; per-trial TSV under $ATLAS_MIA_OUT/out/.
"""
import os as _os
import sys as _sys
_sys.path.insert(0, _os.path.join(_os.path.dirname(_os.path.abspath(__file__)), '../../lib'))
import atlas_local  # noqa: E402
import argparse
import http.client
import json
import os
import subprocess
import sys
import threading
import time
import uuid
from collections import Counter
from urllib.parse import urlparse, parse_qs

PASSWORD = "mia-local-only-Passw0rd!"
OUT_ROOT = os.environ.get("ATLAS_MIA_OUT") or atlas_local.path("out", "mia")
OUT_DIR = os.path.join(OUT_ROOT, "out")
DOCKER_ENV = dict(os.environ)
if "DOCKER_HOST" not in DOCKER_ENV:
    _sock = os.path.expanduser("~/.colima/default/docker.sock")
    if os.path.exists(_sock):
        DOCKER_ENV["DOCKER_HOST"] = "unix://" + _sock


class Http:
    def __init__(self, base, timeout=60):
        u = urlparse(base)
        self.host, self.port, self.timeout = u.hostname, u.port or 80, timeout

    def call(self, method, path, body=None, token=None, headers=None, xff=None):
        h = {"Accept": "application/json"}
        data = None
        if body is not None:
            data = json.dumps(body).encode()
            h["Content-Type"] = "application/json"
        if token:
            h["Authorization"] = "Bearer " + token
        if xff:
            h["X-Forwarded-For"] = xff
        h.update(headers or {})
        t0 = time.monotonic()
        conn = http.client.HTTPConnection(self.host, self.port, timeout=self.timeout)
        try:
            conn.request(method, path, body=data, headers=h)
            r = conn.getresponse()
            raw = r.read()
            hdr = {k.lower(): v for k, v in r.getheaders()}
            status = r.status
        finally:
            conn.close()
        ms = int((time.monotonic() - t0) * 1000)
        try:
            parsed = json.loads(raw) if raw else None
        except ValueError:
            parsed = raw.decode(errors="replace")[:300]
        return status, hdr, parsed, ms


def expect(resp, ok, what):
    status, _, body, _ = resp
    if status not in ok:
        raise RuntimeError(f"{what}: HTTP {status} {json.dumps(body)[:400] if body is not None else ''}")
    return body


def psql(container, sql):
    out = subprocess.run(["docker", "exec", "-i", container, "psql", "-U", "atlas", "-d", os.environ.get("MIA_DB_NAME", "atlas"),
                          "-v", "ON_ERROR_STOP=1", "-qAt", "-F", "\t", "-c", sql],
                         env=DOCKER_ENV, capture_output=True, text=True, timeout=60)
    if out.returncode != 0:
        raise RuntimeError("psql failed: " + out.stderr.strip())
    return [line.split("\t") for line in out.stdout.splitlines() if line]


def sql_text(value):
    return "'" + str(value).replace("'", "''") + "'"


def account(api, db, email, xff):
    expect(api.call("POST", "/api/auth/signup", {"email": email, "password": PASSWORD}, xff=xff),
           (202,), "signup " + email)
    psql(db, f"UPDATE user_account SET email_verified_at = now(), updated_at = now() "
             f"WHERE email = {sql_text(email)} AND email_verified_at IS NULL")
    body = expect(api.call("POST", "/api/auth/login", {"email": email, "password": PASSWORD}, xff=xff),
                  (200,), "login " + email)
    body = body.get("tokens") or body
    return {"email": email, "token": body["accessToken"], "buyerRef": body["buyerRef"], "xff": xff}


def setup(api, db, run_id, trials, price):
    seller = account(api, db, f"mia-{run_id}-seller@example.test", "10.77.0.1")
    seller_id = expect(api.call("POST", "/api/sellers", token=seller["token"], xff=seller["xff"]),
                       (201,), "seller onboarding")["sellerId"]
    product = expect(api.call("POST", f"/api/sellers/{seller_id}/products",
                              {"name": f"mia-{run_id}", "description": f"multi-instance race {run_id}"},
                              token=seller["token"], xff=seller["xff"]), (201,), "product")
    sku_id = f"mia-{run_id}"
    expect(api.call("POST", f"/api/sellers/{seller_id}/products/{product['productId']}/skus",
                    {"skuId": sku_id, "priceWon": price, "initialStock": trials * 2 + 10},
                    token=seller["token"], xff=seller["xff"]), (201,), "sku")
    buyers = [account(api, db, f"mia-{run_id}-buyer-{i}@example.test", f"10.77.{1 + i // 250}.{1 + i % 250}")
              for i in range(trials)]
    return seller_id, sku_id, buyers


def wait_checkout(api, buyer, checkout_id, states, timeout=15):
    deadline = time.monotonic() + timeout
    while True:
        body = expect(api.call("GET", f"/api/checkouts/{checkout_id}", token=buyer["token"], xff=buyer["xff"]),
                      (200,), "checkout read")
        if body.get("state") in states or time.monotonic() > deadline:
            return body
        time.sleep(0.2)


def prepare_trial(api, stub, run_id, idx, buyer, seller_id, sku_id):
    """Cart -> checkout -> payment -> buyer approval at the stub. Returns (checkout_id, order_id, return_path)."""
    ref = buyer["buyerRef"]
    expect(api.call("PUT", f"/api/buyers/{ref}/cart/items/{seller_id}/{sku_id}", {"quantity": 1},
                    token=buyer["token"], xff=buyer["xff"]), (200, 201, 204), "cart item")
    co = expect(api.call("POST", f"/api/buyers/{ref}/cart/checkout", token=buyer["token"], xff=buyer["xff"],
                         headers={"Idempotency-Key": f"mia-{run_id}-co-{idx}"}), (200, 201), "checkout")
    checkout_id = co["checkoutId"]
    if co.get("state") != "RESERVED":
        co = wait_checkout(api, buyer, checkout_id, ("RESERVED",))
    pay = expect(api.call("POST", f"/api/checkouts/{checkout_id}/payment", token=buyer["token"], xff=buyer["xff"]),
                 (200, 201), "payment submit")
    approval = pay.get("paymentApprovalUrl")
    if not approval or pay.get("paymentState") != "AUTHORIZATION_PENDING":
        raise RuntimeError(f"payment did not await approval: state={pay.get('state')} "
                           f"paymentState={pay.get('paymentState')} approval={approval}")
    order_id = parse_qs(urlparse(approval).query)["token"][0]
    u = urlparse(approval)
    status, hdr, body, _ = stub.call("GET", u.path + "?" + u.query)
    if status != 302 or "location" not in hdr:
        raise RuntimeError(f"stub approval failed: HTTP {status} {body}")
    ret = urlparse(hdr["location"])
    return checkout_id, order_id, ret.path + "?" + ret.query


def fire_pair(api, mode, checkout_id, return_path, buyer, run_id, idx, offset_ms, pins):
    """Release two requests with one barrier; offset_ms delays the second one."""
    reqs = [("GET", return_path, None, {})]
    if mode == "double-return":
        reqs.append(("GET", return_path, None, {}))
    else:
        reqs.append(("POST", f"/api/checkouts/{checkout_id}/reconcile", buyer["token"],
                     {"Idempotency-Key": f"mia-{run_id}-rc-{idx}"}))
    barrier = threading.Barrier(len(reqs))
    results = [None] * len(reqs)

    def worker(i):
        method, path, token, headers = reqs[i]
        if pins:
            headers = dict(headers, **{"X-Pin-Backend": str(pins[i % len(pins)])})
        barrier.wait()
        if i == 1 and offset_ms > 0:
            time.sleep(offset_ms / 1000.0)
        try:
            status, hdr, body, ms = api.call(method, path, token=token, headers=headers, xff=buyer["xff"])
            state = body.get("state") if isinstance(body, dict) else None
            pstate = body.get("paymentState") if isinstance(body, dict) else None
            code = body.get("code") if isinstance(body, dict) else None
            results[i] = {"status": status, "backend": hdr.get("x-backend"), "ms": ms, "state": state,
                          "payment_state": pstate, "code": code}
        except Exception as exc:  # timeouts / resets are results, not driver failures
            results[i] = {"status": "ERR", "backend": None, "ms": None, "state": None, "payment_state": None,
                          "code": type(exc).__name__}

    threads = [threading.Thread(target=worker, args=(i,)) for i in range(len(reqs))]
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    return results


def final_states(db, checkout_ids):
    ids = ",".join(sql_text(c) + "::uuid" for c in checkout_ids)
    rows = psql(db, f"""
        SELECT c.checkout_id, c.state,
               coalesce((SELECT string_agg(o.state, ',' ORDER BY o.state) FROM purchase_order o
                         WHERE o.checkout_id = c.checkout_id), ''),
               coalesce((SELECT string_agg(a.state || '/' || a.payment_phase, ',' ORDER BY a.attempt_id)
                         FROM payment_attempt a WHERE a.checkout_id = c.checkout_id), ''),
               coalesce((SELECT string_agg(coalesce(a.capture_request_id, ''), ',' ORDER BY a.attempt_id)
                         FROM payment_attempt a WHERE a.checkout_id = c.checkout_id), ''),
               coalesce((SELECT string_agg(coalesce(a.provider_capture_id, '-'), ',' ORDER BY a.attempt_id)
                         FROM payment_attempt a WHERE a.checkout_id = c.checkout_id), ''),
               coalesce((SELECT string_agg(coalesce(a.authorization_request_id, ''), ',' ORDER BY a.attempt_id)
                         FROM payment_attempt a WHERE a.checkout_id = c.checkout_id), '')
        FROM buyer_checkout c WHERE c.checkout_id IN ({ids})""")
    return {r[0]: {"checkout_state": r[1], "order_states": r[2], "payment": r[3],
                   "capture_request_ids": [x for x in r[4].split(",") if x], "provider_capture_ids": r[5],
                   "authorization_request_ids": [x for x in r[6].split(",") if x]}
            for r in rows}


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--base", required=True, help="proxy base URL, e.g. http://127.0.0.1:18100")
    p.add_argument("--stub", default="http://127.0.0.1:18190", help="PayPal stub base URL")
    p.add_argument("--db", default="atlasexp-mia-pg", help="PostgreSQL docker container (docker exec psql)")
    p.add_argument("--trials", type=int, default=10)
    p.add_argument("--mode", choices=("double-return", "return-plus-reconcile"), default="double-return")
    p.add_argument("--offset-ms", type=int, default=0, help="delay of the second request after the barrier")
    p.add_argument("--settle-seconds", type=float, default=5.0)
    p.add_argument("--price-won", type=int, default=10000)
    p.add_argument("--pin-backends", default="",
                   help="comma list of backend ports; request i of the pair is pinned to ports[i] (X-Pin-Backend)")
    p.add_argument("--run-id", default=None)
    a = p.parse_args()

    run_id = a.run_id or time.strftime("%H%M%S") + uuid.uuid4().hex[:4]
    pins = [int(x) for x in a.pin_backends.split(",") if x]
    api, stub = Http(a.base), Http(a.stub)
    seller_id, sku_id, buyers = setup(api, a.db, run_id, a.trials, a.price_won)

    trials = []
    for i in range(a.trials):
        row = {"trial": i, "checkout_id": None, "provider_order_id": None, "error": None, "results": []}
        try:
            cid, oid, ret = prepare_trial(api, stub, run_id, i, buyers[i], seller_id, sku_id)
            row.update(checkout_id=cid, provider_order_id=oid)
            row["results"] = fire_pair(api, a.mode, cid, ret, buyers[i], run_id, i, a.offset_ms, pins)
        except Exception as exc:
            row["error"] = str(exc)[:300]
        trials.append(row)

    time.sleep(a.settle_seconds)
    finals = final_states(a.db, [t["checkout_id"] for t in trials if t["checkout_id"]]) \
        if any(t["checkout_id"] for t in trials) else {}
    _, _, stats, _ = stub.call("GET", "/__stub/stats?detail=1")
    cap_counts = (stats or {}).get("capture", {}).get("per_request_id", {})
    auth_counts = (stats or {}).get("authorize", {}).get("per_request_id", {})

    tuples, regressions, distinct_backend = Counter(), [], 0
    cap_total = cap_distinct = 0
    tsv_rows = []
    for t in trials:
        f = finals.get(t["checkout_id"], {})
        backends = {r["backend"] for r in t["results"] if r and r["backend"]}
        if len(backends) >= 2:
            distinct_backend += 1
        pay_states = [x.split("/")[0] for x in f.get("payment", "").split(",") if x]
        orders = [x for x in f.get("order_states", "").split(",") if x]
        tuples[f"{f.get('checkout_state')}|{f.get('order_states')}|{f.get('payment')}"] += 1
        captured = "CAPTURED" in pay_states
        if captured and (f.get("checkout_state") != "PAID" or any(o != "PAID" for o in orders)):
            regressions.append(t["trial"])
        cap_ids = f.get("capture_request_ids", [])
        t_cap = sum(cap_counts.get(r, 0) for r in cap_ids)
        t_cap_distinct = sum(1 for r in cap_ids if cap_counts.get(r, 0) > 0)
        cap_total += t_cap
        cap_distinct += t_cap_distinct
        res = t["results"] + [None] * (2 - len(t["results"]))
        cell = lambda r, k: "" if r is None or r.get(k) is None else str(r[k])
        tsv_rows.append([str(t["trial"]), t["checkout_id"] or "", t["provider_order_id"] or "",
                         cell(res[0], "backend"), cell(res[0], "status"), cell(res[0], "ms"),
                         cell(res[0], "state"), cell(res[0], "payment_state"), cell(res[0], "code"),
                         cell(res[1], "backend"), cell(res[1], "status"), cell(res[1], "ms"),
                         cell(res[1], "state"), cell(res[1], "payment_state"), cell(res[1], "code"),
                         f.get("checkout_state") or "", f.get("order_states") or "", f.get("payment") or "",
                         str(t_cap), str(sum(auth_counts.get(r, 0) for r in f.get("authorization_request_ids", []))),
                         t["error"] or ""])

    os.makedirs(OUT_DIR, exist_ok=True)
    tsv = os.path.join(OUT_DIR, f"checkout_race-{a.mode}-{run_id}.tsv")
    header = ["trial", "checkout_id", "provider_order_id",
              "a_backend", "a_status", "a_ms", "a_state", "a_payment_state", "a_code",
              "b_backend", "b_status", "b_ms", "b_state", "b_payment_state", "b_code",
              "final_checkout", "final_orders", "final_payment(state/phase)", "capture_calls", "authorize_calls", "error"]
    with open(tsv, "w") as fh:
        fh.write("\t".join(header) + "\n")
        for r in tsv_rows:
            fh.write("\t".join(x.replace("\t", " ") for x in r) + "\n")

    summary = {
        "run_id": run_id, "mode": a.mode, "base": a.base, "offset_ms": a.offset_ms, "pins": pins,
        "trials": a.trials, "errors": sum(1 for t in trials if t["error"]),
        "distinct_backend_trials": distinct_backend,
        "final_tuples": dict(tuples),
        "regressions": len(regressions), "regression_trials": regressions,
        "stub_capture_calls_total": cap_total, "stub_capture_distinct_request_ids": cap_distinct,
        "stub_capture_global": {k: (stats or {}).get("capture", {}).get(k)
                                for k in ("total", "distinct_request_ids", "replays", "inflight_waits", "statuses")},
        "tsv": tsv,
    }
    errs = [t["error"] for t in trials if t["error"]]
    if errs:
        summary["first_error"] = errs[0]
    print(json.dumps(summary), flush=True)


if __name__ == "__main__":
    sys.exit(main())
