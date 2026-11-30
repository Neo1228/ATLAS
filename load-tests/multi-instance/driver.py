#!/usr/bin/env python3
"""100-operation driver for the 2-JVM payment capture re-measurement.

Each operation is one checkout/payment attempt:

  cart add -> checkout -> POST /payment (PayPal create-order, approval URL)
  -> GET /payment/return twice, simultaneously, one request to instance A and
     one to instance B (no proxy: the port selects the JVM).

The two returns are the "same capture twice". BEFORE (#798 reverted) each JVM
has its own OwnerLockRegistry, so both run authorize + capture: 2 provider
calls per request id. AFTER (#798 claim) the DB claim lets one instance run the
phase and the second returns an in-progress snapshot: 1 call per request id.

The stub counts every HTTP call, per PayPal-Request-Id. The driver derives the
expected request ids from the attempt id exactly like PaymentServiceImpl does
(UUID.nameUUIDFromBytes(attemptId + ":" + phase)), so "calls per request ID" is
an exact set comparison, not a total.

Writes one JSON file and prints a markdown table. No repository files.
"""

import argparse
import hashlib
import json
import math
import re
import statistics
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

PASSWORD = None


def http(method, url, body=None, headers=None, timeout=60):
    data = None
    if body is not None:
        data = json.dumps(body).encode()
    request = urllib.request.Request(url, data=data, method=method)
    if data is not None:
        request.add_header("Content-Type", "application/json")
    for key, value in (headers or {}).items():
        request.add_header(key, value)
    started = time.perf_counter()
    status = 0
    raw = b""
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            status = response.status
            raw = response.read()
    except urllib.error.HTTPError as error:
        status = error.code
        raw = error.read()
    except Exception as error:  # connection reset, timeout, ...
        return {"status": 0, "json": None, "ms": (time.perf_counter() - started) * 1000,
                "error": type(error).__name__, "raw": b""}
    milliseconds = (time.perf_counter() - started) * 1000
    try:
        payload = json.loads(raw) if raw else None
    except json.JSONDecodeError:
        payload = None
    return {"status": status, "json": payload, "ms": milliseconds, "raw": raw}


def fail(message):
    print(f"SETUP FAILED: {message}", file=sys.stderr)
    sys.exit(2)


def wait_ok(result, statuses, label):
    if result["status"] not in statuses:
        fail(f"{label}: HTTP {result['status']} {result['json']}")
    return result["json"]


def java_uuid3(name):
    digest = hashlib.md5(name.encode("utf-8")).digest()
    return str(uuid.UUID(bytes=digest, version=3))


def verification_token(mail_base, email):
    query = urllib.parse.quote(f"to:{email}")
    for _ in range(40):
        search = http("GET", f"{mail_base}/api/v1/search?query={query}&limit=10")
        if search["status"] == 200:
            payload = search["json"] or {}
            messages = payload.get("messages") or payload.get("Messages") or []
            if messages:
                message_id = messages[0].get("ID") or messages[0].get("id")
                detail = http("GET", f"{mail_base}/api/v1/message/{message_id}")
                if detail["status"] == 200:
                    payload = detail["json"] or {}
                    text = payload.get("Text") or payload.get("text") or ""
                    match = re.search(r"one-time token:\s*(\S+)", text, re.IGNORECASE)
                    if match:
                        return match.group(1)
        time.sleep(1)
    fail(f"no verification mail for {email}")


def create_account(mail_base, run_id, role, index):
    email = f"c2j-{run_id}-{role}-{index}@example.test"
    signup = http("POST", f"{APP_A}/api/auth/signup",
                  {"email": email, "password": PASSWORD})
    wait_ok(signup, (202,), f"signup {role}")
    token = verification_token(mail_base, email)
    verified = http("POST", f"{APP_A}/api/auth/verify-email", {"token": token})
    wait_ok(verified, (204,), f"verify {role}")
    login = http("POST", f"{APP_A}/api/auth/login",
                 {"email": email, "password": PASSWORD})
    payload = wait_ok(login, (200,), f"login {role}")
    tokens = payload.get("tokens") or payload
    return {"email": email, "accessToken": tokens["accessToken"],
            "buyerRef": tokens["buyerRef"]}


def auth(token, extra=None):
    headers = {"Authorization": f"Bearer {token}"}
    headers.update(extra or {})
    return headers


def token_from_approval_url(url):
    """The app may expose its own return URL (`.../payment/return?token=X`) or
    the provider's approve link (`.../approve/X`). Prefer the query token."""
    if not url:
        return ""
    query = urllib.parse.parse_qs(urllib.parse.urlparse(url).query)
    if query.get("token"):
        return query["token"][0]
    return url.rstrip("/").split("/")[-1]


