"""#1334: run one local, isolated integration JVM per arm; offline reports never invoke Gradle."""
import argparse
import csv
import datetime as dt
import fcntl
import json
import math
import os
from pathlib import Path
import platform
import random
import re
import statistics
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[4]
OUTPUT = ROOT / ".local/out/issue-1334"
CLASS = "com.atlas.payment.BillingRecoveryIsolationIntegrationTest"
XML = f"TEST-{CLASS}.xml"
ARMS = ("A0", "A1", "B0", "B1")
TABLE = ("1243", "2314", "3421", "4132")
FILES = ("manifest.json", "billing.csv", "recovery.csv", "timeline.csv", "pools.csv",
         "scheduler.log", "gradle.log", XML, "launch.json")
UNSET = ("ATLAS_TEST_SHARD", "FX_STUB_LATENCY_MS", "PAYPAL_BASE_URL", "ATLAS_PAYPAL_CAPTURE_BASE_URL",
         "ATLAS_PAYMENT_PAYPAL_BASE_URL", "ATLAS_PAYMENT_PAYPAL_CAPTURE_BASE_URL",
         "ATLAS_PAYMENT_BOK_ECOS_BASE_URL", "ATLAS_DB_SLOW_QUERY_THRESHOLD_MS", "SPRING_DATASOURCE_URL",
         "SPRING_DATASOURCE_HIKARI_JDBC_URL", "SPRING_DATASOURCE_JNDI_NAME", "SPRING_FLYWAY_URL",
         "SPRING_APPLICATION_JSON")


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def write_json(path, value):
    path.write_text(json.dumps(value, indent=2, ensure_ascii=False, allow_nan=False) + "\n", encoding="utf-8")


def load_rows(path):
    with path.open(newline="", encoding="utf-8") as stream:
        return list(csv.DictReader(stream))


def timestamp(value):
    # JVM Instant: 0, 3, 6 or 9 decimals. DB evidence has microsecond precision.
    if not value or not value.endswith("Z"):
        raise ValueError("UTC timestamp missing")
    return dt.datetime.fromisoformat(re.sub(r"(\.\d{6})\d+Z$", r"\1Z", value)[:-1] + "+00:00")


def ms(later, earlier):
    return round((timestamp(later) - timestamp(earlier)).total_seconds() * 1000, 3)


def ranks(values):
    ordered = sorted(values)
    if not ordered or not all(math.isfinite(item) for item in ordered):
        raise ValueError("empty/non-finite sample")
    return {f"p{level}": ordered[math.ceil(len(ordered) * level / 100) - 1] for level in (50, 95, 99)} | {
        "max": ordered[-1]}


def sequence(blocks, seed):
    if blocks < 5:
        raise ValueError("at least five complete blocks required")
    permutations = [TABLE[i % len(TABLE)] for i in range(blocks)]
    random.Random(seed).shuffle(permutations)
    return [[ARMS[int(index) - 1] for index in order] for order in permutations]


def xml_state(path):
    suite = ET.parse(path).getroot()
    cases = suite.findall("testcase")
    if (suite.get("name") != CLASS or len(cases) != 1 or int(suite.get("tests", "0")) != 1
            or int(suite.get("skipped", "0")) or cases[0].find("skipped") is not None):
        raise ValueError("test skipped, missing or wrong class")
    return ("failed" if int(suite.get("failures", "0")) or int(suite.get("errors", "0"))
            or cases[0].find("failure") is not None or cases[0].find("error") is not None else "passed")


def save_filtered_xml(source, out):
    # Preserve case and outcome, never copy provider messages, request payloads or environment values.
    suite = ET.parse(source).getroot()
    safe = ET.Element("testsuite", {k: v for k, v in suite.attrib.items()
                                    if k in ("name", "tests", "time", "errors", "skipped", "failures")})
    for case in suite.findall("testcase"):
        node = ET.SubElement(safe, "testcase", {k: v for k, v in case.attrib.items()
                                               if k in ("name", "classname", "time")})
        for child in case:
            if child.tag in ("failure", "skipped", "error"):
                ET.SubElement(node, child.tag)
    ET.ElementTree(safe).write(out / XML, encoding="utf-8", xml_declaration=True)


