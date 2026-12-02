#!/usr/bin/env python3
"""Canary checkout probe: one full session per interval, independent of k6.

The probe supplies the recovery timestamp the SLO report needs. k6 measures
latency and error rate over a whole scenario, but it cannot say when the first
successful checkout happened after a fault was lifted. The probe watches
`fault-start`/`fault-end` files written by matrix.py, so a fault of unknown
duration (rolling restart) is handled without guessing.

Writes one JSON line per attempt (timeline.jsonl) under the run directory.
The probe buyer and SKU are separate from the load data; their checkouts still
pass the same invariants and are included in the audit scope.

Usage: probe.py --state state.env --buyer-ref ... --buyer-token ... --seller-id ...
                --sku-id ... --out DIR --duration 120 --interval 3
"""

import argparse
import json
import os
import time
import urllib.parse

from chaoslib import http_json, load_state


def read_epoch(path):
    try:
        with open(path, encoding="utf-8") as handle:
            return int(handle.read().strip())
    except (OSError, ValueError):
        return 0


def phase(now_ms, start_ms, end_ms, recovery_ms=20000):
    if not start_ms or now_ms < start_ms:
        return "warmup"
    if not end_ms or now_ms < end_ms:
        return "fault"
    if now_ms < end_ms + recovery_ms:
        return "recovery"
    return "after"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--state", required=True)
    parser.add_argument("--buyer-ref", required=True)
    parser.add_argument("--buyer-token", required=True)
    parser.add_argument("--buyer-refresh", default="")
    parser.add_argument("--buyer-expires-ms", type=int, default=0)
    parser.add_argument("--auth-base", default="")
    parser.add_argument("--stub", default="")
    parser.add_argument("--seller-id", required=True)
    parser.add_argument("--sku-id", required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--duration", type=float, default=140)
    parser.add_argument("--interval", type=float, default=3)
    parser.add_argument("--poll-timeout", type=float, default=25)
    parser.add_argument("--base-urls", default="")
    args = parser.parse_args()

    state = load_state(args.state)
    token = args.buyer_token
    refresh_token = args.buyer_refresh
    expires_ms = args.buyer_expires_ms
    auth_base = args.auth_base or state["APP_A_URL"]
    bases = [value for value in args.base_urls.split(",") if value] or \
            [state["APP_A_URL"], state["APP_B_URL"]]
    os.makedirs(args.out, exist_ok=True)
    timeline_path = os.path.join(args.out, "timeline.jsonl")
    stop_path = os.path.join(args.out, "probe-stop")
    start_ms = read_epoch(os.path.join(args.out, "fault-start"))
    end_ms = read_epoch(os.path.join(args.out, "fault-end"))
    deadline = time.time() + args.duration
    index = 0

    with open(timeline_path, "w", encoding="utf-8") as timeline:
        while time.time() < deadline and not os.path.exists(stop_path):
            start_ms = read_epoch(os.path.join(args.out, "fault-start"))
            end_ms = read_epoch(os.path.join(args.out, "fault-end"))
            started = time.time()
            now_ms = int(started * 1000)
            result = {"ts": now_ms, "phase": phase(now_ms, start_ms, end_ms),
                      "ok": False, "stage": "start", "status": {}, "ms": 0}
            base = bases[index % len(bases)]
            other = bases[(index + 1) % len(bases)]
            try:
                if refresh_token and expires_ms and expires_ms - time.time() * 1000 < 60000:
                    refreshed = http_json("POST", f"{auth_base}/api/auth/refresh",
                                          {"refreshToken": refresh_token}, timeout=15)
                    body = refreshed["json"] or {}
                    tokens = body.get("tokens") or body
                    if refreshed["status"] == 200 and tokens.get("accessToken"):
                        token = tokens["accessToken"]
                        refresh_token = tokens.get("refreshToken", refresh_token)
                        expires_ms = int(time.time() * 1000
                                         + float(tokens.get("expiresInSeconds") or 600) * 1000)
                buyer = args.buyer_ref
                path = urllib.parse.quote(buyer, safe="")
                http_json("DELETE", f"{base}/api/buyers/{path}/cart/items", None,
                          token=token, timeout=10)
                cart = http_json(
                    "PUT",
                    f"{base}/api/buyers/{path}/cart/items/"
                    f"{args.seller_id}/{urllib.parse.quote(args.sku_id, safe='')}",
                    {"quantity": 1}, token=token, timeout=15)
                result["status"]["cart"] = cart["status"]
                if cart["status"] not in (200, 201):
                    result["stage"] = "cart"
                else:
                    checkout = http_json(
                        "POST", f"{base}/api/buyers/{path}/cart/checkout", None,
                        token=token, timeout=20,
                        headers={"Idempotency-Key": f"probe-{index}-{int(started)}"})
                    result["status"]["checkout"] = checkout["status"]
                    checkout_id = (checkout["json"] or {}).get("checkoutId")
                    if checkout["status"] not in (200, 201) or not checkout_id:
                        result["stage"] = "checkout"
                    else:
                        payment = http_json(
                            "POST", f"{base}/api/checkouts/{checkout_id}/payment", None,
                            token=token, timeout=20)
                        body = payment["json"] or {}
                        provider_token = ""
                        if args.stub:
                            orders = http_json("GET", f"{args.stub}/__orders", timeout=10)
                            if orders["status"] == 200:
                                provider_token = (orders["json"] or {}).get(checkout_id, "")
                        if not provider_token:
                            provider_token = body.get("providerOrderId") or ""
                        if not provider_token:
                            url = body.get("paymentApprovalUrl") or ""
                            provider_token = (url.split("token=")[-1]
                                              if "token=" in url else "")
                        result["status"]["payment"] = payment["status"]
                        if payment["status"] != 200 or not provider_token:
                            result["stage"] = "payment"
                        else:
                            returned = http_json(
                                "GET", f"{other}/api/checkouts/{checkout_id}/payment/return"
                                       f"?token={urllib.parse.quote(provider_token)}",
                                token=token, timeout=25)
                            result["status"]["return"] = returned["status"]
                            end = time.time() + args.poll_timeout
                            state_value = ""
                            while time.time() < end:
                                current = http_json(
                                    "GET", f"{base}/api/checkouts/{checkout_id}",
                                    token=token, timeout=10)
                                if current["status"] == 200:
                                    state_value = (current["json"] or {}).get("state") or ""
                                    if state_value in ("PAID", "FAILED", "CANCELLED"):
                                        break
                                time.sleep(0.25)
                            result["state"] = state_value
                            result["stage"] = "poll"
                            result["ok"] = state_value == "PAID"
            except Exception as error:  # noqa: BLE001 - probe must keep sampling
                result["error"] = type(error).__name__
            result["ms"] = round((time.time() - started) * 1000, 1)
            timeline.write(json.dumps(result, ensure_ascii=False) + "\n")
            timeline.flush()
            index += 1
            elapsed = time.time() - started
            if elapsed < args.interval:
                time.sleep(args.interval - elapsed)


if __name__ == "__main__":
    main()
