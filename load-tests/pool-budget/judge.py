"""계획 정답표와 정상 비교군을 분리 판정. 실험이 끝나기 전이나 증거 누락 시 승인을 내지 않는다."""

import argparse
from collections import Counter
import hashlib
import json
import math
from pathlib import Path

PHASES = ("stable", "overlap", "replaced")
TOPOLOGIES = ("same", "split", "pooled")
NODES = {"old1", "old2", "next"}
ROLES = {"primary": 10, "reservation-status": 5, "catalog-query": 5}


def schedule(topologies, pairs):
    return [{"id": f"{topology}-{pair:02}-{arm}", "topology": topology, "pair": pair, "arm": arm}
            for topology in topologies for pair in range(1, pairs + 1) for arm in ("AB" if pair % 2 else "BA")]


def check_case(report, expected):
    problems = Counter()
    if report["decision"] != expected["decision"]:
        problems["totalDecision"] += 1
    valid = {}
    for dimension, values in expected["series"].items():
        for phase, demand in zip(PHASES, values, strict=True):
            limit = expected["limits"][dimension]
            decision = "UNKNOWN" if limit is None else "OVER" if demand > limit else "WITHIN"
            valid[phase, dimension] = demand, limit, decision
    seen = set()
    for row in report["rows"]:
        identity = row["phase"], f'{row["kind"]}:{row["target"]}'
        if identity in seen:
            problems["duplicates"] += 1
        seen.add(identity)
        if identity not in valid:
            problems["unexpected"] += 1
            continue
        demand, limit, wanted = valid[identity]
        if (demand, limit) != (row["demand"], row["limit"]):
            problems["arithmetic"] += 1
        if row["headroom"] != (None if limit is None else limit - demand):
            problems["headroom"] += 1
        if wanted != row["decision"]:
            problems[{"OVER": "missedOver", "WITHIN": "falseAlarm", "UNKNOWN": "missedUnknown"}[wanted]] += 1
        if wanted == "UNKNOWN" and not row["reasons"]:
            problems["unknownWithoutReason"] += 1
    if valid.keys() - seen:
        problems["missing"] = len(valid.keys() - seen)
    return dict(problems)


def normal_case(topology, golden):
    series = dict(golden["series"])
    limits = dict(golden["limits"])
    series["SERVER:inventory"] = [10, 10, 10]
    limits["SERVER:inventory"] = 10
    if topology == "same":
        limits["SERVER:app"] = 60
    if topology == "pooled":
        series["SERVER:app"] = [24, 24, 24]
        limits["SERVER:app"] = 24
    return {"series": series, "limits": limits, "decision": "WITHIN"}


def read(path):
    return json.loads(path.read_text())


def records(path):
    return [json.loads(line) for line in path.read_text().splitlines()]


def require(value, reason):
    if not value:
        raise ValueError(reason)


def percentile(samples, p):
    return sorted(samples)[max(0, math.ceil(p * len(samples) / 100) - 1)] if samples else None


def traffic(samples, end, count):
    original = {row["seq"]: row for row in samples if not row["retry"]}
    retried = {row["seq"]: row for row in samples if row["retry"]}
    require(len(original) == end["iterations"] and len(original) + len(retried) == len(samples), "sample counts")
    require(0 <= end["dropped"] <= count - len(original), "generator counts")
    require(all(seq in original and original[seq]["operation"] == row["operation"] and
                original[seq]["status"] in (0, 503) and row["operation"] in {"checkout", "reservation"}
                for seq, row in retried.items()), "invalid retries")
    require(all(0 <= seq < count and row["operation"] == (
        "search" if seq % 10 < 4 else "status" if seq % 10 < 7 else "checkout" if seq % 10 < 9 else "reservation"
    ) for seq, row in original.items()), "input drift")
    require(all(math.isfinite(s["ms"]) and s["ms"] >= 0 for s in samples), "invalid duration")
    data = {}
    for operation in ("search", "status", "checkout", "reservation"):
        primary = [row for row in original.values() if row["operation"] == operation]
        require(primary, "missing operation")
        latency = [row["ms"] for row in primary]
        data[operation] = {
            "p50": percentile(latency, 50), "p95": percentile(latency, 95), "p99": percentile(latency, 99),
            "attempts": len(primary), "statuses": dict(Counter(str(s["status"]) for s in primary)),
            "retryAfter503": sum(s["status"] == 503 and s["retryAfter"] for s in primary),
            "retryStatuses": dict(Counter(str(s["status"]) for s in retried.values() if s["operation"] == operation)),
        }
    return {"operations": data, "retries": len(retried), "notStarted": count - len(original),
            "dropped": end["dropped"], "retryableFailures": sum(s["status"] in {0, 503} for s in samples)}


