#!/usr/bin/env python3
"""Buyer → PayPal stub → buyer-DB stop → recovery → invariant audit.

One buyer, one seller, one SKU, one fulfillment location. The application and
inventory-location service are host JVMs started by run.sh; this script seeds
them, drives the checkout, injects the selected buyer-DB stop, waits for
recovery and evaluates the invariant table.

Exit 0 only when every invariant passes.
"""

import argparse
import json
import os
import re
import subprocess
import sys
import threading
import time
import traceback
import urllib.error
import urllib.parse
import urllib.request
import uuid

LOCATION_ID = "00000000-0000-0000-0000-000000000001"
UNIT_PRICE_WON = 10000
STOCK_CAPACITY = 5

LEDGER_TRIGGER = r"""
CREATE OR REPLACE FUNCTION payfail_ledger_sleep() RETURNS trigger LANGUAGE plpgsql AS $fn$
BEGIN
  PERFORM pg_sleep(5);
  RETURN NEW;
END;
$fn$;
DROP TRIGGER IF EXISTS payfail_ledger_sleep ON settlement_journal;
CREATE TRIGGER payfail_ledger_sleep BEFORE INSERT ON settlement_journal
FOR EACH ROW EXECUTE FUNCTION payfail_ledger_sleep();
"""

COMMAND_TRIGGER = r"""
CREATE OR REPLACE FUNCTION payfail_claim_sleep() RETURNS trigger LANGUAGE plpgsql AS $fn$
BEGIN
  PERFORM pg_sleep(5);
  RETURN NEW;
END;
$fn$;
DROP TRIGGER IF EXISTS payfail_claim_sleep ON order_inventory_location_command;
CREATE TRIGGER payfail_claim_sleep BEFORE UPDATE ON order_inventory_location_command
FOR EACH ROW WHEN (OLD.command_state IS DISTINCT FROM 'CLAIMED' AND NEW.command_state = 'CLAIMED')
EXECUTE FUNCTION payfail_claim_sleep();
"""


class DbError(RuntimeError):
    pass


class Ctx:
    pass


def sql_lit(value):
    return "'" + str(value).replace("'", "''") + "'"


