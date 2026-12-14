#!/usr/bin/env python3
"""Two-instance SLO and fault matrix.

For each scenario the runner:
  1. seeds a fresh seller SKU on one location and resets the provider stub,
  2. starts the canary probe and a k6 checkout run against both instances,
  3. injects one fault in the middle of the run, restores it, and records the
     real fault window,
  4. waits for the stack to converge and audits the invariants in audit.py,
  5. writes per-scenario JSON and an aggregated Markdown report.

The run must hold the host measure lock. `run.sh` acquires it; calling this
script directly is for a stack that is already up and already locked.

Usage:
  matrix.py --state $ATLAS_LOCAL/cache/chaos/state.env --mode baseline --out DIR
  matrix.py --state ... --mode matrix --scenarios db-stop,redis-stop
"""

import os as _os
import sys as _sys
_sys.path.insert(0, _os.path.join(_os.path.dirname(_os.path.abspath(__file__)), '../lib'))
import atlas_local  # noqa: E402
import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
import time
import urllib.parse
import uuid

from audit import Audit, add_provider_stub, convergence_probe, unsettled_attempts
from chaoslib import (
    create_account,
    refresh_if_needed,
    create_seller_profile,
    http_json,
    labelled_stacks,
    load_state,
    loadavg,
    psql,
    seed_seller_sku,
    wait_http,
)
from slo import markdown as slo_markdown
from slo import summarize as slo_summarize

HERE = os.path.dirname(os.path.abspath(__file__))
COMPOSE = os.path.join(HERE, "compose.yaml")
STACK = os.path.join(HERE, "stack.sh")

SCENARIOS = {
    "control": {"warmup": 20, "hold": 10, "total": 60, "fault": "none"},
    "db-stop": {"warmup": 20, "hold": 10, "total": 70, "fault": "db-stop"},
    "db-restart": {"warmup": 20, "hold": 8, "total": 70, "fault": "db-restart"},
    "redis-stop": {"warmup": 20, "hold": 10, "total": 70, "fault": "redis-stop"},
    "redis-restart": {"warmup": 20, "hold": 8, "total": 70, "fault": "redis-restart"},
    "paypal-timeout": {"warmup": 20, "hold": 14, "total": 75, "fault": "paypal-timeout"},
    "paypal-5xx": {"warmup": 20, "hold": 10, "total": 70, "fault": "paypal-5xx"},
    "rolling-restart": {"warmup": 20, "hold": 30, "total": 150, "planned_hold": 95,
                        "fault": "rolling-restart"},
}
BASELINE_CFG = {"warmup": 30, "hold": 10, "total": 120, "fault": "none"}


def log(message):
    print(f"[matrix] {message}", file=sys.stderr, flush=True)


def compose_env(state):
    env = dict(os.environ)
    env["DOCKER_HOST"] = state.get("DOCKER_HOST") or os.environ.get(
        "DOCKER_HOST", "unix://" + os.path.expanduser("~/.colima/default/docker.sock"))
    env["ORDER_DB_PASSWORD"] = state["ORDER_DB_PASSWORD"]
    env["LOCATION_DB_PASSWORD"] = state["LOCATION_DB_PASSWORD"]
    env["CHAOS_TAG"] = state.get("CHAOS_PROJECT", "atlas-chaos")
    env["PROMETHEUS_CONFIG"] = os.path.join(
        state.get("CHAOS_WORK", atlas_local.path("cache", "chaos")),
        "prometheus", "prometheus.yml")
    return env


def compose(state, *args, timeout=120):
    return subprocess.run(
        ["docker", "compose", "-p", state["CHAOS_PROJECT"], "-f", COMPOSE, *args],
        capture_output=True, text=True, env=compose_env(state), timeout=timeout)


def stack_cmd(state, *args, timeout=600):
    env = compose_env(state)
    env["CHAOS_WORK"] = state["CHAOS_WORK"]
    env["ATLAS_REPO"] = os.path.abspath(os.path.join(HERE, "..", ".."))
    return subprocess.run(["bash", STACK, *args], capture_output=True, text=True,
                          env=env, timeout=timeout)


