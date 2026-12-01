#!/usr/bin/env python3
# 원본 이관(EXP-118), 이 PR에서 실행하지 않음. 실행 조건은 README.md 참조.
"""A-ok cell (EXP-118 H1d): burst of CORRECT-password logins for one subject through the proxy.

With reserve-before-verify every attempt holds one subject slot until it finishes, so a burst larger than the
subject limit has its excess rejected while the rest are being verified. Counts 200/401 per trial and the stored
subject counter after the burst (a success deletes it, ADR-0048 decision 6).

usage: auth_ok.py --base URL --burst 15 --trials 5 --label L
"""
import argparse
import hashlib
import json
import os
import subprocess
import threading
import time
import urllib.error
import urllib.request
import uuid

ap = argparse.ArgumentParser()
ap.add_argument("--base", required=True)
ap.add_argument("--burst", type=int, default=15)
ap.add_argument("--trials", type=int, default=5)
ap.add_argument("--label", default="")
ap.add_argument("--retry-after-ms", type=int, default=0, help="a rejected login retries once after this delay (0 = no retry)")
a = ap.parse_args()
PASSWORD = "long-enough-password-123"
DB = os.environ.get("MIA_DB_NAME", "atlas")


def psql(sql):
    return subprocess.run(["docker", "exec", "-i", "atlasexp-mia-pg", "psql", "-U", "atlas", "-d", DB, "-qAt", "-c", sql],
                          capture_output=True, text=True, check=True).stdout.strip()


def post(path, body, origin):
    req = urllib.request.Request(a.base + path, data=json.dumps(body).encode(), method="POST",
                                 headers={"Content-Type": "application/json", "X-Forwarded-For": origin})
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return r.status
    except urllib.error.HTTPError as e:
        return e.code
    except Exception:
        return -1


rows = []
for t in range(a.trials):
    email = "ok-%s@example.test" % uuid.uuid4().hex[:12]
    post("/api/auth/signup", {"email": email, "password": PASSWORD}, "203.0.113.250")
    psql("UPDATE user_account SET email_verified_at = now() WHERE email = '%s'" % email)
    out = [None] * a.burst
    retried = [None] * a.burst
    barrier = threading.Barrier(a.burst)

    def login(i):
        barrier.wait()
        t0 = time.monotonic()
        s = post("/api/auth/login", {"email": email, "password": PASSWORD}, "198.51.100.%d" % (i + 1))
        out[i] = (s, (time.monotonic() - t0) * 1000)
        if s == 401 and a.retry_after_ms > 0:
            time.sleep(a.retry_after_ms / 1000)
            retried[i] = post("/api/auth/login", {"email": email, "password": PASSWORD}, "198.51.100.%d" % (i + 1))

    threads = [threading.Thread(target=login, args=(i,)) for i in range(a.burst)]
    for th in threads:
        th.start()
    for th in threads:
        th.join()
    key = hashlib.sha256(email.encode()).hexdigest()
    stored = psql("SELECT coalesce(max(failures),0) FROM auth_subject_bucket WHERE subject_key='%s' AND scope='LOGIN'" % key)
    statuses = {}
    for s, _ in out:
        statuses[s] = statuses.get(s, 0) + 1
    rej = sorted(ms for s, ms in out if s == 401)
    ok = sorted(ms for s, ms in out if s == 200)
    rows.append({"trial": t, "ok": statuses.get(200, 0), "rejected": statuses.get(401, 0), "statuses": statuses,
                 "stored_after": int(stored or 0), "retried": sum(1 for r in retried if r is not None),
                 "retried_ok": sum(1 for r in retried if r == 200),
                 "rejected_max_ms": round(rej[-1]) if rej else None, "ok_p50_ms": round(ok[len(ok) // 2]) if ok else None})
    time.sleep(0.5)
print(json.dumps({"label": a.label, "burst": a.burst, "ok": [r["ok"] for r in rows],
                  "rejected": [r["rejected"] for r in rows], "stored_after": [r["stored_after"] for r in rows],
                  "retried_ok": [r["retried_ok"] for r in rows], "retry_after_ms": a.retry_after_ms,
                  "rows": rows}))