def first_reserved(ledger, samples, denominator):
    cohort = {f"pb-co-{s['seq'] // 10 * 2 + (s['seq'] % 10 - 7)}" for s in samples
              if s["operation"] == "checkout" and not s["retry"]}
    keys = [row["key"] for row in ledger["evidence"]]
    require(ledger["submitted"] == len(keys) and set(keys).issubset(cohort), "unknown checkout key")
    require(not ledger["missingTimestamp"], "commit timestamp missing")
    distinct = {row["key"] for row in ledger["evidence"]
                if row["commitMs"] is not None and row["commitMs"] <= ledger["deadline"]}
    require(len(distinct) <= denominator and ledger["first"] >= len(distinct), "reconciliation mismatch")
    violations = [key for key in ("duplicate", "unmatched", "directDuplicates") if ledger[key]]
    if len(keys) != len(set(keys)) or ledger["first"] != len(distinct):
        violations.append("duplicateCompletion")
    if not distinct:
        violations.append("noCompletion")
    return {"first": len(distinct), "denominator": denominator, "rate": len(distinct) / denominator,
            "notCommitted": denominator - len(set(keys)), "violations": violations,
            **{k: ledger[k] for k in ("expiredAfter", "pending", "failed", "direct", "directReserved")}}


def observations(directory, topology, events, start, cutoff):
    rows = records(directory / "observations.jsonl")
    dbs = {"db", "inventory", "read"} if topology == "split" else {"db", "inventory"}
    peak, windows, gaps = {}, Counter(), Counter()

    def maximum(key, value):
        require(math.isfinite(value), "invalid metric")
        peak[key] = max(value, peak.get(key, value))

    previous = start
    for row in rows:
        at, phase = row["at"], row["phase"]
        require(phase in PHASES and at - previous < 5000, "observation gap")
        previous = at
        if at < start:
            continue
        if row["missing"]:
            gaps[phase] += 1
            continue
        require(set(row["db"]) == dbs, "missing DB")
        for target, stats in row["db"].items():
            require(abs(stats["dbMs"] - at) < 3000, "host/DB clock skew")
            for key in ("active", "idle", "idleTx", "lockWait", "sessions"):
                maximum(f"{target}:{key}", stats[key])
        maximum("pendingCheckouts", row["db"]["db"]["progress"]["pending"])
        if topology == "pooled":
            for key in ("waiting", "maxwait", "active"):
                maximum("txn:" + key, row["pooler"]["txn"][key])
        for node, metrics in row["nodes"].items():
            maximum("recoveryAge", metrics["recoveryAge"])
            for role, expected in ROLES.items():
                require(metrics[f"{role}:max"] == expected, "observed pool maximum changed")
                for key in ("active", "pending", "connections", "timeouts"):
                    maximum(f"{node}:{role}:{key}", metrics[f"{role}:{key}"])
        if phase == "stable" and set(row["nodes"]) == {"old1", "old2"}:
            windows[phase] += 1
        if phase == "overlap" and set(row["nodes"]) == NODES and events["admit"] <= at < events["exclude"]:
            windows[phase] += 1
        if phase == "replaced" and set(row["nodes"]) == {"old2", "next"} and at >= events["released"]:
            windows[phase] += 1
    require(previous >= cutoff - 5000 and all(windows[p] > 0 for p in PHASES), "missing observation window")
    require(not gaps, "collector error: check raw samples")
    for db in dbs:
        events_log = records(directory / f"{db}-connections.jsonl")
        require(events_log, "missing connection events")
    return {"peak": peak, "windowSamples": dict(windows)}