def wait_order_db(state, timeout=90):
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            psql(state, "order", "SELECT 1", timeout=10)
            return True
        except Exception:
            time.sleep(1)
    return False


def write_epoch(path, epoch_ms):
    with open(path, "w", encoding="utf-8") as handle:
        handle.write(str(int(epoch_ms)))


def snapshot_pg(state):
    try:
        rows = psql(state, "order", """
            SELECT coalesce(state, 'null'), count(*)
            FROM pg_stat_activity GROUP BY 1 ORDER BY 1""")
        long_running = psql(state, "order", """
            SELECT count(*) FROM pg_stat_activity
            WHERE state = 'active' AND query_start < now() - interval '2 seconds'""")[0][0]
        longest = psql(state, "order", """
            SELECT coalesce(round(max(extract(epoch FROM now() - query_start))::numeric, 2), 0)
            FROM pg_stat_activity WHERE state = 'active'""")[0][0]
        return {"states": {row[0]: int(row[1]) for row in rows},
                "activeOver2s": int(long_running), "longestQuerySeconds": float(longest)}
    except Exception as error:  # DB stopped: the failure itself is the observation
        return {"unreachable": type(error).__name__}


def snapshot_prometheus(state, start_epoch, end_epoch):
    try:
        with open(os.path.join(HERE, "promql.json"), encoding="utf-8") as handle:
            queries = json.load(handle)
    except OSError:
        return {}
    result = {}
    for entry in queries:
        params = urllib.parse.urlencode({
            "query": entry["query"],
            "start": f"{start_epoch:.0f}",
            "end": f"{max(start_epoch, end_epoch):.0f}",
            "step": "2",
        })
        response = http_json(
            "GET", f"{state['PROMETHEUS_URL']}/api/v1/query_range?{params}", timeout=15)
        if response["status"] != 200:
            result[entry["name"]] = {"error": f"HTTP {response['status']}"}
            continue
        series = ((response["json"] or {}).get("data") or {}).get("result") or []
        values = []
        for item in series:
            for _, value in item.get("values") or []:
                try:
                    values.append(float(value))
                except (TypeError, ValueError):
                    continue
        if not values:
            result[entry["name"]] = {"agg": entry.get("agg", "max"), "value": None}
        else:
            result[entry["name"]] = {
                "agg": entry.get("agg", "max"),
                "value": round(
                    {"max": max, "min": min, "last": lambda v: v[-1]}.get(
                        entry.get("agg", "max"), max)(values), 3),
                "samples": len(values),
            }
    return result


def stub_stats(state):
    response = http_json("GET", f"{state['STUB_URL']}/__stats", timeout=10)
    return response["json"] if response["status"] == 200 else {}


def stub_fault(state, payload):
    return http_json("POST", f"{state['STUB_URL']}/__admin/fault", payload, timeout=10)


def java_uuid3(name):
    digest = hashlib.md5(name.encode("utf-8")).digest()
    return str(uuid.UUID(bytes=digest, version=3))


