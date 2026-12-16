"""EXP-226: 격리한 PostgreSQL 시험에서 구독 경합의 대조군과 제안안을 교대로 실행한다."""
import argparse
import csv
import json
import math
import os
import statistics
import subprocess
import sys
from collections import Counter, defaultdict
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
COMMAND = [
    "./gradlew", "--max-workers=2", ":Atlas-application:test", "--rerun", "--tests",
    "com.atlas.order.subscription.SubscriptionRaceIntegrationTest.measureOrderedRacesAndContention",
]


def percentiles(values, scale):
    values = sorted(values)
    result = {"n": len(values)}
    for p in (50, 95, 99):
        result[f"p{p}Ms"] = round(values[math.ceil(len(values) * p / 100) - 1] / scale, 4) if values else None
    return result


def summarize(directory):
    manifest = json.loads((directory / "manifest.json").read_text())
    if manifest["dirty"] or not manifest["sha256"]:
        raise RuntimeError(f"unstable source: {directory.name}")
    times = defaultdict(list)
    acquisitions = defaultdict(list)
    outcomes = defaultdict(Counter)
    waits = defaultdict(list)
    order = Counter()
    size = keys = censored = 0
    completed = False
    with (directory / "events.jsonl").open() as events:
        for line in events:
            row = json.loads(line)
            if "waitLowerUs" in row:
                waits[f"change/{row['threads']}/{row['parents']}"].append(row["waitLowerUs"])
            if "valid" in row and row["trial"] >= 0:
                order["matched" if row["valid"] else "violations"] += 1
            size += row.get("bytesDelta", 0)
            keys += row.get("attempts", 0)
            censored += row.get("censored", 0)
            completed |= row.get("completed", False)
    if not completed or sum(order.values()) != 10 * manifest["repeats"]:
        raise RuntimeError(f"missing samples in {directory.name}")
    with (directory / "samples.csv").open() as samples:
        for row in csv.DictReader(samples):
            name = "/".join(row[k] for k in ("scenario", "workers", "parents"))
            times[name].append(int(row["duration_ns"]))
            if row["parent_ns"]:
                acquisitions[name].append(int(row["parent_ns"]))
            outcomes[name][row["outcome"]] += 1
    if len(times) != 10:
        raise RuntimeError(f"incomplete measurement matrix: {directory.name}")
    conditions = {}
    for name, values in times.items():
        counts = outcomes[name]
        conditions[name] = {
            "latency": percentiles(values, 1_000_000),
            "parent": percentiles(acquisitions[name], 1_000_000),
            "missingParent": len(values) - len(acquisitions[name]),
            "observedWaitLowerBound": percentiles(waits[name], 1_000),
            "outcomes": dict(counts),
            "commitPct": round(100 * counts["commit"] / len(values), 4),
            "unexpected": len(values) - counts["commit"] - counts["conflict"],
            "commitsPerSecond": counts["commit"] / manifest["seconds"] if name.startswith("change/") else None,
        }
    return {"sha": manifest["sha"], "variant": manifest["variant"], "order": dict(order),
            "censoredWaits": censored, "conditions": conditions, "keys": keys, "bytesDelta": size,
            "bytesPerKey": size / keys if keys else None}


def compare(pairs):
    deltas = defaultdict(list)
    for pair in pairs:
        a, b = pair["A"], pair["B"]
        if a["sha"] != b["sha"]:
            raise RuntimeError("different source revisions")
        for name, case in b["conditions"].items():
            base = a["conditions"][name]
            if name.startswith("history-"):
                deltas[name + "/p95DeltaMs"].append(case["latency"]["p95Ms"] - base["latency"]["p95Ms"])
            if name.startswith("change/8/"):
                if case["parent"]["p95Ms"] is None:
                    raise RuntimeError(f"missing parent measurements: {name}")
                deltas[name + "/parentP95Ms"].append(case["parent"]["p95Ms"])
                deltas[name + "/commitDropPp"].append(base["commitPct"] - case["commitPct"])
    report = {}
    for name, samples in deltas.items():
        budget = 10 if name.endswith("p95DeltaMs") else 100 if name.endswith("parentP95Ms") else 1
        report[name] = {"median": statistics.median(samples), "worst": max(samples), "budget": budget,
                        "overBudget": sum(x > budget for x in samples), "n": len(samples)}
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--profile", choices=["smoke", "full"], default="smoke")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()
    pair_count = 1 if args.profile == "smoke" else 5
    order = ["AB" if i % 2 == 0 else "BA" for i in range(pair_count)]
    if args.dry_run:
        print(json.dumps({"command": COMMAND, "order": order, "profile": args.profile}))
        return 0
    if subprocess.check_output(["git", "status", "--porcelain"], cwd=ROOT):
        raise SystemExit("Commit changes before measurement")
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")
    local_root = Path(os.environ.get("ATLAS_LOCAL") or (ROOT / ".local"))
    out = local_root.resolve() / "out" / "issue-1341" / stamp
    out.mkdir(parents=True)
    print(out, flush=True)
    env = {k: v for k, v in os.environ.items() if not k.startswith(("ATLAS_", "SPRING_"))}
    env.update(ATLAS_TEST_FORKS="1", ATLAS_PAYMENT_PROVIDER="disabled", ATLAS_RACE_1341_PROFILE=args.profile)
    owner = os.getenv("ATLAS_TEST_POSTGRES_OWNER")
    if owner:
        env["ATLAS_TEST_POSTGRES_OWNER"] = owner
    pairs = []
    for n, variants in enumerate(order, 1):
        pair = {}
        for variant in variants:
            trial = out / f"{n}-{variant}"
            trial.mkdir()
            env.update(ATLAS_RACE_1341_OUT=str(trial), ATLAS_RACE_1341_VARIANT=variant)
            with (trial / "gradle.log").open("w") as log:
                run = subprocess.run(COMMAND, env=env, cwd=ROOT, stdout=log, stderr=subprocess.STDOUT, check=False)
            receipt = {"pair": n, "variant": variant, "profile": args.profile, "command": COMMAND, "exit": run.returncode}
            print(json.dumps(receipt), flush=True)
            with (out / "runs.jsonl").open("a") as receipts:
                receipts.write(json.dumps(receipt) + "\n")
            if run.returncode:
                return run.returncode
            result, = trial.glob(variant + "-*/manifest.json")
            summary = summarize(result.parent)
            (trial / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")
            pair[variant] = summary
            if variant == "B" and (summary["order"].get("violations") or any(
                    case["unexpected"] for case in summary["conditions"].values())):
                return 2
        pairs.append(pair)
        comparison = compare(pairs)
        diagnostic_only = args.profile == "smoke"
        blocked = any(item["overBudget"] for item in comparison.values())
        report = {"profile": args.profile, "diagnosticOnly": diagnostic_only, "pairs": pairs,
                  "comparison": comparison, "decision": "hold" if blocked or diagnostic_only else "review"}
        (out / "summary.json").write_text(json.dumps(report, indent=2) + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