def trace_metrics(arm, manifest, events, invalid, failures):
    by = {key: [row for row in events if row["stage"] == key]
          for key in ("reference", "recovery", "billing", "lookup", "acquire")}
    for stage in ("recovery", "billing"):
        by[stage].sort(key=lambda e: int(e["tick"]))
        if not by[stage] or [int(e["tick"]) for e in by[stage]] != list(range(1, 1 + len(by[stage]))):
            raise ValueError("missing/duplicated poll sequence")
        if len(by[stage]) < 2:
            failures.append(stage + "-not-advancing")
        period = 1000 if stage == "recovery" else 10000
        for previous, current in zip(by[stage], by[stage][1:]):
            if abs(ms(current["planned"], previous["finish"]) - period) > 50:
                invalid.append("not-fixed-delay")
        if any(e["outcome"] != "returned" for e in by[stage]):
            failures.append("scheduler-exception")
    for e in events:
        if (e["stage"] not in by or int(e["elapsed_ns"]) < 0 or int(e["mono_ns"]) < 0
                or ms(e["finish"], e["start"]) < 0):
            invalid.append("invalid-trace")
    first, billing = by["recovery"][0], by["billing"][0]
    start = manifest["start"]
    if ms(first["planned"], start) != 0 or ms(billing["planned"], start) != 4000:
        invalid.append("wrong-first-start")
    common = arm.startswith("A")
    for e in by["billing"] + by["recovery"]:
        prefix = ("atlas-payment-recovery-" if common or e["stage"] == "recovery"
                  else "atlas-subscription-billing-")
        if not e["thread"].startswith(prefix):
            invalid.append("wrong-pool")
    if (billing["thread"] == first["thread"]) != common:
        invalid.append("worker-identity")
    if common and ms(billing["start"], first["finish"]) < 0:
        invalid.append("impossible-poll-overlap")
    if sorted(ms(e["planned"], start) for e in by["reference"]) != [4000, 14000]:
        invalid.append("missing-independent-reference")
    if not by["acquire"] or not any(e["thread"] == billing["thread"] for e in by["acquire"]):
        invalid.append("no-acquisition-trace")
    if not any(e["thread"] == first["thread"] for e in by["acquire"]):
        invalid.append("no-recovery-acquisition")
    if any(e["outcome"] != "ok" for e in by["acquire"]):
        failures.append("connection-error")
    delayed = arm.endswith("1")
    if sorted(int(e["tick"]) for e in by["lookup"]) != list(range(1, 9)):
        invalid.append("not-eight-lookups")
    if any(e["outcome"] != "ok" for e in by["lookup"]):
        failures.append("lookup-error")
    for e in by["lookup"]:
        if e["thread"] != first["thread"] or ms(e["start"], first["start"]) < 0 or ms(first["finish"], e["finish"]) < 0:
            invalid.append("lookup-not-in-first-poll")
        if delayed and int(e["elapsed_ns"]) < 2_990_000_000:
            invalid.append("delay-not-observed")
    if delayed and (ms(first["start"], start) > 4000 or ms(first["finish"], start) < 14000):
        invalid.append("insufficient-coverage")
    if abs(ms(first["finish"], manifest["recovery_finish"])) > 1:
        invalid.append("inconsistent-finish")
    return {
        "ticks": {stage: len(by[stage]) for stage in ("lookup", "billing", "recovery", "acquire")},
        "first_poll_start_lag_ms": ms(first["start"], start),
        "first_poll_ms": int(first["elapsed_ns"]) / 1_000_000,
        "billing_start_lag_ms": ms(billing["start"], billing["planned"]),
        "billing_during_poll": ms(first["finish"], billing["start"]) >= 0 and ms(billing["start"], first["start"]) >= 0,
        "billing_tick_lag_ms": ranks([ms(e["start"], e["planned"]) for e in by["billing"]]),
        "max_acquire_ms": max((int(e["elapsed_ns"]) / 1_000_000 for e in by["acquire"]), default=None),
        "max_billing_queue": max(int(e["queue"]) for e in by["billing"]),
    }