class Runner:
    def __init__(self, state, out_dir, rate, vus, settle_timeout):
        self.state = state
        self.out = out_dir
        self.rate = rate
        self.vus = vus
        self.settle_timeout = settle_timeout
        self.tag = time.strftime("chaos-%Y%m%d-%H%M%S")
        self.password = state["ACCOUNT_PASSWORD"]
        self.buyers = []
        self.canary = None
        self.seller = None
        self.seller_id = None

    # ------------------------------------------------------------- seeding --
    def seed_accounts(self):
        base = self.state["APP_A_URL"]
        log(f"creating seller and {self.vus} buyer(s) via {base}")
        self.seller = create_account(
            self.state, base, f"{self.tag}-seller@example.test", self.password)
        self.seller_id = create_seller_profile(base, self.seller)
        for index in range(1, self.vus + 1):
            self.buyers.append(create_account(
                self.state, base, f"{self.tag}-b{index}@example.test", self.password))
        self.canary = create_account(
            self.state, base, f"{self.tag}-canary@example.test", self.password)
        for buyer in self.buyers + [self.canary]:
            if not buyer["buyerRef"]:
                raise RuntimeError("account login returned no buyerRef")

    def seed_sku(self, scenario, locations, total_seconds):
        sku = f"{self.tag}-{scenario}"
        stock = self.rate * total_seconds + 300
        self.seller = refresh_if_needed(self.state["APP_A_URL"], self.seller)
        seed_seller_sku(self.state, self.state["APP_A_URL"], self.seller["accessToken"],
                        self.seller_id, sku, 10000, stock, locations=locations)
        return sku

    # --------------------------------------------------------------- faults --
    def inject(self, scenario, cfg, run_dir):
        state = self.state
        action = cfg["fault"]
        start_ms = int(time.time() * 1000)
        write_epoch(os.path.join(run_dir, "fault-start"), start_ms)
        detail = {"action": action, "error": None}
        try:
            if action == "none":
                time.sleep(cfg["hold"])
            elif action == "db-stop":
                log("stopping order-postgres")
                compose(state, "stop", "-t", "2", "order-postgres")
                time.sleep(cfg["hold"])
                compose(state, "start", "order-postgres")
                if not wait_order_db(state):
                    raise RuntimeError("order-postgres did not accept connections after start")
            elif action == "db-restart":
                log("restarting order-postgres")
                compose(state, "restart", "-t", "5", "order-postgres")
                if not wait_order_db(state):
                    raise RuntimeError("order-postgres did not accept connections after restart")
                time.sleep(cfg["hold"])
            elif action == "redis-stop":
                log("stopping redis")
                compose(state, "stop", "-t", "1", "redis")
                time.sleep(cfg["hold"])
                compose(state, "start", "redis")
            elif action == "redis-restart":
                log("restarting redis")
                compose(state, "restart", "-t", "1", "redis")
                time.sleep(cfg["hold"])
            elif action == "paypal-timeout":
                log("injecting provider timeout on authorize+capture")
                stub_fault(state, {"mode": "timeout", "delayMs": 12000,
                                   "phases": ["authorize", "capture"]})
                time.sleep(cfg["hold"])
                stub_fault(state, {"mode": "none"})
            elif action == "paypal-5xx":
                log("injecting provider 5xx on authorize+capture")
                stub_fault(state, {"mode": "5xx", "status": 500,
                                   "phases": ["authorize", "capture"]})
                time.sleep(cfg["hold"])
                stub_fault(state, {"mode": "none"})
            elif action == "rolling-restart":
                log("rolling restart: app A")
                result = stack_cmd(state, "restart-app", "a")
                if result.returncode != 0:
                    raise RuntimeError(f"restart app A failed: {result.stderr[-400:]}")
                log("rolling restart: app B")
                result = stack_cmd(state, "restart-app", "b")
                if result.returncode != 0:
                    raise RuntimeError(f"restart app B failed: {result.stderr[-400:]}")
                time.sleep(cfg["hold"])
            else:
                raise RuntimeError(f"unknown fault {action}")
        except Exception as error:  # keep the run; the audit decides
            detail["error"] = f"{type(error).__name__}: {error}"
            log(f"fault injection failed: {detail['error']}")
        finally:
            try:
                stub_fault(state, {"mode": "none"})
            except Exception:
                pass
        end_ms = int(time.time() * 1000)
        write_epoch(os.path.join(run_dir, "fault-end"), end_ms)
        detail.update({"startMs": start_ms, "endMs": end_ms,
                       "durationSeconds": round((end_ms - start_ms) / 1000, 1)})
        return detail

    # ------------------------------------------------------------ scenario --
    def run_scenario(self, name, cfg, index):
        state = self.state
        run_dir = os.path.join(self.out, name)
        os.makedirs(run_dir, exist_ok=True)
        for stale in ("fault-start", "fault-end", "probe-stop"):
            try:
                os.remove(os.path.join(run_dir, stale))
            except OSError:
                pass
        locations = ("A",) if index % 2 == 0 else ("B",)
        sku = self.seed_sku(name, locations, cfg["total"])
        stub = http_json("POST", f"{state['STUB_URL']}/__reset", timeout=10)
        if stub["status"] != 200:
            raise RuntimeError("provider stub reset failed")

        buyers_file = os.path.join(run_dir, "buyers.json")
        with open(buyers_file, "w", encoding="utf-8") as handle:
            json.dump(self.buyers, handle)
        os.chmod(buyers_file, 0o600)

        summary_path = os.path.join(run_dir, "summary.json")
        k6_log = open(os.path.join(run_dir, "k6.log"), "w", encoding="utf-8")
        started_epoch = int(time.time())
        t0_ms = int(time.time() * 1000)
        fault_start_planned = t0_ms + cfg["warmup"] * 1000
        fault_end_planned = fault_start_planned + max(
            cfg.get("planned_hold", cfg["hold"]), 10) * 1000
        env = dict(os.environ)
        env.update({
            "BASE_URLS": f"{state['APP_A_URL']},{state['APP_B_URL']}",
            "SKU_ID": sku,
            "SELLER_ID": self.seller_id,
            "RUN_ID": f"{self.tag}-{name}",
            "BUYERS_FILE": buyers_file,
            "DURATION": f"{cfg['total']}s",
            "RATE": str(self.rate),
            "VUS": str(self.vus),
            "UNIT_PRICE_WON": "10000",
            "SUMMARY_FILE": summary_path,
            "STUB_URL": state["STUB_URL"],
            "FAULT_START_EPOCH_MS": str(fault_start_planned),
            "FAULT_END_EPOCH_MS": str(fault_end_planned),
            "RECOVERY_MS": "20000",
        })
        load_before = loadavg()
        labels_before = labelled_stacks()
        log(f"[{name}] k6 {self.rate}/s for {cfg['total']}s, SKU {sku}")
        k6_args = ["k6", "run", "--quiet", "--no-color",
                   "--summary-trend-stats", "avg,min,med,p(90),p(95),p(99),max"]
        for key in ("BASE_URLS", "SKU_ID", "SELLER_ID", "RUN_ID", "BUYERS_FILE",
                    "DURATION", "RATE", "VUS", "UNIT_PRICE_WON", "SUMMARY_FILE",
                    "FAULT_START_EPOCH_MS", "FAULT_END_EPOCH_MS", "RECOVERY_MS",
                    "STUB_URL"):
            k6_args += ["-e", f"{key}={env[key]}"]
        k6 = subprocess.Popen(k6_args + [os.path.join(HERE, "checkout.js")],
                              env=env, stdout=k6_log, stderr=subprocess.STDOUT)

        probe_dir = os.path.join(run_dir, "probe")
        os.makedirs(probe_dir, exist_ok=True)
        probe = subprocess.Popen([
            sys.executable, os.path.join(HERE, "probe.py"),
            "--state", state["_path"], "--buyer-ref", self.canary["buyerRef"],
            "--buyer-token", self.canary["accessToken"], "--seller-id", self.seller_id,
            "--buyer-refresh", self.canary.get("refreshToken", ""),
            "--buyer-expires-ms", str(self.canary.get("expiresAtMs", 0)),
            "--auth-base", state["APP_A_URL"],
            "--stub", state["STUB_URL"],
            "--sku-id", f"{self.tag}-canary", "--out", probe_dir,
            "--duration", str(cfg["total"] + 45), "--interval", "3",
        ], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

        # Wait for the warm-up window, then inject. The probe reads the fault
        # files directly, so a variable-length fault (rolling restart) is exact
        # for the recovery measurement.
        delay = fault_start_planned / 1000.0 - time.time()
        if delay > 0:
            time.sleep(delay)
        pg_before = snapshot_pg(state)
        fault = self.inject(name, cfg, run_dir)
        pg_during = snapshot_pg(state)
        k6_exit = k6.wait()
        k6_log.close()

        # Stop the canary before waiting for convergence so its in-flight
        # attempt is included in the audit and cannot add a capture afterwards.
        try:
            open(os.path.join(probe_dir, "probe-stop"), "w").close()
        except OSError:
            pass
        try:
            probe.wait(timeout=60)
        except subprocess.TimeoutExpired:
            probe.kill()

        # Convergence: PAID checkouts must have a CLAIMED workflow, CAPTURED
        # attempts and one journal. Poll rather than sleep a fixed time.
        converge_started = time.time()
        pending = None
        while time.time() - converge_started < self.settle_timeout:
            try:
                scoped = [b["buyerRef"] for b in self.buyers] + [self.canary["buyerRef"]]
                pending = convergence_probe(state, scoped, started_epoch - 5)
                unsettled = unsettled_attempts(state, scoped, started_epoch - 5)
                if unsettled:
                    pending += unsettled
            except Exception:
                pending = None
            if pending == 0:
                break
            time.sleep(2)
        converge_seconds = round(time.time() - converge_started, 1)

        load_after = loadavg()
        labels_after = labelled_stacks()

        audit = Audit(state, [b["buyerRef"] for b in self.buyers]
                      + [self.canary["buyerRef"]], [sku, f"{self.tag}-canary"],
                      f"{self.tag}-{name}", since_epoch=started_epoch - 5)
        audit_error = None
        try:
            result = audit.run()
            add_provider_stub(result, stub_stats(state))
        except Exception as error:  # a broken audit is a failed scenario, not a crash
            audit_error = f"{type(error).__name__}: {error}"
            log(f"[{name}] audit failed: {audit_error}")
            result = {
                "error": audit_error,
                "checkouts": {"states": {}, "paid": 0},
                "attempts": {"states": {}, "multi_captured": 0, "multi_capture_ids": 0},
                "journals": {"multi": 0, "unbalanced": 0},
                "workflows": {"states": {}, "paid_not_claimed": 0, "paid_missing": 0,
                              "stuck": 0},
                "commands": {"states": {}, "paid_not_claimed": 0, "multi_remote": 0},
                "orders": {"paid_checkouts_without_order": 0},
                "location": {},
                "remote": {"missing": 0, "not_claimed": 0},
                "provider": {},
                "invariants": {"audit_error": 1},
                "verdicts": {"audit_error": {"value": 1, "pass": False}},
            }

        recovery = None
        timeline = os.path.join(probe_dir, "timeline.jsonl")
        if summary_path and os.path.exists(summary_path):
            slo = slo_summarize(summary_path, timeline,
                                fault_start_ms=fault["startMs"],
                                fault_end_ms=fault["endMs"],
                                planned_sessions=self.rate * cfg["total"])
            recovery = slo.get("recoverySeconds")
        else:
            slo = {"error": "k6 produced no summary", "phases": {}}

        pass_invariants = all(item["pass"] for item in result["verdicts"].values())
        recovered_ok = recovery is not None and recovery <= 60
        scenario = {
            "name": name,
            "sku": sku,
            "locations": list(locations),
            "config": cfg,
            "fault": fault,
            "k6Exit": k6_exit,
            "auditError": audit_error,
            "convergenceSeconds": converge_seconds,
            "convergencePending": pending,
            "slo": slo,
            "audit": result,
            "pass": bool(pass_invariants and recovered_ok),
            "host": {
                "loadBefore": round(load_before, 2),
                "loadAfter": round(load_after, 2),
                "labelsBefore": labels_before,
                "labelsAfter": labels_after,
                "contaminated": (
                    any(label != state.get("CHAOS_PROJECT", "atlas-chaos")
                        for label in labels_before + labels_after)
                    or load_before > 12 or load_after > 12),
            },
            "pg": {"before": pg_before, "duringFault": pg_during,
                   "after": snapshot_pg(state)},
            "prometheus": snapshot_prometheus(
                state, started_epoch, int(time.time())),
            "startedEpoch": started_epoch,
        }
        with open(os.path.join(run_dir, "scenario.json"), "w", encoding="utf-8") as handle:
            json.dump(scenario, handle, indent=2, ensure_ascii=False)
        log(f"[{name}] invariants {'PASS' if pass_invariants else 'FAIL'}, "
            f"recovery {recovery}s, pending {pending}")
        return scenario

    def run(self, scenarios, cfgs=None):
        wait_http(f"{self.state['APP_A_MGMT_URL']}/actuator/health", tries=30)
        wait_http(f"{self.state['APP_B_MGMT_URL']}/actuator/health", tries=30)
        self.seed_accounts()
        # The canary SKU is seeded on both locations with generous stock.
        seed_seller_sku(self.state, self.state["APP_A_URL"], self.seller["accessToken"],
                        self.seller_id, f"{self.tag}-canary", 10000, 2000,
                        locations=("A", "B"))
        results = []
        for index, name in enumerate(scenarios):
            cfg = (cfgs or {}).get(name) or SCENARIOS[name]
            try:
                results.append(self.run_scenario(name, cfg, index))
            except Exception as error:  # keep the remaining scenarios and report it
                message = f"{type(error).__name__}: {error}"
                log(f"[{name}] scenario failed before audit: {message}")
                results.append({
                    "name": name, "sku": "", "locations": [], "config": cfg,
                    "fault": {"action": cfg["fault"], "durationSeconds": None,
                              "error": message},
                    "k6Exit": None, "auditError": message,
                    "convergenceSeconds": None, "convergencePending": None,
                    "slo": {"phases": {}, "completion": {}, "overall": {},
                            "recoverySeconds": None},
                    "audit": {"error": message, "invariants": {"scenario_error": 1},
                              "verdicts": {"scenario_error": {"value": 1, "pass": False}},
                              "checkouts": {"states": {}, "paid": 0},
                              "attempts": {"states": {}, "multi_captured": 0,
                                           "multi_capture_ids": 0},
                              "journals": {"multi": 0, "unbalanced": 0},
                              "workflows": {"states": {}, "paid_not_claimed": 0,
                                            "paid_missing": 0, "stuck": 0},
                              "commands": {"states": {}, "paid_not_claimed": 0,
                                           "multi_remote": 0},
                              "orders": {"paid_checkouts_without_order": 0},
                              "location": {}, "remote": {}, "provider": {}},
                    "pass": False,
                    "host": {"loadBefore": loadavg(), "loadAfter": loadavg(),
                             "labelsBefore": [], "labelsAfter": [],
                             "contaminated": True},
                    "pg": {}, "prometheus": {}, "startedEpoch": int(time.time()),
                })
        return results


def report(results, out_dir, mode):
    lines = [f"# 2-instance chaos report ({mode})", ""]
    lines += [
        "이 파일은 `load-tests/chaos/matrix.py`가 생성한다. 원자료 JSON은 같은 실행 디렉터리에 있고 저장소에 넣지 않는다.",
        "",
        "## 요약",
        "",
        "| 시나리오 | 불변식 | p95 ms | p99 ms | 오류율 | 완료율 | 복구 s | fault s |",
        "|---|---|---|---|---|---|---|---|",
    ]
    for item in results:
        after = item["slo"].get("phases", {}).get("after", {})
        completion = item["slo"].get("completion", {})
        lines.append(
            "| {name} | {verdict} | {p95} | {p99} | {err} | {cr} | {rec} | {fd} |".format(
                name=item["name"],
                verdict="PASS" if item["pass"] else "FAIL",
                p95=fmt(after.get("p95")),
                p99=fmt(after.get("p99")),
                err=pct(item["slo"].get("overall", {}).get("httpFailedRate")),
                cr=pct(completion.get("rate")),
                rec=fmt(item["slo"].get("recoverySeconds")),
                fd=fmt(item["fault"].get("durationSeconds")),
            ))
    lines += ["", "## 시나리오별", ""]
    for item in results:
        lines += [f"### {item['name']}", ""]
        lines.append(f"- 구성: SKU `{item['sku']}` (location {', '.join(item['locations'])})")
        lines.append(f"- fault: `{item['fault']['action']}` "
                     f"{item['fault']['durationSeconds']}s"
                     + (f", error `{item['fault']['error']}`" if item["fault"].get("error") else ""))
        lines.append(f"- k6 exit {item['k6Exit']}, 수렴 대기 {item['convergenceSeconds']}s, "
                     f"잔여 pending {item['convergencePending']}")
        lines.append(f"- load1 전/후 {item['host']['loadBefore']}/{item['host']['loadAfter']}, "
                     f"오염 {item['host']['contaminated']}")
        lines += ["", slo_markdown(item["slo"]), ""]
        invariants = item["audit"]["invariants"]
        lines += ["| 불변식 | 값 | 판정 |", "|---|---|---|"]
        for name, value in invariants.items():
            lines.append(f"| {name} | {value} | "
                         f"{'PASS' if item['audit']['verdicts'][name]['pass'] else 'FAIL'} |")
        audits = item["audit"]
        lines += [
            "",
            f"- checkout: {audits['checkouts']['states']}",
            f"- attempt: {audits['attempts']['states']}, 다중 capture id "
            f"{audits['attempts']['multi_capture_ids']}, 다중 CAPTURED "
            f"{audits['attempts']['multi_captured']}",
            f"- journal: {audits['journals']}",
            f"- workflow: {audits['workflows']['states']}",
            f"- provider: {audits['provider']}",
            "",
        ]
    text = "\n".join(lines)
    with open(os.path.join(out_dir, "report.md"), "w", encoding="utf-8") as handle:
        handle.write(text)
    with open(os.path.join(out_dir, "report.json"), "w", encoding="utf-8") as handle:
        json.dump({"mode": mode, "scenarios": results}, handle, indent=2, ensure_ascii=False)
    return text


def fmt(value):
    return "-" if value is None else f"{float(value):.1f}"


def pct(value):
    return "-" if value is None else f"{float(value) * 100:.2f}%"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--state", default=atlas_local.path("cache", "chaos", "state.env"))
    parser.add_argument("--mode", choices=("baseline", "matrix"), default="baseline")
    parser.add_argument("--scenarios", default="")
    parser.add_argument("--out", required=True)
    parser.add_argument("--rate", type=int, default=2)
    parser.add_argument("--vus", type=int, default=8)
    parser.add_argument("--settle-timeout", type=int, default=90)
    args = parser.parse_args()

    if shutil.which("k6") is None:
        sys.exit("k6 is required (brew install k6)")
    state = load_state(args.state)
    for key in ("APP_A_URL", "APP_B_URL", "APP_A_MGMT_URL", "APP_B_MGMT_URL",
                "STUB_URL", "MAIL_URL", "PROMETHEUS_URL", "PROMETHEUS_URL"):
        if not state.get(key):
            sys.exit(f"state is missing {key}; run stack.sh up")
    os.makedirs(args.out, exist_ok=True)

    cfgs = {}
    if args.scenarios:
        names = [name.strip() for name in args.scenarios.split(",") if name.strip()]
    elif args.mode == "baseline":
        names = ["control"]
        cfgs = {"control": BASELINE_CFG}
    else:
        names = list(SCENARIOS)
    unknown = [name for name in names if name not in SCENARIOS]
    if unknown:
        sys.exit(f"unknown scenarios: {unknown}")

    runner = Runner(state, args.out, args.rate, args.vus, args.settle_timeout)
    results = runner.run(names, cfgs)
    text = report(results, args.out, args.mode)
    print(text)
    failures = [item["name"] for item in results if not item["pass"]]
    if failures:
        print(f"\nFAILED scenarios: {', '.join(failures)}", file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
