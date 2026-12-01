#!/usr/bin/env python3
# 원본 이관(EXP-118), 이 PR에서 실행하지 않음. 실행 조건은 README.md 참조.
"""J cell: login through the round-robin proxy, then send N authenticated GETs and count 401s per backend.

usage: jwt_cell.py --base URL --requests 20 --trials 3
"""
import argparse
import json
import os
import subprocess
import urllib.error
import urllib.request
import uuid

ap = argparse.ArgumentParser()
ap.add_argument("--base", required=True)
ap.add_argument("--requests", type=int, default=20)
ap.add_argument("--trials", type=int, default=3)
ap.add_argument("--label", default="")
a = ap.parse_args()
PASSWORD = "long-enough-password-123"


def call(method, path, body=None, token=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(a.base + path, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    req.add_header("X-Forwarded-For", "203.0.113.%d" % (uuid.uuid4().int % 200 + 1))
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            return r.status, r.headers.get("X-Backend", ""), r.read()
    except urllib.error.HTTPError as e:
        return e.code, e.headers.get("X-Backend", ""), e.read()


rows = []
for t in range(a.trials):
    email = "jwt-%s@example.test" % uuid.uuid4().hex[:12]
    call("POST", "/api/auth/signup", {"email": email, "password": PASSWORD})
    subprocess.run(["docker", "exec", "-i", "atlasexp-mia-pg", "psql", "-U", "atlas", "-d", os.environ.get("MIA_DB_NAME", "atlas"), "-qAt", "-c",
                    "UPDATE user_account SET email_verified_at = now() WHERE email = '%s'" % email], check=True,
                   capture_output=True)
    status, login_backend, body = call("POST", "/api/auth/login", {"email": email, "password": PASSWORD})
    token = json.loads(body)["tokens"]["accessToken"]
    per = {}
    for _ in range(a.requests):
        s, b, _ = call("GET", "/api/checkouts/" + str(uuid.uuid4()), token=token)
        per.setdefault(b, {}).setdefault(s, 0)
        per[b][s] += 1
    unauthorized = sum(v.get(401, 0) for v in per.values())
    rows.append({"login_backend": login_backend, "by_backend_status": per, "unauthorized": unauthorized})
print(json.dumps({"label": a.label, "trials": a.trials, "requests": a.requests,
                  "unauthorized": [r["unauthorized"] for r in rows], "rows": rows}))