def assess(folder, arm, sha):
    invalid, failures = [], []
    result = {"arm": arm, "invalid": invalid, "failures": failures}
    try:
        manifest = read_json(folder / "manifest.json")
        invalid.extend(manifest["invalid"])
        failures.extend(manifest["failures"])
        if not all((folder / name).is_file() for name in FILES):
            raise ValueError("missing evidence files")
        launch = read_json(folder / "launch.json")
        xml = xml_state(folder / XML)
        if launch["sha"] != sha or launch["arm"] != arm:
            invalid.append("wrong-source-or-arm")
        if (launch["returncode"] != 0 or xml != "passed") and not failures and not invalid:
            invalid.append("unexplained-junit-failure")
        expected = {"condition": arm, "automatic": False, "subscriptions": 25, "registered": 8,
                    "billing_s": 10, "recovery_s": 1, "hikari_max": 10, "connection_timeout_ms": 500,
                    "arm": "shared" if arm.startswith("A") else "separate",
                    "delay_ms": 3000 if arm.endswith("1") else 0}
        if any(manifest[key] != value for key, value in expected.items()):
            invalid.append("fixture-or-setting-mismatch")
        if max(manifest["clock_before_us"], manifest["clock_after_us"]) > 10000:
            invalid.append("clock-bound")
        if (ms(manifest["due"], manifest["start"]) != 3000 or ms(manifest["cutoff"], manifest["start"]) != 84000
                or ms(manifest["relative_cutoff"], manifest["recovery_finish"]) != 60000):
            invalid.append("window-mismatch")
        result["resources"] = [manifest[k] for k in ("java", "postgres", "cpu", "heap_max_bytes")]
        if any(manifest[k] for k in ("scheduler_warnings", "extra_posts", "control_errors", "captures", "journals")):
            failures.append("warning-or-side-effect")
        if manifest["attempts_including_warmup"] != 9 or manifest["invoices_including_warmup"] != 26:
            failures.append("global-count")
        jobs = load_rows(folder / "recovery.csv")
        bills = load_rows(folder / "billing.csv")
        if len({r["attempt_id"] for r in jobs}) != 8 or len(jobs) != 8:
            invalid.append("job-identities")
        if len({r["subscription_id"] for r in bills}) != 25 or len(bills) != 25:
            invalid.append("billing-identities")
        result["closed"] = sum(r["by_cutoff"] == "true" for r in jobs)
        result["closed_relative"] = sum(r["by_relative"] == "true" for r in jobs)
        for job in jobs:
            if (job["job"], job["payment"], job["checkout"], job["order_state"], job["available"],
                    job["reserved"], job["claimed"], job["journals"], job["correct"]) != (
                    "COMPLETED", "VOIDED", "FAILED", "FAILED", "1", "0", "0", "0", "true"):
                failures.append("recovery-state")
            if job["stage"] != "APPLY":
                failures.append("not-applied")
            if not job["commit"]:
                if job["job"] == "COMPLETED":
                    invalid.append("missing-job-commit")
                else:
                    failures.append("not-closed")
            else:
                if ms(job["commit"], manifest["cutoff"]) > 0 or job["by_cutoff"] != "true":
                    failures.append("recovery-cutoff")
                if job["job"] == "COMPLETED" and ((job["by_relative"] == "true") !=
                                                  (ms(job["commit"], manifest["relative_cutoff"]) <= 0)):
                    invalid.append("relative-job-window")
            if int(job["gets"]) < 1:
                invalid.append("missing-get")
            elif int(job["gets"]) > 1:
                failures.append("unexpected-retry")
        result["by_cutoff"] = sum(int(row["by_cutoff"]) for row in bills)
        result["by_relative"] = sum(int(row["by_relative"]) for row in bills)
        result["eventual"] = sum(int(row["total"]) for row in bills)
        for row in bills:
            if row["due"] != manifest["due"] or ms(row["due"], row["period_start"]) != 30 * 86400000:
                invalid.append("unmatched-due")
            if row["expected_amount_won"] != "78000":
                invalid.append("wrong-nominal-amount")
            if row["total"] != "1" or row["amount_won"] != "78000" or row["correct"] != "true":
                failures.append("invoice-state")
            if row["total"] == "0":
                failures.append("missing-invoice")
                continue
            if not all(row[key] for key in ("commit", "model", "seen")):
                invalid.append("missing-invoice-time")
                continue
            if (ms(row["commit"], row["model"]) < 0 or ms(row["seen"], row["commit"]) < 0):
                invalid.append("clock-reversal")
            if (row["by_relative"] == "1") != (ms(row["commit"], manifest["relative_cutoff"]) <= 0):
                invalid.append("relative-invoice-window")
            if ms(row["model"], row["due"]) < 0:
                failures.append("early-invoice")
            if row["by_cutoff"] != "1" or ms(row["commit"], manifest["cutoff"]) > 0:
                failures.append("late-invoice")
        if len(bills) == 25 and all(row["total"] == "1" and row["seen"] and row["commit"] and row["model"]
                                    for row in bills):
            for key, lhs, rhs in (("latency_ms", "commit", "due"), ("model_lag_ms", "model", "due"),
                                  ("model_to_commit_ms", "commit", "model"), ("visibility_ms", "seen", "commit")):
                result[key] = ranks([ms(row[lhs], row[rhs]) for row in bills])
        pools = load_rows(folder / "pools.csv")
        if (not pools or ms(pools[0]["at"], manifest["start"]) > 0
                or ms(pools[-1]["at"], manifest["cutoff"]) < 0
                or ms(pools[-1]["at"], manifest["relative_cutoff"]) < 0):
            invalid.append("sampling-window")
        else:
            gaps = [ms(b["at"], a["at"]) for a, b in zip(pools, pools[1:])]
            result["sample_n"] = len(pools)
            result["sample_max_gap_ms"] = max(gaps, default=0)
            if len(pools) < math.floor(ms(pools[-1]["at"], pools[0]["at"]) / 1000):
                invalid.append("incomplete-sampling")
            if (not gaps or min(gaps) < 0 or any(int(a["mono_ns"]) >= int(b["mono_ns"])
                                                 for a, b in zip(pools, pools[1:]))):
                invalid.append("sampling-order")
            if any(int(row[key]) for row in pools for key in ("captures", "journals", "inventory_errors")):
                failures.append("money-or-inventory")
            result["maxima"] = {key: max(float(r[key]) for r in pools) for key in
                                ("active", "pending", "db_locks", "oldest_ms", "provider_oldest_ms",
                                 "apply_oldest_ms", "billing_threads", "recovery_threads")}
            result["deltas"] = {key: float(pools[-1][key]) - float(pools[0][key]) for key in
                                ("resumed", "gc_ms", "timeouts", "poll_failures", "recovery_ms", "acquire_ms", "claim_ms")}
            maxima = result["maxima"]
            if (maxima["recovery_threads"] != 1 or maxima["billing_threads"] != int(arm.startswith("B"))
                    or result["deltas"]["claim_ms"] <= 0 or result["deltas"]["recovery_ms"] <= 0
                    or result["deltas"]["acquire_ms"] <= 0):
                invalid.append("missing-worker-evidence")
            if result["deltas"]["resumed"] != 8:
                invalid.append("resumed-counter")
            if result["deltas"]["timeouts"] or result["deltas"]["poll_failures"]:
                failures.append("pool-or-poll-error")
        result.update(trace_metrics(arm, manifest, load_rows(folder / "timeline.csv"), invalid, failures))
    except (OSError, ValueError, TypeError, KeyError, IndexError, ET.ParseError, csv.Error) as exc:
        invalid.append("missing-or-malformed-" + type(exc).__name__)
    result["invalid"] = sorted(set(invalid))
    result["failures"] = sorted(set(failures))
    return result


