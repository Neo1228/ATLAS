#!/usr/bin/env python3
"""Shared helpers for the chaos harness: state, HTTP, psql and account seeding.

The harness runs from a checkout but writes every secret, log and result under
$CHAOS_WORK (default $ATLAS_LOCAL/cache/chaos). Only this file, the runners and the
k6 scenario are tracked.
"""

import os as _os
import sys as _sys
_sys.path.insert(0, _os.path.join(_os.path.dirname(_os.path.abspath(__file__)), '../lib'))
import atlas_local  # noqa: E402
import json
import os
import re
import shlex
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
COMPOSE = os.path.join(HERE, "compose.yaml")
DOCKER_HOST = os.environ.get("DOCKER_HOST") or "unix://" + os.path.expanduser(
    "~/.colima/default/docker.sock"
)


def load_state(path=None):
    path = path or os.environ.get("CHAOS_STATE") or atlas_local.path("cache", "chaos", "state.env")
    state = {}
    with open(path, encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            key, value = line.split("=", 1)
            state[key] = value
    state["_path"] = path
    return state


def http_json(method, url, body=None, token=None, timeout=60, headers=None):
    data = None
    if body is not None:
        data = json.dumps(body).encode()
    request = urllib.request.Request(url, data=data, method=method)
    if data is not None:
        request.add_header("Content-Type", "application/json")
    if token:
        request.add_header("Authorization", f"Bearer {token}")
    for key, value in (headers or {}).items():
        request.add_header(key, value)
    started = time.perf_counter()
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            status = response.status
            raw = response.read()
    except urllib.error.HTTPError as error:
        status = error.code
        raw = error.read()
    except Exception as error:  # connection refused, timeout, reset
        return {"status": 0, "json": None, "ms": (time.perf_counter() - started) * 1000,
                "error": type(error).__name__, "raw": b""}
    elapsed = (time.perf_counter() - started) * 1000
    try:
        payload = json.loads(raw) if raw else None
    except json.JSONDecodeError:
        payload = None
    return {"status": status, "json": payload, "ms": elapsed, "raw": raw}


def wait_http(url, tries=240, timeout=2):
    for _ in range(tries):
        try:
            with urllib.request.urlopen(url, timeout=timeout):
                return True
        except Exception:
            time.sleep(1)
    return False


def mail_token(mail_url, email):
    query = urllib.parse.quote(f"to:{email}")
    for _ in range(40):
        search = http_json("GET", f"{mail_url}/api/v1/search?query={query}&limit=10")
        if search["status"] == 200:
            payload = search["json"] or {}
            messages = payload.get("messages") or payload.get("Messages") or []
            if messages:
                message_id = messages[0].get("ID") or messages[0].get("id")
                detail = http_json("GET", f"{mail_url}/api/v1/message/{message_id}")
                if detail["status"] == 200:
                    payload = detail["json"] or {}
                    text = payload.get("Text") or payload.get("text") or ""
                    match = re.search(r"one-time token:\s*(\S+)", text, re.IGNORECASE)
                    if match:
                        return match.group(1)
        time.sleep(1)
    raise RuntimeError(f"no verification mail for {email}")


def create_account(state, base_url, email, password):
    signup = http_json("POST", f"{base_url}/api/auth/signup",
                       {"email": email, "password": password})
    if signup["status"] != 202:
        raise RuntimeError(f"signup {email}: HTTP {signup['status']} {signup['raw'][:200]}")
    token = mail_token(state["MAIL_URL"], email)
    verified = http_json("POST", f"{base_url}/api/auth/verify-email", {"token": token})
    if verified["status"] != 204:
        raise RuntimeError(f"verify {email}: HTTP {verified['status']}")
    login = http_json("POST", f"{base_url}/api/auth/login",
                      {"email": email, "password": password})
    if login["status"] != 200:
        raise RuntimeError(f"login {email}: HTTP {login['status']} {login['raw'][:200]}")
    body = login["json"] or {}
    tokens = body.get("tokens") or body
    lifetime = float(tokens.get("expiresInSeconds") or 600)
    return {
        "email": email,
        "buyerRef": tokens["buyerRef"],
        "accessToken": tokens["accessToken"],
        "refreshToken": tokens.get("refreshToken"),
        "expiresAtMs": int(time.time() * 1000 + lifetime * 1000),
    }


def refresh_if_needed(base_url, account, margin_ms=60000):
    """Access tokens live 10 minutes; a matrix run is longer. Refresh in place."""
    if account.get("expiresAtMs", 0) - time.time() * 1000 > margin_ms:
        return account
    response = http_json("POST", f"{base_url}/api/auth/refresh",
                         {"refreshToken": account.get("refreshToken")}, timeout=15)
    body = response["json"] or {}
    tokens = body.get("tokens") or body
    if response["status"] != 200 or not tokens.get("accessToken"):
        raise RuntimeError(f"token refresh for {account.get('email')}: HTTP {response['status']}")
    account["accessToken"] = tokens["accessToken"]
    account["refreshToken"] = tokens.get("refreshToken", account.get("refreshToken"))
    account["expiresAtMs"] = int(
        time.time() * 1000 + float(tokens.get("expiresInSeconds") or 600) * 1000)
    return account


def create_seller_profile(base_url, seller):
    response = http_json("POST", f"{base_url}/api/sellers", None, token=seller["accessToken"])
    if response["status"] != 201:
        raise RuntimeError(
            f"seller profile: HTTP {response['status']} {response['raw'][:200]}")
    seller_id = (response["json"] or {}).get("sellerId")
    if not seller_id:
        raise RuntimeError("seller profile returned no sellerId")
    return seller_id


def seed_seller_sku(state, base_url, seller_token, seller_id, sku_id, unit_price, stock,
                    locations=("A", "B")):
    """Registers a product and SKU and seeds the SKU on the requested locations."""
    product = http_json(
        "POST", f"{base_url}/api/sellers/{seller_id}/products",
        {"name": f"chaos-{sku_id}", "description": "2-instance chaos harness"},
        token=seller_token, headers={"Content-Type": "application/json"})
    if product["status"] != 201:
        raise RuntimeError(f"product: HTTP {product['status']} {product['raw'][:200]}")
    product_id = product["json"]["productId"]
    sku = http_json(
        "POST", f"{base_url}/api/sellers/{seller_id}/products/{product_id}/skus",
        {"skuId": sku_id, "priceWon": unit_price, "initialStock": stock},
        token=seller_token, headers={"Content-Type": "application/json"})
    if sku["status"] != 201:
        raise RuntimeError(f"sku: HTTP {sku['status']} {sku['raw'][:200]}")

    psql(state, "order", f"""
        INSERT INTO inventory_location (location_id, seller_id, location_code, name, priority, active)
        VALUES ('{state['LOCATION_A_ID']}', '{seller_id}', 'CHAOS-A', 'chaos-location-a', 0, true),
               ('{state['LOCATION_B_ID']}', '{seller_id}', 'CHAOS-B', 'chaos-location-b', 1, true)
        ON CONFLICT (location_id) DO NOTHING;
    """)
    targets = []
    if "A" in locations:
        targets.append(("LOCATION_A_ID", state["LOC_A_URL"]))
    if "B" in locations:
        targets.append(("LOCATION_B_ID", state["LOC_B_URL"]))
    registered = psql(state, "order", f"""
        SELECT seller_id FROM inventory_location
        WHERE location_code LIKE 'CHAOS-%' LIMIT 1""")
    if registered and registered[0][0] != seller_id:
        raise RuntimeError(
            "inventory_location already belongs to another seller; start a fresh stack "
            f"(row seller={registered[0][0]}, run seller={seller_id})")
    for location_id, base in targets:
        response = http_json(
            "PUT",
            f"{base}/internal/v1/fulfillment-locations/{state[location_id]}/stock/"
            f"{seller_id}/{urllib.parse.quote(sku_id, safe='')}",
            {"sellerId": seller_id, "initialCapacity": stock},
            headers={"X-Atlas-Service-Token": state["LOCATION_TOKEN"]})
        if response["status"] != 200:
            raise RuntimeError(
                f"location stock {location_id}: HTTP {response['status']} {response['raw'][:200]}")
    return seller_id, product_id


def psql(state, which, sql, timeout=30):
    service, user, db = {
        "order": ("order-postgres", "atlas", "atlas_order"),
        "loc-a": ("location-postgres-a", "atlas_inventory", "atlas_inventory"),
        "loc-b": ("location-postgres-b", "atlas_inventory", "atlas_inventory"),
    }[which]
    command = [
        "docker", "compose", "-p", state["CHAOS_PROJECT"], "-f", COMPOSE,
        "exec", "-T", service, "psql", "-U", user, "-d", db, "-At", "-F", "|", "-c", sql,
    ]
    env = dict(os.environ, DOCKER_HOST=state.get("DOCKER_HOST", DOCKER_HOST))
    completed = subprocess.run(command, capture_output=True, text=True, env=env, timeout=timeout)
    if completed.returncode != 0:
        raise RuntimeError(f"psql {which}: {completed.stderr.strip()[:400]}")
    rows = []
    for line in completed.stdout.splitlines():
        if line == "":
            continue
        rows.append(line.split("|"))
    return rows


def scalar(state, which, sql):
    rows = psql(state, which, sql)
    return rows[0][0] if rows else ""


def sql_lit(value):
    return "'" + str(value).replace("'", "''") + "'"


def container_ip(state, service):
    env = dict(os.environ, DOCKER_HOST=state.get("DOCKER_HOST", DOCKER_HOST))
    completed = subprocess.run(
        ["docker", "inspect", "-f",
         "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}",
         f"{state['CHAOS_PROJECT']}-{service}-1"],
        capture_output=True, text=True, env=env)
    return completed.stdout.strip() if completed.returncode == 0 else ""


def loadavg():
    try:
        return os.getloadavg()[0]
    except OSError:
        return -1.0


def labelled_stacks():
    env = dict(os.environ, DOCKER_HOST=DOCKER_HOST)
    completed = subprocess.run(
        ["docker", "ps", "--filter", "label=atlasexp", "--format", "{{.Label \"atlasexp\"}}"],
        capture_output=True, text=True, env=env)
    labels = sorted({line.strip() for line in completed.stdout.splitlines() if line.strip()})
    return labels