def p95(values):
    if not values:
        return 0.0
    ordered = sorted(values)
    index = max(0, min(len(ordered) - 1, math.ceil(0.95 * len(ordered)) - 1))
    return ordered[index]


def p50(values):
    return statistics.median(values) if values else 0.0


def main():
    global APP_A, APP_B, PASSWORD

    parser = argparse.ArgumentParser()
    parser.add_argument("--a", default="http://127.0.0.1:18681")
    parser.add_argument("--b", default="http://127.0.0.1:18682")
    parser.add_argument("--stub", default="http://127.0.0.1:18699")
    parser.add_argument("--mail", default="http://127.0.0.1:18625")
    parser.add_argument("--n", type=int, default=100)
    parser.add_argument("--unit-price", type=int, default=10000)
    parser.add_argument("--settle-ms", type=int, default=5000)
    parser.add_argument("--password", required=True)
    parser.add_argument("--run-id", required=True)
    parser.add_argument("--out", required=True)
    args = parser.parse_args()

    APP_A, APP_B, PASSWORD = args.a, args.b, args.password
    run_id = re.sub(r"[^A-Za-z0-9-]", "-", args.run_id)[:24]
    if len(args.password) < 12:
        fail("password must be 12-128 characters")

    # ---- seed: one seller + one SKU, one buyer ----
    seller = create_account(args.mail, run_id, "seller", 0)
    buyer = create_account(args.mail, run_id, "buyer", 0)
    seller_id = wait_ok(
        http("POST", f"{APP_A}/api/sellers", None, auth(seller["accessToken"])),
        (201,), "seller profile")["sellerId"]
    product = wait_ok(
        http("POST", f"{APP_A}/api/sellers/{seller_id}/products",
             {"name": f"c2j-{run_id}", "description": "2-JVM capture measurement"},
             auth(seller["accessToken"], {"Content-Type": "application/json"})),
        (201,), "product")["productId"]
    sku_id = f"c2j-{run_id}"
    wait_ok(
        http("POST", f"{APP_A}/api/sellers/{seller_id}/products/{product}/skus",
             {"skuId": sku_id, "priceWon": args.unit_price, "initialStock": args.n + 20},
             auth(seller["accessToken"], {"Content-Type": "application/json"})),
        (201,), "sku")
    print(f"seed: seller={seller_id} sku={sku_id} buyer={buyer['buyerRef']}", file=sys.stderr)

    # ---- 100 operations (failed attempts are retried up to a small cap) ----
    operations = []
    op_latencies = []
    pair_latencies = []
    successes = 0
    attempts = 0
    max_attempts = args.n + 20
    while successes < args.n and attempts < max_attempts:
        attempts += 1
        op_started = time.perf_counter()
        index = successes
        try:
            cart = http(
                "PUT",
                f"{APP_A}/api/buyers/{urllib.parse.quote(buyer['buyerRef'])}/cart/items/"
                f"{seller_id}/{urllib.parse.quote(sku_id)}",
                {"quantity": 1},
                auth(buyer["accessToken"], {"Content-Type": "application/json"}))
            if cart["status"] not in (200, 201):
                raise RuntimeError(f"cart HTTP {cart['status']}")
            checkout = http(
                "POST",
                f"{APP_A}/api/buyers/{urllib.parse.quote(buyer['buyerRef'])}/cart/checkout",
                None,
                auth(buyer["accessToken"], {"Idempotency-Key": f"{run_id}-checkout-{attempts}"}))
            if checkout["status"] not in (200, 201):
                raise RuntimeError(f"checkout HTTP {checkout['status']}")
            checkout_id = checkout["json"]["checkoutId"]
            payment = http("POST", f"{APP_A}/api/checkouts/{checkout_id}/payment", None,
                           auth(buyer["accessToken"]))
            if payment["status"] != 200:
                raise RuntimeError(f"payment HTTP {payment['status']}")
            payment_body = payment["json"]
            approval_url = payment_body.get("paymentApprovalUrl") or ""
            token = ""
            orders = http("GET", f"{args.stub}/__orders")
            if orders["status"] == 200 and orders["json"]:
                token = (orders["json"] or {}).get(str(checkout_id), "")
            if not token:
                token = token_from_approval_url(approval_url)
            if not token:
                current = http("GET", f"{APP_A}/api/checkouts/{checkout_id}",
                               None, auth(buyer["accessToken"]))
                approval_url = (current["json"] or {}).get("paymentApprovalUrl") or ""
                token = token_from_approval_url(approval_url)
            if not token:
                raise RuntimeError("no provider order token in approval URL")
            print("DBG approval_url=", approval_url, flush=True)
            print("DBG token=", token, "providerOrderId=", payment_body.get("providerOrderId"), flush=True)
            attempt_id = payment_body.get("paymentAttemptId")
            if not attempt_id:
                raise RuntimeError("no paymentAttemptId in payment response")

            # Two identical return requests, one per JVM, released together.
            barrier = threading.Barrier(2)
            results = [None, None]

            def send(index_of_instance, base):
                barrier.wait()
                results[index_of_instance] = http(
                    "GET", f"{base}/api/checkouts/{checkout_id}/payment/return"
                           f"?token={urllib.parse.quote(token)}",
                    None, auth(buyer["accessToken"]))

            thread_a = threading.Thread(target=send, args=(0, APP_A))
            thread_b = threading.Thread(target=send, args=(1, APP_B))
            pair_started = time.perf_counter()
            thread_a.start()
            thread_b.start()
            thread_a.join()
            thread_b.join()
            pair_ms = (time.perf_counter() - pair_started) * 1000
            if not (200 <= results[0]["status"] < 300 and 200 <= results[1]["status"] < 300):
                raise RuntimeError(
                    f"return HTTP a={results[0]['status']} b={results[1]['status']} "
                    f"body={str(results[0].get('raw'))[:300]} gate={checkout_id} token={token}")

            operations.append({
                "index": index,
                "checkoutId": checkout_id,
                "attemptId": attempt_id,
                "providerOrderId": token,
                "aStatus": results[0]["status"],
                "bStatus": results[1]["status"],
                "aState": (results[0]["json"] or {}).get("state"),
                "bState": (results[1]["json"] or {}).get("state"),
                "pairMs": pair_ms,
                "error": None,
            })
            pair_latencies.append(pair_ms)
            successes += 1
            if (successes % 20) == 0:
                print(f"progress {successes}/{args.n}", file=sys.stderr)
        except Exception as error:  # keep going; the run reports failures
            operations.append({
                "index": index,
                "checkoutId": None,
                "attemptId": None,
                "pairMs": None,
                "error": str(error),
            })
        op_latencies.append((time.perf_counter() - op_started) * 1000)

    print(f"operations done; settling {args.settle_ms} ms", file=sys.stderr)
    time.sleep(args.settle_ms / 1000.0)

    # ---- final state and stub counters ----
    final_states = []
    for operation in operations:
        if not operation["checkoutId"]:
            final_states.append({"index": operation["index"], "error": "no checkout"})
            continue
        response = http("GET", f"{APP_A}/api/checkouts/{operation['checkoutId']}",
                        None, auth(buyer["accessToken"]))
        body = response["json"] or {}
        orders = body.get("orders") or []
        final_states.append({
            "index": operation["index"],
            "status": response["status"],
            "state": body.get("state"),
            "paymentState": body.get("paymentState"),
            "orderStates": [order.get("state") for order in orders],
        })

    stats = http("GET", f"{args.stub}/__stats")
    if stats["status"] != 200:
        fail(f"stub stats HTTP {stats['status']}")
    stats_body = stats["json"]

    expected_attempts = {op["attemptId"] for op in operations if op["attemptId"]}
    expected_capture_ids = {java_uuid3(attempt_id + ":capture") for attempt_id in expected_attempts}
    expected_authorize_ids = {java_uuid3(attempt_id + ":authorize") for attempt_id in expected_attempts}
    capture_by_request = stats_body.get("captureByRequest", {})
    authorize_by_request = stats_body.get("authorizeByRequest", {})

    def distribution(expected_ids, observed):
        present = {key: observed.get(key, 0) for key in expected_ids}
        extras = {key: value for key, value in observed.items() if key not in expected_ids}
        return {
            "expectedIds": len(expected_ids),
            "callsOnExpectedIds": sum(present.values()),
            "callsTotal": sum(observed.values()),
            "idsWithZero": sum(1 for value in present.values() if value == 0),
            "idsWithOne": sum(1 for value in present.values() if value == 1),
            "idsWithTwoOrMore": sum(1 for value in present.values() if value >= 2),
            "maxCallsPerId": max(present.values()) if present else 0,
            "extraCalls": sum(present.values()) - len(present),
            "unexpectedIds": extras,
            "unexpectedCalls": sum(extras.values()),
        }

    capture_distribution = distribution(expected_capture_ids, capture_by_request)
    authorize_distribution = distribution(expected_authorize_ids, authorize_by_request)

    violations = []
    not_captured = []
    for operation, state in zip(operations, final_states):
        if operation["error"] or state.get("error"):
            continue
        if state.get("paymentState") != "CAPTURED":
            not_captured.append({"index": operation["index"],
                                 "paymentState": state.get("paymentState")})
            continue
        if state.get("state") != "PAID" or any(
                order_state != "PAID" for order_state in state.get("orderStates", [])):
            violations.append({
                "index": operation["index"],
                "checkoutState": state.get("state"),
                "orderStates": state.get("orderStates"),
                "paymentState": state.get("paymentState"),
            })

    operation_errors = [{"index": op["index"], "error": op["error"]}
                        for op in operations if op["error"]]
    return_pair_latencies = [value for value in pair_latencies if value is not None]

    arm = ("after" if "after" in args.out else
           "before" if "before" in args.out else "unknown")
    sample_valid = (successes == args.n and not operation_errors
                    and not not_captured)
    before_reproduced = (sample_valid
                         and capture_distribution["callsOnExpectedIds"] > args.n)
    after_passed = (sample_valid
                    and capture_distribution["callsOnExpectedIds"] == args.n
                    and capture_distribution["idsWithTwoOrMore"] == 0
                    and capture_distribution["extraCalls"] == 0
                    and capture_distribution["unexpectedCalls"] == 0
                    and not violations)
    if not sample_valid:
        verdict = "INVALID SAMPLE (see operation errors / not captured)"
    elif arm == "before":
        verdict = "BEFORE REPRODUCED" if before_reproduced else "BEFORE NOT REPRODUCED"
    elif arm == "after":
        verdict = "AFTER PASSED" if after_passed else "AFTER FAILED"
    else:
        verdict = "UNKNOWN ARM"

    report = {
        "arm": arm,
        "n": args.n,
        "successes": successes,
        "attempts": attempts,
        "instances": {"a": APP_A, "b": APP_B},
        "stub": args.stub,
        "sampleValid": sample_valid,
        "beforeReproduced": before_reproduced,
        "afterPassed": after_passed,
        "verdict": verdict,
        "operationErrors": operation_errors,
        "capture": capture_distribution,
        "authorize": authorize_distribution,
        "finalState": {
            "violations": violations,
            "notCaptured": not_captured,
        },
        "latencyMs": {
            "pairP50": round(p50(return_pair_latencies), 1),
            "pairP95": round(p95(return_pair_latencies), 1),
            "operationP50": round(p50(op_latencies), 1),
            "operationP95": round(p95(op_latencies), 1),
        },
        "operations": operations,
        "finalStates": final_states,
    }
    with open(args.out, "w", encoding="utf-8") as handle:
        json.dump(report, handle, indent=2, ensure_ascii=False)

    print()
    print("| metric | value |")
    print("|---|---|")
    print(f"| successful operations | {successes} |")
    print(f"| attempts (incl. retries) | {attempts} |")
    print(f"| operation errors | {len(operation_errors)} |")
    print(f"| capture calls total | {capture_distribution['callsTotal']} |")
    print(f"| capture calls on expected request IDs | {capture_distribution['callsOnExpectedIds']} |")
    print(f"| expected capture request IDs | {capture_distribution['expectedIds']} |")
    print(f"| IDs with 0 capture calls | {capture_distribution['idsWithZero']} |")
    print(f"| IDs with 1 capture call | {capture_distribution['idsWithOne']} |")
    print(f"| IDs with >=2 capture calls | {capture_distribution['idsWithTwoOrMore']} |")
    print(f"| max capture calls per ID | {capture_distribution['maxCallsPerId']} |")
    print(f"| extra capture calls (on expected IDs) | {capture_distribution['extraCalls']} |")
    print(f"| unexpected capture request IDs | {len(capture_distribution['unexpectedIds'])} |")
    print(f"| authorize calls total | {authorize_distribution['callsTotal']} |")
    print(f"| IDs with >=2 authorize calls | {authorize_distribution['idsWithTwoOrMore']} |")
    print(f"| final-state violations | {len(violations)} |")
    print(f"| attempts not CAPTURED at settle | {len(not_captured)} |")
    print(f"| two-return p50/p95 ms | {report['latencyMs']['pairP50']} / {report['latencyMs']['pairP95']} |")
    print(f"| operation p50/p95 ms | {report['latencyMs']['operationP50']} / {report['latencyMs']['operationP95']} |")
    print(f"| sample valid | {'yes' if sample_valid else 'no'} |")
    print(f"| verdict | {verdict} |")
    print()
    print(f"results: {args.out}")
    if not sample_valid:
        print("ARM INVALID: do not use this arm's provider counts as evidence.",
              file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