def paired(arms):
    failures = sorted({why for arm in arms for why in arm["failures"]})
    invalid = sorted({why for arm in arms for why in arm["invalid"]})
    if len(arms) != 4 or sorted(arm["arm"] for arm in arms) != list(ARMS):
        invalid.append("incomplete-block")
    if len({tuple(arm.get("resources", [])) for arm in arms}) != 1:
        invalid.append("resources-changed")
    block = {"arms": arms, "invalid": invalid, "failures": failures}
    if invalid or failures:
        block["verdict"] = "unsafe" if failures else "invalid"
        return block
    by = {arm["arm"]: arm for arm in arms}
    delta_a = by["A1"]["latency_ms"]["p95"] - by["A0"]["latency_ms"]["p95"]
    delta_b = by["B1"]["latency_ms"]["p95"] - by["B0"]["latency_ms"]["p95"]
    b1 = by["B1"]["latency_ms"]["p95"]
    # 1초(예정 시작−due)를 제외한 여유가 19초인 같은 보호 상한을 무장애에도 적용한다.
    if any(by[k]["latency_ms"]["p95"] > 20000 for k in ("A0", "B0")):
        verdict = "slow-baseline"
    elif b1 > 20000 or delta_b > 5000 or not by["B1"]["billing_during_poll"]:
        verdict = "not-protected"
    elif delta_a < 10000:
        verdict = "inconclusive"
    else:
        verdict = "supported"
    block.update(delta_A_ms=round(delta_a, 3), delta_B_ms=round(delta_b, 3), B1_ms=b1,
                 difference_ms=round(delta_a - delta_b, 3), verdict=verdict)
    return block