def cell(root, run, manifest, preflight_at):
    directory = root / run["id"]
    topology = run["topology"]
    envelope = read(root / f"report-{topology}.json")
    runtime = read(directory / "runtime.json")
    require(runtime["inputDigest"] == envelope["inputDigest"], "runtime plan changed")
    if run["arm"] == "B":
        require(runtime["observed"] == {n: envelope["inventories"]["new" if n == "next" else "old"]
                                        for n in NODES}, "node fingerprint mismatch")
    events = read(directory / "events.json")
    samples = records(directory / "main.jsonl")
    main = read(directory / "main.json")
    start = main["start"]
    ledger = read(directory / "ledger.json")
    cutoff = start + (manifest["seconds"] + 120) * 1000
    require(ledger["deadline"] == cutoff and cutoff <= ledger["collected"] < cutoff + 5000, "cutoff drift")
    require(preflight_at < events["oldStart"] < events["old1Ready"] <= start, "preflight too late")
    require(events["old2Ready"] <= start and start + 60_000 <= events["nextStart"] <= start + 62_000,
            "start skew")
    require(events["nextStart"] < events["nextReady"] <= events["admit"] < events["exclude"] <= events["oldStop"]
            <= events["released"], "rollout ordering")
    require(start + 120_000 <= events["exclude"] <= start + 122_000, "exclusion skew")
    first = {node: min((s["at"] for s in samples if s["node"] == node), default=None) for node in NODES}
    require(all(v is not None for v in first.values()) and events["admit"] <= first["next"] < events["exclude"],
            "no real overlap / early admission")
    require({s["node"] for s in samples if events["admit"] <= s["at"] < events["exclude"]} >= NODES,
            "no three-node traffic")
    resources = read(directory / "resources.json")
    for service in NODES | {"db"}:
        require(resources[service]["nanoCpus"] == 2_000_000_000 and
                resources[service]["memory"] == (2 if service == "db" else 1) * 2**30, "unexpected cgroup limits")
    count = manifest["seconds"] * manifest["rate"]
    result = first_reserved(ledger, samples, count // 5)
    if events["oldExit"] not in (0, 143):
        result["violations"].append("forcedShutdown")
    return {**run, **result, **traffic(samples, main["end"], count), "resources": resources, "firstRequest": first,
            "releaseMs": events["released"] - events["exclude"],
            **observations(directory, topology, events, start, cutoff)}


def judge(root, expected):
    manifest = read(root / "manifest.json")
    require(set(expected) == {*TOPOLOGIES, "unknown"}, "incomplete expected cases")
    require(sorted(manifest["topologies"]) == sorted(TOPOLOGIES) and 3 <= manifest["pairs"] <= 10, "incomplete matrix")
    require((manifest["seed"], manifest["rate"], manifest["seconds"]) == (1336, 40, 180), "load parameters")
    require(manifest["base"] == "5d9d63ac27686c341274003c651ff2b2214ff9a0" and
            manifest["candidate"] != manifest["base"], "revision mismatch")
    require(manifest["runs"] == schedule(manifest["topologies"], manifest["pairs"]), "pair order")
    errors = {}
    for name, golden in expected.items():
        report = read(root / f"case-{name}.json")
        case = Path(__file__).resolve().parent / f"cases/{name}.json"
        require(report["inputDigest"] == hashlib.sha256(case.read_bytes()).hexdigest(), "case digest")
        errors[name] = check_case(report, golden)
        if name in TOPOLOGIES:
            report = read(root / f"report-{name}.json")
            require(report["inputDigest"] == hashlib.sha256((root / f"plan-{name}.json").read_bytes()).hexdigest(),
                    "normal digest")
            errors["normal-" + name] = check_case(report, normal_case(name, golden))
    preflight_at = read(root / "preflight.json")["at"]
    cells, pairs = [], []
    previous = preflight_at
    for run in manifest["runs"]:
        result = cell(root, run, manifest, preflight_at)
        require(min(result["firstRequest"].values()) > previous, "cells overlap")
        previous = read(root / run["id"] / "ledger.json")["collected"]
        cells.append(result)
        if len(cells) % 2 == 0:
            a, b = sorted(cells[-2:], key=lambda v: v["arm"])
            require(a["resources"] == b["resources"], "resource drift")
            delta = (b["first"] - a["first"]) * 100 / a["denominator"]
            pairs.append({"a": a["id"], "b": b["id"], "percentagePoints": delta,
                          "passed": delta >= -1 and not a["violations"] and not b["violations"]})
    passed = all(p["passed"] for p in pairs) and not any(errors.values())
    return {"decision": "PASS" if passed else "FAIL", "caseErrors": errors, "pairs": pairs, "cells": cells}


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--input", type=Path, required=True)
    parser.add_argument("--expected", type=Path, required=True)
    args = parser.parse_args()
    try:
        report = judge(args.input, read(args.expected))
    except (OSError, ValueError, KeyError, TypeError, IndexError, ZeroDivisionError) as exc:
        report = {"decision": "INVALID", "reason": str(exc) if type(exc) is ValueError else type(exc).__name__}
    print(json.dumps(report, allow_nan=False, indent=2, ensure_ascii=False))
    raise SystemExit({"PASS": 0, "FAIL": 1, "INVALID": 2}[report["decision"]])
