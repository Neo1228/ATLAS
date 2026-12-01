#!/usr/bin/env python3
# 원본 이관(EXP-118), 이 PR에서 실행하지 않음. 실행 조건은 README.md 참조.
"""Burst of wrong-password logins for ONE subject through the round-robin proxy.

Counts how many attempts were admitted past the subject limit (ADR-0048 subject axis).
Admitted attempts are read from auth_subject_bucket for that subject: before the fix every
admitted attempt records exactly one failure (all passwords are wrong); after the fix every
admitted attempt reserves exactly one slot. Either way the stored value is the number of
attempts that reached password verification. Latency per response is kept as a second signal.

usage: auth_burst.py --base URL --burst B --origins K --trials T [--limit 10]
"""
import argparse
import hashlib
import json
import os
import subprocess
import threading
import time
import urllib.request
import uuid

ap = argparse.ArgumentParser()
ap.add_argument("--base", required=True)
ap.add_argument("--burst", type=int, default=60)
ap.add_argument("--origins", type=int, default=6)
ap.add_argument("--trials", type=int, default=5)
ap.add_argument("--limit", type=int, default=10)
ap.add_argument("--label", default="")
ap.add_argument("--warmup", type=int, default=1, help="unrecorded trials first (JIT warm-up for the CPU signal)")
ap.add_argument("--pids", default="", help="comma-separated app PIDs whose CPU time is summed per burst")
args = ap.parse_args()


def login(email, origin, out, idx, barrier):
    body = json.dumps({"email": email, "password": "wrong-password-" + str(idx)}).encode()
    req = urllib.request.Request(args.base + "/api/auth/login", data=body, method="POST",
                                 headers={"Content-Type": "application/json", "X-Forwarded-For": origin})
    barrier.wait()
    t0 = time.monotonic()
    backend = ""
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            status = r.status
            backend = r.headers.get("X-Backend", "")
    except urllib.error.HTTPError as e:
        status = e.code
        backend = e.headers.get("X-Backend", "")
    except Exception:
        status = -1
    out[idx] = (status, (time.monotonic() - t0) * 1000, backend)


sys_path = os.path.dirname(os.path.abspath(__file__))
import sys
sys.path.insert(0, sys_path)
try:
    from cpu import cpu_seconds  # noqa: E402
except ImportError:  # cpu.py (macOS proc_pid_rusage) is not part of this migration
    def cpu_seconds(pid):
        raise RuntimeError("cpu.py is required for --pids and is not included in this copy")

PIDS = [p for p in args.pids.split(",") if p]


def cpu_total():
    return sum(cpu_seconds(p) for p in PIDS) if PIDS else 0.0


def stored(email):
    key = hashlib.sha256(email.encode()).hexdigest()
    sql = "SELECT coalesce(max(failures),0) FROM auth_subject_bucket WHERE subject_key='%s' AND scope='LOGIN'" % key
    r = subprocess.run(["docker", "exec", "-i", "atlasexp-mia-pg", "psql", "-U", "atlas", "-d", os.environ.get("MIA_DB_NAME", "atlas"), "-qAt",
                        "-c", sql], capture_output=True, text=True, check=True)
    return int(r.stdout.strip() or 0)


rows = []
for t in range(-args.warmup, args.trials):
    email = "burst-%s@example.test" % uuid.uuid4().hex[:12]

    def burst(subject=None, size=None):
        # fresh origins per burst so the origin limit (60 per window) never binds, across trials and cells
        subject, size = subject or email, size or args.burst
        prefix = "10.%d.%d." % (uuid.uuid4().int % 250 + 1, uuid.uuid4().int % 250 + 1)
        res = [None] * size
        bar = threading.Barrier(size)
        ths = [threading.Thread(target=login, args=(subject, prefix + str(i % args.origins + 1), res, i, bar))
               for i in range(size)]
        c0 = cpu_total()
        for th in ths:
            th.start()
        for th in ths:
            th.join()
        return res, cpu_total() - c0

    out, cpu_first = burst()
    admitted = stored(email)
    # second burst on the now-limited subject: every attempt is rejected before PBKDF2 in both codes, so
    # cpu_first - cpu_second is the CPU of the verified attempts only (request overhead cancels out)
    second, cpu_second = burst()
    second_admitted = stored(email) - admitted
    # same-trial calibration: 10 attempts (= the limit) on a fresh subject are all verified under either code
    _, cpu_five = burst("calib-%s@example.test" % uuid.uuid4().hex[:12], 10)
    per_attempt = cpu_five / 10
    est_verified = round((cpu_first - cpu_second) / per_attempt, 1) if per_attempt > 0 else None
    statuses = {}
    for s, _, _ in out:
        statuses[s] = statuses.get(s, 0) + 1
    backends = sorted({b for _, _, b in out if b})
    lat = sorted(ms for _, ms, _ in out)
    # independent of the counter: rejected attempts skip PBKDF2, so latencies split into a fast and a slow group.
    # Split at the largest gap between consecutive sorted latencies; slow = attempts that were verified.
    gaps = [(lat[i + 1] - lat[i], i) for i in range(len(lat) - 1)]
    cut = max(gaps)[1] if gaps else -1
    slow = len(lat) - (cut + 1)
    if t < 0:
        continue
    rows.append({"trial": t, "admitted": admitted, "overshoot": max(0, admitted - args.limit),
                 "cpu_first_s": round(cpu_first, 4), "cpu_second_s": round(cpu_second, 4),
                 "cpu_verified_s": round(cpu_first - cpu_second, 4), "second_admitted": second_admitted,
                 "cpu_per_verified_attempt_s": round(per_attempt, 4), "est_verified_by_cpu": est_verified,
                 "slow_by_gap": slow, "gap_ms": [round(lat[cut]), round(lat[cut + 1])] if gaps else None,
                 "statuses": statuses, "backends": backends,
                 "p50_ms": round(lat[len(lat) // 2]), "max_ms": round(lat[-1]),
                 "lat_ms": [round(x) for x in lat]})
    time.sleep(0.5)

summary = {"label": args.label, "burst": args.burst, "origins": args.origins, "trials": args.trials,
           "limit": args.limit, "admitted": [r["admitted"] for r in rows],
           "violating_trials": sum(1 for r in rows if r["admitted"] > args.limit),
           "max_admitted": max(r["admitted"] for r in rows),
           "statuses": rows[0]["statuses"], "backends": sorted({b for r in rows for b in r["backends"]}),
           "p50_ms": [r["p50_ms"] for r in rows], "slow_by_gap": [r["slow_by_gap"] for r in rows],
           "gap_ms": [r["gap_ms"] for r in rows], "cpu_verified_s": [r["cpu_verified_s"] for r in rows],
           "second_admitted": [r["second_admitted"] for r in rows],
           "est_verified_by_cpu": [r["est_verified_by_cpu"] for r in rows], "rows": rows}
print(json.dumps(summary))