def summarize(blocks, expected):
    valid = [b for b in blocks if b["verdict"] != "invalid"]
    count = sum(b["verdict"] == "supported" for b in valid)
    report = {"blocks": blocks, "expected": expected, "valid": len(valid), "supported": count}
    for key in ("delta_A_ms", "delta_B_ms", "difference_ms", "B1_ms"):
        data = [b[key] for b in valid if key in b]
        if data:
            report[key] = {"n": len(data), "median": statistics.median(data), "min": min(data), "max": max(data)}
    signatures = {tuple(a.get("resources", [])) for b in valid for a in b["arms"]}
    if any(b["failures"] for b in blocks):
        report["verdict"] = "unsafe"
    elif len(valid) != expected or expected < 5 or len(signatures) != 1:
        report["verdict"] = "incomplete-or-mixed"
    elif count == expected:
        report["verdict"] = "supported"
    elif any(b["verdict"] == "not-protected" for b in valid):
        report["verdict"] = "not-protected"
    else:
        report["verdict"] = "inconclusive"
    return report


def evaluate(out):
    config = read_json(out / "matrix.json")
    orders = sequence(config["blocks"], config["seed"])
    if orders != config["orders"]:
        raise ValueError("matrix order mismatch")
    blocks = []
    for index, order in enumerate(orders, 1):
        for attempt in (1, 2):
            path = out / f"block-{index:02d}-{attempt}"
            if not path.is_dir():
                if attempt == 1:
                    blocks.append(dict(index=index, attempt=attempt, **paired([])))
                break
            arms = [assess(path / f"{pos}-{arm}", arm, config["sha"]) for pos, arm in enumerate(order, 1)]
            block = paired(arms)
            blocks.append(dict(index=index, attempt=attempt, **block))
            if block["verdict"] != "invalid":
                if attempt == 1 and (out / f"block-{index:02d}-2").exists():
                    raise ValueError("unexpected retry of valid block")
                break
    stats = summarize(blocks, len(orders))
    stats["config"] = config
    write_json(out / "report.json", stats)
    print(json.dumps({k: v for k, v in stats.items() if k not in ("config", "blocks")}, ensure_ascii=False))
    return 0 if stats["verdict"] == "supported" else 1


def command(*argv):
    return subprocess.check_output(argv, cwd=ROOT, text=True, timeout=30).strip()


def source():
    if command("git", "--no-optional-locks", "status", "--porcelain"):
        raise ValueError("Use the clean implementation worktree for every arm")
    return command("git", "rev-parse", "HEAD")


def docker_resources():
    # No acquire/release helper, cleanup, remote Docker host or host-wide operation.
    endpoint = os.environ.get("DOCKER_HOST") or command(
        "docker", "context", "inspect", "--format", "{{.Endpoints.docker.Host}}")
    if not endpoint.startswith("unix://") or os.environ.get("DOCKER_CONTEXT"):
        raise ValueError("local default Docker socket only")
    running = command("docker", "ps", "--format", "{{.ID}}")
    if running:
        raise ValueError("Use an idle Docker host; do not stop other workloads")
    return command("docker", "info", "--format", "{{.NCPU}} {{.MemTotal}} {{.ServerVersion}}")