class Harness:
    def __init__(self, args):
        self.args = args
        self.project = args.project
        self.compose_file = args.compose_file
        self.t0 = time.time()
        self.results = []
        self.notes = []
        self.run_id = args.run_id or f"pf-{int(time.time())}-{uuid.uuid4().hex[:6]}"
        self.order_pg = ("order-postgres", "atlas_order", "atlas")
        self.location_pg = ("location-postgres", "atlas_inventory", "atlas_inventory")

    # ---------- process helpers ----------
    def cmd(self, argv, timeout=60, check=False):
        completed = subprocess.run(argv, capture_output=True, text=True, timeout=timeout,
                                   check=False)
        if check and completed.returncode != 0:
            raise RuntimeError("command failed: %s\n%s\n%s" % (
                " ".join(argv), completed.stdout[-2000:], completed.stderr[-2000:]))
        return completed

    def compose(self, *args, timeout=120, check=False):
        return self.cmd(["docker", "compose", "-p", self.project,
                         "-f", self.compose_file, *args], timeout=timeout, check=check)

    def psql(self, target, sql, timeout=30):
        service, database, user = target
        completed = self.compose("exec", "-T", service, "psql", "-X", "-v",
                                 "ON_ERROR_STOP=1", "-U", user, "-d", database,
                                 "-At", "-F", "\t", "-c", sql,
                                 timeout=timeout, check=False)
        if completed.returncode != 0:
            raise DbError(completed.stderr.strip()[-800:] or "psql failed")
        out = completed.stdout.strip()
        return [line.split("\t") for line in out.splitlines()] if out else []

    def order(self, sql, timeout=30):
        return self.psql(self.order_pg, sql, timeout=timeout)

    def location(self, sql, timeout=30):
        return self.psql(self.location_pg, sql, timeout=timeout)

    def scalar(self, target, sql, timeout=30):
        rows = self.psql(target, sql, timeout=timeout)
        if not rows or not rows[0]:
            return None
        return rows[0][0]

    # ---------- HTTP ----------
    def http(self, method, path, token=None, body=None, headers=None, timeout=40):
        url = path if path.startswith("http") else self.args.app_url + path
        data = None if body is None else json.dumps(body).encode()
        request_headers = {"Accept": "application/json"}
        if data is not None:
            request_headers["Content-Type"] = "application/json"
        if token:
            request_headers["Authorization"] = "Bearer " + token
        request_headers.update(headers or {})
        request = urllib.request.Request(url, data=data, method=method,
                                         headers=request_headers)
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                return response.status, response.read()
        except urllib.error.HTTPError as error:
            return error.code, error.read()

    def json_http(self, method, path, token=None, body=None, headers=None, timeout=40,
                  expected=None):
        status, raw = self.http(method, path, token=token, body=body, headers=headers,
                                timeout=timeout)
        if expected is not None and status != expected:
            raise RuntimeError("%s %s -> HTTP %s: %s" % (method, path, status,
                                                         raw[:500].decode(errors="replace")))
        if status < 200 or status >= 300:
            raise RuntimeError("%s %s -> HTTP %s: %s" % (method, path, status,
                                                         raw[:500].decode(errors="replace")))
        if not raw:
            return None
        try:
            return json.loads(raw)
        except json.JSONDecodeError:
            raise RuntimeError("%s %s returned non-JSON: %s" % (method, path, raw[:200]))

    def wait_http(self, url, timeout, label):
        deadline = time.time() + timeout
        last = ""
        while time.time() < deadline:
            try:
                with urllib.request.urlopen(url, timeout=3) as response:
                    body = response.read().decode(errors="replace")
                    if response.status == 200:
                        return body
                    last = "HTTP %s" % response.status
            except Exception as error:
                last = repr(error)
            time.sleep(1)
        raise RuntimeError("%s not ready at %s after %ss (%s)" % (label, url, timeout, last))

    # ---------- seeding ----------
    def verification_token(self, email):
        mailpit = self.args.mailpit_url.rstrip("/")
        query = urllib.parse.quote("to:" + email)
        deadline = time.time() + 60
        while time.time() < deadline:
            try:
                status, raw = self.http("GET", f"{mailpit}/api/v1/search?query={query}&limit=10",
                                        timeout=10)
                if status == 200:
                    summary = json.loads(raw)
                    messages = summary.get("messages") or summary.get("Messages") or []
                    if messages:
                        first = messages[0]
                        message_id = first.get("ID") or first.get("id")
                        if message_id:
                            status, raw = self.http(
                                "GET", f"{mailpit}/api/v1/message/{message_id}", timeout=10)
                            if status == 200:
                                body = json.loads(raw)
                                text = body.get("Text") or body.get("text") or ""
                                match = re.search(r"one-time token:\s*(\S+)", text, re.I)
                                if match:
                                    return match.group(1)
            except Exception:
                pass
            time.sleep(1)
        raise RuntimeError("no verification mail for " + email)

    def signup(self, role, index=0):
        email = f"{self.run_id}-{role}-{index}@example.test"
        password = self.args.password
        status, _ = self.http("POST", "/api/auth/signup",
                              body={"email": email, "password": password})
        if status != 202:
            raise RuntimeError(f"signup {email} -> HTTP {status}")
        token = self.verification_token(email)
        self.json_http("POST", "/api/auth/verify-email", body={"token": token}, expected=204)
        body = self.json_http("POST", "/api/auth/login",
                              body={"email": email, "password": password}, expected=200)
        tokens = body.get("tokens") if isinstance(body, dict) and body.get("tokens") else body
        if not tokens.get("accessToken") or not tokens.get("buyerRef"):
            raise RuntimeError("login response lacks accessToken/buyerRef")
        return {"email": email, "access_token": tokens["accessToken"],
                "buyer_ref": tokens["buyerRef"], "account_id": tokens.get("accountId")}

    def seed(self):
        ctx = Ctx()
        self.ctx = ctx
        ctx.buyer = self.signup("buyer")
        seller_account = self.signup("seller", 0)
        seller = self.json_http("POST", "/api/sellers", token=seller_account["access_token"],
                                expected=201)
        ctx.seller_id = seller["sellerId"]
        product = self.json_http(
            "POST", f"/api/sellers/{ctx.seller_id}/products",
            token=seller_account["access_token"],
            body={"name": f"payfail-{self.run_id}", "description": "payment failover harness"},
            expected=201)
        ctx.product_id = product["productId"]
        ctx.sku_id = f"payfail-{self.run_id}"
        sku = self.json_http(
            "POST", f"/api/sellers/{ctx.seller_id}/products/{ctx.product_id}/skus",
            token=seller_account["access_token"],
            body={"skuId": ctx.sku_id, "priceWon": UNIT_PRICE_WON,
                  "initialStock": STOCK_CAPACITY}, expected=201)
        if sku.get("skuId") != ctx.sku_id:
            raise RuntimeError("SKU registration returned an unexpected skuId")
        # Order-side location registry row. The location id must equal the endpoint
        # key configured for the inventory-location service.
        self.order(f"""
            INSERT INTO inventory_location
                (location_id, seller_id, location_code, name, priority, active)
            VALUES ({sql_lit(LOCATION_ID)}, {sql_lit(ctx.seller_id)}, 'PAYFAIL-A',
                    'payfail-location-a', 0, true);
        """)
        status, raw = self.http(
            "PUT", f"{self.args.location_url}/internal/v1/fulfillment-locations/"
                   f"{LOCATION_ID}/stock/{ctx.seller_id}/{ctx.sku_id}",
            body={"sellerId": ctx.seller_id, "initialCapacity": STOCK_CAPACITY},
            headers={"X-Atlas-Service-Token": self.args.location_token})
        if status != 200:
            raise RuntimeError("location stock seed -> HTTP %s: %s" % (
                status, raw[:300].decode(errors="replace")))
        return ctx

    def checkout(self, ctx):
        buyer_path = urllib.parse.quote(ctx.buyer["buyer_ref"], safe="")
        self.json_http(
            "PUT", f"/api/buyers/{buyer_path}/cart/items/{ctx.seller_id}/"
                   f"{urllib.parse.quote(ctx.sku_id, safe='')}",
            token=ctx.buyer["access_token"], body={"quantity": 1}, expected=200)
        key = f"{self.run_id}-checkout-0"
        checkout = self.json_http(
            "POST", f"/api/buyers/{buyer_path}/cart/checkout",
            token=ctx.buyer["access_token"],
            headers={"Idempotency-Key": key})
        ctx.checkout_id = checkout["checkoutId"]
        deadline = time.time() + 45
        last = None
        while time.time() < deadline:
            state = self.json_http("GET", f"/api/checkouts/{ctx.checkout_id}",
                                   token=ctx.buyer["access_token"])
            last = state
            if state.get("state") == "RESERVED":
                return state
            if state.get("state") in ("FAILED", "EXPIRED", "CANCELLED"):
                raise RuntimeError("checkout became %s before payment: %s" % (
                    state.get("state"), json.dumps(state)[:800]))
            time.sleep(0.5)
        raise RuntimeError("checkout did not reach RESERVED: " + json.dumps(last)[:800])

    def submit_payment(self, ctx):
        payment = self.json_http("POST", f"/api/checkouts/{ctx.checkout_id}/payment",
                                 token=ctx.buyer["access_token"])
        url = payment.get("paymentApprovalUrl") or ""
        match = re.search(r"[?&]token=([^&]+)", url)
        if not match:
            raise RuntimeError("no approval URL in payment response: " +
                               json.dumps(payment)[:800])
        ctx.provider_order_id = urllib.parse.unquote(match.group(1))
        if payment.get("paymentState") != "AUTHORIZATION_PENDING":
            raise RuntimeError("payment state is %s, expected AUTHORIZATION_PENDING" % (
                payment.get("paymentState"),))
        return payment

    # ---------- fault fences ----------
    def stub_control(self, action, body=None, timeout=15):
        status, raw = self.http("POST", f"{self.args.stub_url}/_control/{action}",
                                body=body or {}, timeout=timeout)
        if status != 200:
            raise RuntimeError("stub control %s -> HTTP %s" % (action, status))
        return json.loads(raw)

    def stub_state(self):
        status, raw = self.http("GET", f"{self.args.stub_url}/_control/state", timeout=10)
        if status != 200:
            raise RuntimeError("stub state -> HTTP %s" % status)
        return json.loads(raw)

    def start_thread(self, label, fn):
        box = {}

        def target():
            started = time.time()
            try:
                box["result"] = fn()
            except Exception as error:
                box["error"] = repr(error)
            finally:
                box["seconds"] = round(time.time() - started, 3)

        thread = threading.Thread(target=target, name=label, daemon=True)
        thread.start()
        return thread, box

    def stop_buyer_db(self):
        # -t 2 keeps the stop well inside PayPal's 10s read timeout while the
        # capture request is held by the stub.
        completed = self.compose("stop", "-t", "2", "order-postgres", timeout=120)
        if completed.returncode != 0:
            raise RuntimeError("docker compose stop order-postgres failed: " +
                               completed.stderr[-600:])
        deadline = time.time() + 20
        while time.time() < deadline:
            probe = self.compose("exec", "-T", "order-postgres", "pg_isready",
                                 "-U", "atlas", "-d", "atlas_order", timeout=15)
            if probe.returncode != 0:
                return
            time.sleep(0.5)
        raise RuntimeError("order-postgres still answers after stop")

    def start_buyer_db(self):
        completed = self.compose("start", "order-postgres", timeout=120)
        if completed.returncode != 0:
            raise RuntimeError("docker compose start order-postgres failed: " +
                               completed.stderr[-600:])
        deadline = time.time() + 90
        while time.time() < deadline:
            probe = self.compose("exec", "-T", "order-postgres", "pg_isready",
                                 "-U", "atlas", "-d", "atlas_order", timeout=15)
            if probe.returncode == 0:
                self.wait_http(self.args.app_url + "/actuator/health", 90,
                               "application health after DB restart")
                return
            time.sleep(1)
        raise RuntimeError("order-postgres did not accept connections within 90s")

    def install_trigger(self, ddl):
        self.order(ddl)

    def drop_trigger(self, kind):
        if kind == "ledger":
            self.order("DROP TRIGGER IF EXISTS payfail_ledger_sleep ON settlement_journal; "
                       "DROP FUNCTION IF EXISTS payfail_ledger_sleep();")
        else:
            self.order("DROP TRIGGER IF EXISTS payfail_claim_sleep "
                       "ON order_inventory_location_command; "
                       "DROP FUNCTION IF EXISTS payfail_claim_sleep();")

    def snapshot(self, ctx):
        observed = {}
        try:
            rows = self.order(f"""
                SELECT state, COALESCE(provider_authorization_id, ''),
                       COALESCE(provider_capture_id, ''),
                       COALESCE(provider_call_claim_token::text, '')
                FROM payment_attempt WHERE checkout_id = {sql_lit(ctx.checkout_id)}
            """)
            observed["payment_attempt"] = rows[0] if rows else None
            observed["journal_count"] = self.scalar(
                self.order_pg, f"SELECT count(*) FROM settlement_journal "
                               f"WHERE checkout_id = {sql_lit(ctx.checkout_id)}")
            observed["command_state"] = self.scalar(
                self.order_pg, f"SELECT command_state FROM order_inventory_location_command "
                               f"WHERE workflow_id = (SELECT reservation_workflow_id "
                               f"FROM purchase_order WHERE order_id = {sql_lit(ctx.order_id)})")
            observed["checkout_state"] = self.scalar(
                self.order_pg, f"SELECT state FROM buyer_checkout "
                               f"WHERE checkout_id = {sql_lit(ctx.checkout_id)}")
        except DbError as error:
            observed["order_db_error"] = str(error)
        try:
            observed["location_status"] = self.scalar(
                self.location_pg, f"SELECT status FROM inventory_reservation "
                                  f"WHERE order_id = {sql_lit(ctx.order_id)}")
        except DbError as error:
            observed["location_db_error"] = str(error)
        return observed

    # ---------- arms ----------
    def arm_authorized(self, ctx):
        """Stop the buyer DB while the capture request is held by the provider."""
        ctx.order_id = self.scalar(
            self.order_pg, f"SELECT order_id FROM purchase_order "
                           f"WHERE checkout_id = {sql_lit(ctx.checkout_id)}")
        self.stub_control("hold", {"hold": True})
        return_path = (f"/api/checkouts/{ctx.checkout_id}/payment/return"
                       f"?token={urllib.parse.quote(ctx.provider_order_id)}")
        thread, box = self.start_thread("payment-return",
                                        lambda: self.http("GET", return_path, timeout=120))
        deadline = time.time() + 30
        state = None
        while time.time() < deadline:
            state = self.stub_state()
            if state.get("capture_inflight"):
                break
            time.sleep(0.1)
        if not state or not state.get("capture_inflight"):
            snapshot = self.snapshot(ctx)
            raise RuntimeError("capture request never reached the stub; "
                               f"thread={box} stub={state} state={snapshot}")
        ctx.order_id = self.scalar(
            self.order_pg, f"SELECT order_id FROM purchase_order "
                           f"WHERE checkout_id = {sql_lit(ctx.checkout_id)}")
        ctx.fence_snapshot = self.snapshot(ctx)
        self.notes.append("fence P1: capture request held at provider; "
                          + json.dumps(ctx.fence_snapshot))
        if ctx.fence_snapshot.get("payment_attempt", [""])[0] not in (
                "CAPTURE_PENDING", "AUTHORIZED", "CAPTURED", "UNKNOWN"):
            raise RuntimeError("unexpected payment state at P1 fence: " +
                               json.dumps(ctx.fence_snapshot))
        self.stop_buyer_db()
        self.stub_control("release")
        thread.join(timeout=45)
        ctx.return_result = box
        self.start_buyer_db()
        if box.get("error"):
            self.notes.append("payment-return failed during outage (expected): " +
                              str(box["error"])[:300])
        return "automatic"

    def arm_capture_before_ledger(self, ctx):
        """Stop the buyer DB inside the settlement transaction, after CAPTURED."""
        self.install_trigger(LEDGER_TRIGGER)
        self.notes.append("fence P2: BEFORE INSERT ON settlement_journal sleeps 5s")
        return_path = (f"/api/checkouts/{ctx.checkout_id}/payment/return"
                       f"?token={urllib.parse.quote(ctx.provider_order_id)}")
        thread, box = self.start_thread("payment-return",
                                        lambda: self.http("GET", return_path, timeout=120))
        deadline = time.time() + 40
        captured = False
        while time.time() < deadline:
            try:
                row = self.order(f"""
                    SELECT state, COALESCE(provider_capture_id, '')
                    FROM payment_attempt WHERE checkout_id = {sql_lit(ctx.checkout_id)}
                """)
                journal = self.scalar(
                    self.order_pg, f"SELECT count(*) FROM settlement_journal "
                                   f"WHERE checkout_id = {sql_lit(ctx.checkout_id)}")
                if row and row[0][0] == "CAPTURED" and row[0][1] and journal == "0":
                    captured = True
                    break
            except DbError:
                pass
            time.sleep(0.05)
        if not captured:
            raise RuntimeError("never observed CAPTURED with no settlement journal")
        ctx.order_id = self.scalar(
            self.order_pg, f"SELECT order_id FROM purchase_order "
                           f"WHERE checkout_id = {sql_lit(ctx.checkout_id)}")
        ctx.fence_snapshot = self.snapshot(ctx)
        self.notes.append("fence P2: capture recorded, settlement insert sleeping; "
                          + json.dumps(ctx.fence_snapshot))
        self.stop_buyer_db()
        thread.join(timeout=45)
        ctx.return_result = box
        self.start_buyer_db()
        self.drop_trigger("ledger")
        return "automatic"

    def arm_claim_before_commit(self, ctx):
        """Stop the buyer DB after the location DB commits CLAIMED, before the
        order-side command/workflow transaction commits."""
        self.install_trigger(COMMAND_TRIGGER)
        self.notes.append("fence P3: BEFORE UPDATE ... CLAIMED sleeps 5s")
        return_path = (f"/api/checkouts/{ctx.checkout_id}/payment/return"
                       f"?token={urllib.parse.quote(ctx.provider_order_id)}")
        thread, box = self.start_thread("payment-return",
                                        lambda: self.http("GET", return_path, timeout=120))
        deadline = time.time() + 40
        observed = False
        while time.time() < deadline:
            try:
                ctx.order_id = self.scalar(
                    self.order_pg, f"SELECT order_id FROM purchase_order "
                                   f"WHERE checkout_id = {sql_lit(ctx.checkout_id)}")
                location_status = self.scalar(
                    self.location_pg, f"SELECT status FROM inventory_reservation "
                                      f"WHERE order_id = {sql_lit(ctx.order_id)}")
                command = self.scalar(
                    self.order_pg, f"""
                        SELECT command_state FROM order_inventory_location_command
                        WHERE workflow_id = (
                            SELECT reservation_workflow_id FROM purchase_order
                            WHERE order_id = {sql_lit(ctx.order_id)})
                    """)
                payment_state = self.scalar(
                    self.order_pg, f"SELECT state FROM payment_attempt "
                                   f"WHERE checkout_id = {sql_lit(ctx.checkout_id)}")
                if location_status == "CLAIMED" and command != "CLAIMED" \
                        and payment_state == "AUTHORIZED":
                    observed = True
                    break
            except DbError:
                pass
            time.sleep(0.05)
        if not observed:
            raise RuntimeError("never observed location CLAIMED with order-side "
                               "command not committed")
        ctx.fence_snapshot = self.snapshot(ctx)
        self.notes.append("fence P3: remote claim committed, buyer-side commit sleeping; "
                          + json.dumps(ctx.fence_snapshot))
        self.stop_buyer_db()
        thread.join(timeout=45)
        ctx.return_result = box
        self.start_buyer_db()
        self.drop_trigger("claim")
        return "automatic"

    # ---------- recovery ----------
    def converged(self, ctx):
        try:
            order_ok = self.scalar(self.order_pg, f"""
                SELECT (
                    (SELECT state FROM buyer_checkout WHERE checkout_id = {sql_lit(ctx.checkout_id)}) = 'PAID'
                    AND (SELECT state FROM payment_attempt WHERE checkout_id = {sql_lit(ctx.checkout_id)}) = 'CAPTURED'
                    AND (SELECT count(*) FROM purchase_order
                         WHERE checkout_id = {sql_lit(ctx.checkout_id)} AND state = 'PAID') = 1
                    AND (SELECT count(*) FROM settlement_journal
                         WHERE checkout_id = {sql_lit(ctx.checkout_id)}) = 1
                    AND (SELECT count(*) FROM order_inventory_reservation_workflow w
                         JOIN purchase_order o ON o.order_id = w.order_id
                         WHERE o.checkout_id = {sql_lit(ctx.checkout_id)}
                           AND w.workflow_state = 'CLAIMED') = 1
                )
            """)
            location_ok = self.scalar(self.location_pg, f"""
                SELECT count(*) = 1 AND bool_and(status = 'CLAIMED')
                FROM inventory_reservation WHERE order_id = {sql_lit(ctx.order_id)}
            """)
            return str(order_ok).lower() in ("t", "true") and \
                str(location_ok).lower() in ("t", "true")
        except DbError:
            return False

    def wait_converged(self, ctx, timeout):
        started = time.time()
        last_log = 0
        while time.time() - started < timeout:
            if self.converged(ctx):
                return time.time() - started
            if time.time() - last_log > 10:
                last_log = time.time()
                try:
                    state = self.snapshot(ctx)
                except Exception:
                    state = {}
                print("[wait] %.0fs %s" % (time.time() - started,
                                          json.dumps(state)[:400]), flush=True)
            time.sleep(1)
        return None

    def manual_reconcile(self, ctx):
        key = f"{self.run_id}-manual-recovery"
        status, raw = self.http(
            "POST", f"/api/checkouts/{ctx.checkout_id}/reconcile",
            token=ctx.buyer["access_token"], headers={"Idempotency-Key": key})
        self.notes.append("manual reconcile returned HTTP %s: %s" %
                          (status, raw[:300].decode(errors="replace")))
        return status

    # ---------- assertions ----------
    def add(self, ident, statement, expected, observed, sql, ok=None):
        if ok is None:
            ok = str(observed) == str(expected)
        self.results.append({"id": ident, "invariant": statement,
                             "expected": expected, "observed": observed,
                             "sql": sql, "ok": bool(ok)})
        print("  %-28s %-4s expected=%-18s observed=%s" %
              (ident, "PASS" if ok else "FAIL", expected, observed), flush=True)

    def assert_all(self, ctx):
        c = sql_lit(ctx.checkout_id)
        o = sql_lit(ctx.order_id)
        w = sql_lit(ctx.workflow_id)
        a = sql_lit(ctx.attempt_id)
        r = sql_lit(ctx.remote_reservation_id)
        buyer = sql_lit(ctx.buyer["buyer_ref"])
        seller = sql_lit(ctx.seller_id)
        sku = sql_lit(ctx.sku_id)
        loc = sql_lit(LOCATION_ID)
        total = int(ctx.total_won)

        sql = f"""SELECT
            (SELECT count(*) FROM buyer_checkout WHERE checkout_id = {c} AND state = 'PAID') || '|' ||
            (SELECT count(*) FROM buyer_checkout WHERE buyer_ref = {buyer} AND state = 'PAID')"""
        self.add("checkout_paid_once", "Checkout has exactly one PAID row, and the buyer has exactly one PAID checkout",
                 "1|1", "|".join(self.order(sql)[0]), sql)

        sql = f"""SELECT count(*) || '|' ||
            count(*) FILTER (WHERE state = 'PAID') || '|' ||
            count(DISTINCT order_id)
            FROM purchase_order WHERE checkout_id = {c}"""
        self.add("orders_paid_once", "Exactly one seller order exists and it is PAID exactly once",
                 "1|1|1", "|".join(self.order(sql)[0]), sql)

        sql = f"""SELECT count(*) || '|' ||
            count(*) FILTER (WHERE state = 'CAPTURED') || '|' ||
            count(DISTINCT provider_capture_id) || '|' ||
            count(*) FILTER (WHERE provider_capture_id IS NOT NULL) || '|' ||
            count(*) FILTER (WHERE provider_call_claim_token IS NOT NULL)
            FROM payment_attempt WHERE checkout_id = {c}"""
        self.add("payment_captured_once", "One payment attempt, one CAPTURED state, one provider capture id, no live provider claim",
                 "1|1|1|1|0", "|".join(self.order(sql)[0]), sql)

        sql = f"""SELECT count(*) FROM settlement_journal
            WHERE checkout_id = {c} AND source_refund_id IS NULL AND source_order_id IS NULL"""
        self.add("ledger_one_journal", "Exactly one capture journal for the checkout",
                 "1", self.scalar(self.order_pg, sql), sql)

        sql = f"""SELECT count(*) FROM settlement_entry e
            JOIN settlement_journal j USING (journal_id)
            WHERE j.checkout_id = {c}
              AND e.account_code = 'PSP_CLEARING' AND e.entry_side = 'DEBIT'"""
        self.add("ledger_one_capture_posting", "Exactly one PSP_CLEARING DEBIT capture posting",
                 "1", self.scalar(self.order_pg, sql), sql)

        sql = f"""SELECT e.amount_won FROM settlement_entry e
            JOIN settlement_journal j USING (journal_id)
            WHERE j.checkout_id = {c}
              AND e.account_code = 'PSP_CLEARING' AND e.entry_side = 'DEBIT'"""
        self.add("ledger_capture_amount", "The single capture posting equals checkout total_won",
                 str(total), self.scalar(self.order_pg, sql), sql)

        sql = f"""SELECT count(*) || '|' ||
            COALESCE(sum(e.amount_won) FILTER (WHERE e.entry_side = 'DEBIT'), 0) || '|' ||
            COALESCE(sum(e.amount_won) FILTER (WHERE e.entry_side = 'CREDIT'), 0)
            FROM settlement_entry e JOIN settlement_journal j USING (journal_id)
            WHERE j.checkout_id = {c}"""
        entries, debit, credit = (int(x) for x in self.order(sql)[0][0].split("|"))
        self.add("ledger_balanced", "Journal has >=2 entries and DEBIT total equals CREDIT total equals checkout total",
                 f">=2|{total}|{total}", f"{entries}|{debit}|{credit}", sql,
                 ok=entries >= 2 and debit == total and credit == total)

        sql = f"""SELECT count(*) FROM settlement_journal j
            JOIN payment_attempt p ON p.attempt_id = j.source_attempt_id
            WHERE p.checkout_id = {c}"""
        self.add("ledger_attempt_matches", "The capture journal points at the checkout's only payment attempt",
                 "1", self.scalar(self.order_pg, sql), sql)

        sql = f"""SELECT count(*) || '|' || count(*) FILTER (WHERE workflow_state = 'CLAIMED')
            FROM order_inventory_reservation_workflow WHERE order_id = {o}"""
        self.add("workflow_claimed_once", "Exactly one reservation workflow exists and it is CLAIMED",
                 "1|1", "|".join(self.order(sql)[0]), sql)

        sql = f"""SELECT count(*) || '|' ||
            count(*) FILTER (WHERE command_state = 'CLAIMED') || '|' ||
            count(*) FILTER (WHERE remote_reservation_id IS NOT NULL) || '|' ||
            count(DISTINCT remote_reservation_id)
            FROM order_inventory_location_command WHERE workflow_id = {w}"""
        self.add("command_claimed_once", "Exactly one location command, CLAIMED, one distinct remote reservation id",
                 "1|1|1|1", "|".join(self.order(sql)[0]), sql)

        sql = f"""SELECT count(*) FROM order_inventory_reservation_workflow w
            JOIN purchase_order o ON o.order_id = w.order_id
            WHERE o.checkout_id = {c}"""
        self.add("no_extra_workflow", "No second reservation workflow is attached to the checkout",
                 "1", self.scalar(self.order_pg, sql), sql)

        sql = f"""SELECT
            (SELECT event_type FROM order_inventory_event
             WHERE workflow_id = {w} ORDER BY event_seq DESC LIMIT 1) || '|' ||
            (SELECT count(*) FROM order_inventory_event
             WHERE workflow_id = {w} AND event_type = 'RESERVATION_CLAIMED')"""
        self.add("event_log_single_claim", "The DB-triggered workflow event log ends in RESERVATION_CLAIMED and contains it once",
                 "RESERVATION_CLAIMED|1", "|".join(self.order(sql)[0]), sql)

        sql = f"""SELECT count(*) || '|' ||
            count(*) FILTER (WHERE status <> 'COMPLETED')
            FROM payment_recovery_job WHERE payment_attempt_id = {a}"""
        jobs, unfinished = (int(x) for x in self.order(sql)[0][0].split("|"))
        self.add("recovery_jobs_settled", "All payment recovery jobs for the attempt are COMPLETED",
                 f">=1|0", f"{jobs}|{unfinished}", sql,
                 ok=jobs >= 1 and unfinished == 0)

        sql = f"""SELECT count(*) || '|' ||
            count(*) FILTER (WHERE status = 'CLAIMED') || '|' ||
            count(*) FILTER (WHERE status <> 'CLAIMED') || '|' ||
            count(DISTINCT reservation_id)
            FROM inventory_reservation WHERE order_id = {o}"""
        self.add("location_reservation_once", "Location DB has exactly one reservation for the order and it is CLAIMED",
                 "1|1|0|1", "|".join(self.location(sql)[0]), sql)

        sql = f"""SELECT count(*) FROM inventory_reservation
            WHERE reservation_id = {r} AND order_id = {o} AND status = 'CLAIMED'"""
        self.add("reservation_matches_command", "The reservation id recorded by the buyer DB is the CLAIMED location row",
                 "1", self.scalar(self.location_pg, sql), sql)

        sql = f"""SELECT count(*) || '|' || COALESCE(sum(quantity), 0)
            FROM inventory_reservation_item WHERE reservation_id = {r}"""
        self.add("reservation_items_once", "The reservation has one item line of one unit",
                 "1|1", "|".join(self.location(sql)[0]), sql)

        sql = f"""SELECT initial_capacity || '|' || available_quantity || '|' ||
            reserved_quantity || '|' || claimed_quantity || '|' ||
            CASE WHEN initial_capacity = available_quantity + reserved_quantity + claimed_quantity
                 THEN 't' ELSE 'f' END
            FROM inventory_location_stock
            WHERE fulfillment_location_id = {loc} AND seller_id = {seller} AND sku_id = {sku}"""
        fields = self.location(sql)[0][0].split("|")
        cap, available, reserved, claimed = (int(x) for x in fields[:4])
        conserved = fields[4]
        self.add("stock_conserved", "Location stock conserves capacity: available=initial-1, reserved=0, claimed=1",
                 f"{STOCK_CAPACITY}|{STOCK_CAPACITY - 1}|0|1|t",
                 f"{cap}|{available}|{reserved}|{claimed}|{conserved}", sql,
                 ok=(cap == STOCK_CAPACITY and available == STOCK_CAPACITY - 1
                     and reserved == 0 and claimed == 1 and conserved == "t"))

        sql = f"""SELECT count(*) FROM inventory_reservation
            WHERE order_id = {o} AND status IN ('RESERVED', 'EXPIRED', 'RELEASED', 'CANCELLED')"""
        self.add("no_orphan_reservation", "No leftover RESERVED/EXPIRED/RELEASED/CANCELLED reservation for a PAID order",
                 "0", self.scalar(self.location_pg, sql), sql)

        stub = self.stub_state()
        order_facts = [x for x in stub.get("orders", [])
                       if x.get("order_id") == ctx.provider_order_id]
        capture_ids = {x.get("capture_id") for x in stub.get("orders", []) if x.get("capture_id")}
        if order_facts:
            fact = order_facts[0]
            observed = "%d|%s|%s" % (len(capture_ids),
                                     "match" if fact.get("capture_id") == ctx.provider_capture_id else "mismatch",
                                     "match" if fact.get("authorization_id") == ctx.provider_authorization_id else "mismatch")
            ok = (len(capture_ids) == 1
                  and fact.get("capture_id") == ctx.provider_capture_id
                  and fact.get("authorization_id") == ctx.provider_authorization_id)
            self.add("provider_effect_once",
                     "Provider has one money effect: one capture id equal to the buyer DB capture id, one authorization id equal to the buyer DB authorization id",
                     "1|match|match", observed,
                     "stub GET /_control/state (capture ids; capture_id/auth id equality)", ok=ok)
        else:
            self.add("provider_effect_once", "Provider effect matches the buyer DB", "1|match|match",
                     "provider order not found",
                     "stub GET /_control/state", ok=False)
        calls = int(stub.get("capture_http_calls") or 0)
        self.add("provider_capture_calls", "Capture HTTP attempts are recorded; duplicates after an unknown outcome are allowed",
                 ">=1", str(calls), "stub GET /_control/state capture_http_calls", ok=calls >= 1)

        api_state = self.json_http("GET", f"/api/checkouts/{ctx.checkout_id}",
                                   token=ctx.buyer["access_token"])
        orders = api_state.get("orders") or []
        observed = "%s|%s|%s" % (api_state.get("state"), api_state.get("paymentState"),
                                 orders[0].get("state") if orders else "no-order")
        self.add("checkout_api_paid", "Public checkout read reports PAID, CAPTURED and a PAID child order",
                 "PAID|CAPTURED|PAID", observed,
                 f"GET /api/checkouts/{ctx.checkout_id}", ok=(observed == "PAID|CAPTURED|PAID"))

    # ---------- orchestration ----------
    def resolve_ids(self, ctx):
        ctx.total_won = int(self.scalar(
            self.order_pg, f"SELECT total_won FROM buyer_checkout "
                           f"WHERE checkout_id = {sql_lit(ctx.checkout_id)}"))
        row = self.order(f"""
            SELECT o.order_id::text, o.reservation_workflow_id::text,
                   p.attempt_id::text, c.remote_reservation_id::text, c.idempotency_key
            FROM purchase_order o
            JOIN payment_attempt p ON p.checkout_id = o.checkout_id
            JOIN order_inventory_location_command c ON c.workflow_id = o.reservation_workflow_id
            WHERE o.checkout_id = {sql_lit(ctx.checkout_id)}
        """)[0]
        ctx.order_id, ctx.workflow_id, ctx.attempt_id, ctx.remote_reservation_id, ctx.idem_key = row
        ctx.provider_capture_id = self.scalar(
            self.order_pg, f"SELECT provider_capture_id FROM payment_attempt "
                           f"WHERE attempt_id = {sql_lit(ctx.attempt_id)}")
        ctx.provider_authorization_id = self.scalar(
            self.order_pg, f"SELECT provider_authorization_id FROM payment_attempt "
                           f"WHERE attempt_id = {sql_lit(ctx.attempt_id)}")

    def run(self):
        print(f"[run] id={self.run_id} point={self.args.point}", flush=True)
        ctx = self.seed()
        ctx.order_id = None
        self.checkout(ctx)
        ctx.order_id = self.scalar(
            self.order_pg, f"SELECT order_id FROM purchase_order "
                           f"WHERE checkout_id = {sql_lit(ctx.checkout_id)}")
        self.submit_payment(ctx)
        arm = {"authorized": self.arm_authorized,
               "capture-before-ledger": self.arm_capture_before_ledger,
               "claim-before-commit": self.arm_claim_before_commit}[self.args.point]
        recovery_mode = arm(ctx)
        self.resolve_ids(ctx)
        timeout = self.args.converge_timeout
        elapsed = self.wait_converged(ctx, timeout)
        if elapsed is None:
            self.notes.append(f"automatic recovery did not converge in {timeout}s; "
                              "calling POST /reconcile once")
            self.manual_reconcile(ctx)
            elapsed = self.wait_converged(ctx, 45)
            recovery_mode = "manual-reconcile"
        ctx.recovery_seconds = elapsed
        ctx.recovery_mode = recovery_mode
        if elapsed is None:
            self.notes.append("state did not converge even after manual reconcile")
        self.resolve_ids(ctx)
        self.assert_all(ctx)
        return ctx

    def write_report(self, ctx, error=None):
        out_dir = self.args.out_dir
        os.makedirs(out_dir, exist_ok=True)
        passed = sum(1 for r in self.results if r["ok"])
        report = {
            "run_id": self.run_id,
            "point": self.args.point,
            "generated_at": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
            "duration_seconds": round(time.time() - self.t0, 2),
            "recovery_seconds": getattr(ctx, "recovery_seconds", None),
            "recovery_mode": getattr(ctx, "recovery_mode", None),
            "passed": passed,
            "failed": len(self.results) - passed,
            "all_passed": bool(self.results) and passed == len(self.results) and error is None,
            "notes": self.notes,
            "fence_snapshot": getattr(ctx, "fence_snapshot", None),
            "checkout_id": getattr(ctx, "checkout_id", None),
            "order_id": getattr(ctx, "order_id", None),
            "workflow_id": getattr(ctx, "workflow_id", None),
            "attempt_id": getattr(ctx, "attempt_id", None),
            "reservation_id": getattr(ctx, "remote_reservation_id", None),
            "invariants": self.results,
            "error": error,
        }
        with open(os.path.join(out_dir, "result.json"), "w", encoding="utf-8") as handle:
            json.dump(report, handle, indent=2, ensure_ascii=False)
        print("\n=== invariant table ===", flush=True)
        for item in self.results:
            print("%-28s %-4s expected=%-18s observed=%s" %
                  (item["id"], "PASS" if item["ok"] else "FAIL",
                   item["expected"], item["observed"]), flush=True)
        print("\n=== exact SQL ===", flush=True)
        for item in self.results:
            print(f"\n-- {item['id']}: {item['invariant']}\n{item['sql']};", flush=True)
        print("\n[report] " + os.path.join(out_dir, "result.json"), flush=True)
        return report["all_passed"]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--point", required=True,
                        choices=["authorized", "capture-before-ledger", "claim-before-commit"])
    parser.add_argument("--project", required=True)
    parser.add_argument("--compose-file", required=True)
    parser.add_argument("--app-url", required=True)
    parser.add_argument("--location-url", required=True)
    parser.add_argument("--stub-url", required=True)
    parser.add_argument("--mailpit-url", required=True)
    parser.add_argument("--location-token", required=True)
    parser.add_argument("--password", required=True)
    parser.add_argument("--run-id", default="")
    parser.add_argument("--out-dir", required=True)
    parser.add_argument("--converge-timeout", type=int, default=120)
    args = parser.parse_args()
    harness = Harness(args)
    ctx = Ctx()
    error = None
    try:
        ctx = harness.run()
    except Exception as exception:
        error = repr(exception) + "\n" + traceback.format_exc()
        print("[harness] ERROR: " + error, file=sys.stderr, flush=True)
        ctx = getattr(harness, "ctx", ctx)
    ok = harness.write_report(ctx, error=error)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
