#!/usr/bin/env python3
# 원본 이관(EXP-118), 이 PR에서 실행하지 않음. 실행 조건은 README.md 참조.
"""A-cost cell (EXP-118 H1f): what a burst of WRONG-password logins on one subject costs other requests.

Per trial: a fresh subject gets `--burst` wrong logins at once (fresh origins, origin limit never binds) while a
probe thread sends GET /actuator/health to the same instance every 20 ms from 300 ms before the burst until
300 ms after its last response. Counts verified attempts (stored subject counter), burst wall time (first send to
last response), rejected-attempt latency, and probe latency inside the burst window (p50, p99, max).

usage: auth_cost.py --base URL --probe URL --burst 90 --trials 5 --label L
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
ap.add_argument("--probe", required=True)
ap.add_argument("--burst", type=int, default=90)
ap.add_argument("--origins", type=int, default=9)
ap.add_argument("--trials", type=int, default=5)
ap.add_argument("--warmup", type=int, default=1)
ap.add_argument("--label", default="")
a = ap.parse_args()
DB = os.environ.get("MIA_DB_NAME", "atlas")


def stored(email):
    key = hashlib.sha256(email.encode()).hexdigest()
    sql = "SELECT coalesce(max(failures),0) FROM auth_subject_bucket WHERE subject_key='%s' AND scope='LOGIN'" % key
    r = subprocess.run(["docker", "exec", "-i", "atlasexp-mia-pg", "psql", "-U", "atlas", "-d", DB, "-qAt", "-c", sql],
                       capture_output=True, text=True, check=True)
    return int(r.stdout.strip() or 0)


def call(req):
    t0 = time.monotonic()
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            s = r.status
    except urllib.error.HTTPError as e:
        s = e.code
    except Exception:
        s = -1
    return s, t0, time.monotonic()


def pct(xs, p):
    if not xs:
        return None
    xs = sorted(xs)
    return round(xs[min(len(xs) - 1, int(round(p * (len(xs) - 1))))])


rows = []
for t in range(-a.warmup, a.trials):
    email = "cost-%s@example.test" % uuid.uuid4().hex[:12]
    prefix = "10.%d.%d." % (uuid.uuid4().int % 250 + 1, uuid.uuid4().int % 250 + 1)
    res = [None] * a.burst
    bar = threading.Barrier(a.burst + 1)

    def login(i):
        body = json.dumps({"email": email, "password": "wrong-password-%d" % i}).encode()
        req = urllib.request.Request(a.base + "/api/auth/login", data=body, method="POST",
                                     headers={"Content-Type": "application/json",
                                              "X-Forwarded-For": prefix + str(i % a.origins + 1)})
        bar.wait()
        res[i] = call(req)

    probes = []
    stop = threading.Event()

    def probe():
        while not stop.is_set():
            s, t0, t1 = call(urllib.request.Request(a.probe))
            probes.append((s, t0, t1))
            time.sleep(0.02)

    pt = threading.Thread(target=probe)
    pt.start()
    time.sleep(0.3)
    ths = [threading.Thread(target=login, args=(i,)) for i in range(a.burst)]
    for th in ths:
        th.start()
    bar.wait()
    b0 = time.monotonic()
    for th in ths:
        th.join()
    b1 = max(r[2] for r in res)
    time.sleep(0.3)
    stop.set()
    pt.join()
    verified = stored(email)
    rej = sorted((r[2] - r[1]) * 1000 for r in res if r[0] == 401)
    inside = [(p[2] - p[1]) * 1000 for p in probes if p[1] < b1 and p[2] > b0]
    statuses = {}
    for r in res:
        statuses[str(r[0])] = statuses.get(str(r[0]), 0) + 1
    if t < 0:
        continue
    rows.append({"trial": t, "verified": verified, "statuses": statuses, "burst_wall_ms": round((b1 - b0) * 1000),
                 "login_p50_ms": pct([(r[2] - r[1]) * 1000 for r in res], 0.5), "rejected_max_ms": pct(rej, 1.0),
                 "probe_n": len(inside), "probe_p50_ms": pct(inside, 0.5), "probe_p99_ms": pct(inside, 0.99),
                 "probe_max_ms": pct(inside, 1.0), "probe_non200": sum(1 for p in probes if p[0] != 200)})
    time.sleep(0.5)
print(json.dumps({"label": a.label, "burst": a.burst, "verified": [r["verified"] for r in rows],
                  "burst_wall_ms": [r["burst_wall_ms"] for r in rows],
                  "probe_p50_ms": [r["probe_p50_ms"] for r in rows], "probe_p99_ms": [r["probe_p99_ms"] for r in rows],
                  "probe_max_ms": [r["probe_max_ms"] for r in rows], "rows": rows}))