def launch(path, arm, config):
    if source() != config["sha"] or docker_resources() != config["docker"]:
        raise ValueError("Source, container environment or workload changed")
    path.mkdir()
    xml = ROOT / "Atlas-application/build/test-results/test" / XML
    old = (xml.stat().st_ino, xml.stat().st_mtime_ns) if xml.exists() else None
    env = dict(os.environ, ATLAS_TEST_FORKS="1", BILLING_ISOLATION="1",
               BILLING_CONDITION=arm, BILLING_OUT=str(path))
    start = dt.datetime.now(dt.timezone.utc).isoformat()
    # Do not archive Gradle stdout, JVM properties or the raw test XML.
    run = subprocess.run(["./gradlew", "--no-daemon", ":Atlas-application:test", "--rerun-tasks",
                          "--tests", CLASS], cwd=ROOT, env=env, text=True, stdout=subprocess.PIPE,
                         stderr=subprocess.STDOUT, errors="replace", timeout=1200, check=False)
    filtered = [line for line in run.stdout.splitlines() if re.fullmatch(
        r"BUILD (SUCCESSFUL|FAILED) in [\dhms .]+|> Task :Atlas-application:test( FAILED)?", line)]
    (path / "gradle.log").write_text("\n".join(filtered) + "\n", encoding="utf-8")
    write_json(path / "launch.json", {"arm": arm, "sha": config["sha"], "started": start,
               "finished": dt.datetime.now(dt.timezone.utc).isoformat(), "returncode": run.returncode})
    if xml.is_file() and old != (xml.stat().st_ino, xml.stat().st_mtime_ns):
        save_filtered_xml(xml, path)
    if source() != config["sha"]:
        raise ValueError("source changed while measuring")
    return assess(path, arm, config["sha"])


def matrix(out, blocks, seed):
    for key in UNSET:
        if os.environ.get(key, "").strip():
            raise ValueError(f"unset {key} before starting")
    orders = sequence(blocks, seed)
    out.mkdir(parents=True, exist_ok=True)
    if any(entry.name != "pilot" for entry in out.iterdir()):
        raise ValueError("Choose a fresh matrix directory; existing evidence is immutable")
    with (OUTPUT / "matrix.lock").open("a", encoding="utf-8") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        config = {"sha": source(), "docker": docker_resources(), "blocks": blocks, "seed": seed,
                  "orders": orders, "os": platform.system(), "arch": platform.machine(), "cores": os.cpu_count(),
                  "forks": 1, "provider": "JUnit MockWebServer (loopback)", "pg": "postgres:18.6"}
        write_json(out / "matrix.json", config)
        for index, order in enumerate(orders, 1):
            for attempt in (1, 2):
                path = out / f"block-{index:02d}-{attempt}"
                path.mkdir()
                arms = []
                for pos, arm in enumerate(order, 1):
                    print(f"{path.name} {pos}/4 {arm}", flush=True)
                    try:
                        result = launch(path / f"{pos}-{arm}", arm, config)
                    except (ValueError, OSError, subprocess.SubprocessError, ET.ParseError) as error:
                        write_json(path / "interrupted.json", {"arm": arm, "error": type(error).__name__})
                        evaluate(out)
                        raise
                    arms.append(result)
                    # Outcomes are not measurement errors. Preserve and stop on any safety breach.
                    if result["failures"]:
                        return evaluate(out)
                    if result["invalid"]:
                        break
                    time.sleep(2)  # allow only this completed test JVM's container teardown to finish
                block = paired(arms)
                write_json(path / "block.json", block)
                if block["verdict"] == "slow-baseline":
                    return evaluate(out)
                if block["verdict"] != "invalid":
                    break
                if attempt == 2:
                    return evaluate(out)
                time.sleep(2)
    return evaluate(out)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    run = commands.add_parser("matrix")
    run.add_argument("--seed", type=int, default=20261216)
    run.add_argument("--blocks", type=int, default=8)
    for command_parser in (run, commands.add_parser("report")):
        command_parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    out = args.out.resolve()
    if OUTPUT.resolve() not in out.parents or OUTPUT.resolve() != OUTPUT:
        parser.error("use a fresh nonsymlinked path below .local/out/issue-1334")
    if args.action == "report":
        return evaluate(out)
    return matrix(out, args.blocks, args.seed)


if __name__ == "__main__":
    sys.exit(main())
