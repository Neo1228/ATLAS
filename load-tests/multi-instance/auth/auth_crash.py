#!/usr/bin/env python3
# 원본 이관(EXP-118), 이 PR에서 실행하지 않음. 실행 조건은 README.md 참조.
"""A-crash cell (EXP-118 H1e): kill -9 one instance while wrong-password logins are being verified.

Two fresh accounts X and Y get `--per` wrong-password logins each, all released together; `--kill-ms` after the
release the instance gets SIGKILL. phantom = stored counter - 401 responses actually received (attempts whose slot
was taken but whose result never came back). After a restart: X logs in with the right password (does a success
clear the phantom?), Y waits until its window has ended and fails once (does the window end clear it?).
The instance must run with ATLAS_AUTH_THROTTLE_WINDOW=PT<window>S. Prints one JSON line per trial.

usage: auth_crash.py --jar JAR --trials 3 --per 5 --kill-ms 25 --window 60 --label L

Migrated copy of the EXP-118 H1e harness. ATLAS_REPO is the repository root; app.sh and paypal.env are
expected next to this file (they are not part of this migration). ATLAS_MIA_OUT is the experiment artifact
root; this script reads <ATLAS_MIA_OUT>/pids/app1.pid. Not executed in this PR.
"""
import os as _os
import sys as _sys
_sys.path.insert(0, _os.path.join(_os.path.dirname(_os.path.abspath(__file__)), '../../lib'))
import atlas_local  # noqa: E402
import argparse
import hashlib
import json
import os
import signal
import subprocess
import threading
import time
import urllib.error
import urllib.request
import uuid

ap = argparse.ArgumentParser()
ap.add_argument("--jar", required=True)
ap.add_argument("--trials", type=int, default=3)
ap.add_argument("--per", type=int, default=5)
ap.add_argument("--kill-ms", type=int, default=25)
ap.add_argument("--window", type=int, default=60)
ap.add_argument("--label", default="")
a = ap.parse_args()
REPO = os.environ.get("ATLAS_REPO") or os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", ".."))
H = os.path.join(REPO, "load-tests", "multi-instance", "auth")
OUT = os.environ.get("ATLAS_MIA_OUT") or atlas_local.path("out", "mia")
BASE = "http://127.0.0.1:18101"
PASSWORD = "long-enough-password-123"
PENV = [l.strip() for l in open(H + "/paypal.env") if l.strip() and not l.startswith("#")]
ENV = PENV + ["ATLAS_AUTH_THROTTLE_WINDOW=PT%dS" % a.window]


def psql(sql):
    return subprocess.run(["docker", "exec", "-i", "atlasexp-mia-pg", "psql", "-U", "atlas", "-d", "atlas", "-qAt", "-c", sql],
                          capture_output=True, text=True, check=True).stdout.strip()


def post(path, body, origin):
    req = urllib.request.Request(BASE + path, data=json.dumps(body).encode(), method="POST",
                                 headers={"Content-Type": "application/json", "X-Forwarded-For": origin})
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            return r.status
    except urllib.error.HTTPError as e:
        return e.code
    except Exception:
        return -1


def stored(email):
    key = hashlib.sha256(email.encode()).hexdigest()
    return int(psql("SELECT coalesce(max(failures),0) FROM auth_subject_bucket WHERE subject_key='%s' AND scope='LOGIN'" % key) or 0)


def account():
    email = "crash-%s@example.test" % uuid.uuid4().hex[:12]
    post("/api/auth/signup", {"email": email, "password": PASSWORD}, "203.0.113.251")
    psql("UPDATE user_account SET email_verified_at = now() WHERE email = '%s'" % email)
    return email


def start():
    subprocess.run([H + "/app.sh", "start", "1", a.jar] + ENV, check=True)
    subprocess.run([H + "/app.sh", "wait", "1"], check=True, capture_output=True)


subprocess.run([H + "/app.sh", "stop", "1"])
time.sleep(4)
start()
for t in range(a.trials):
    x, y = account(), account()
    jobs = [(x, i) for i in range(a.per)] + [(y, i) for i in range(a.per)]
    out = {}
    barrier = threading.Barrier(len(jobs) + 1)

    def attempt(email, i):
        barrier.wait()
        out[(email, i)] = post("/api/auth/login", {"email": email, "password": "wrong-password-%d" % i},
                               "198.51.100.%d" % (i + 1 + (0 if email == x else 50)))

    threads = [threading.Thread(target=attempt, args=j) for j in jobs]
    for th in threads:
        th.start()
    pid = int(open(os.path.join(OUT, "pids", "app1.pid")).read())
    barrier.wait()
    time.sleep(a.kill_ms / 1000.0)
    os.kill(pid, signal.SIGKILL)
    killed_at = time.monotonic()
    for th in threads:
        th.join()
    got = {e: sum(1 for (em, _), s in out.items() if em == e and s == 401) for e in (x, y)}
    after_kill = {e: stored(e) for e in (x, y)}
    phantom = {e: after_kill[e] - got[e] for e in (x, y)}
    start()
    x_login = post("/api/auth/login", {"email": x, "password": PASSWORD}, "198.51.100.200")
    x_after_success = stored(x)
    wait = max(0.0, a.window + 2 - (time.monotonic() - killed_at))
    time.sleep(wait)
    y_fail = post("/api/auth/login", {"email": y, "password": "wrong-password-late"}, "198.51.100.201")
    y_after_window = stored(y)
    print(json.dumps({"label": a.label, "trial": t, "per_subject": a.per, "kill_ms": a.kill_ms,
                      "received_401": [got[x], got[y]], "stored_after_kill": [after_kill[x], after_kill[y]],
                      "phantom": [phantom[x], phantom[y]], "x_correct_login": x_login,
                      "x_stored_after_success": x_after_success, "y_late_wrong": y_fail,
                      "y_stored_after_window_plus_one_wrong": y_after_window}), flush=True)
subprocess.run([H + "/app.sh", "stop", "1"])
