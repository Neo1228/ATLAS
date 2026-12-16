"""EXP-227 read-only verifier. Directories: A/{1..4}, B/{1..4,fault}, optional {1..4}-extra."""
import argparse
from collections import Counter, defaultdict
import csv
from datetime import datetime
import json
from math import ceil
from pathlib import Path
from statistics import median


def require(ok, reason):
    if not ok:
        raise SystemExit(f"INSUFFICIENT: {reason}")


def csv_rows(path):
    with path.open(encoding="utf-8", newline="") as stream:
        return list(csv.DictReader(stream))


def indexed(path, expected):
    rows = csv_rows(path)
    indexed_rows = {int(row["sample"]): row for row in rows}
    require(len(rows) == len(indexed_rows) and indexed_rows.keys() == expected,
            f"{path.name}: duplicate/missing sample")
    return indexed_rows


def distribution(rows, field):
    values = sorted(int(row[field]) for row in rows)
    require(len(values) >= 100 and min(values) > 0, f"Insufficient {field} population")
    return {"p50": median(values), "p95": values[ceil(.95 * len(values)) - 1],
            "p99": values[ceil(.99 * len(values)) - 1]}


def summary(rows):
    calls = [int(row["authorizeCalls"]) for row in rows]
    return {"n": len(calls), "zero": calls.count(0), "one": calls.count(1),
            "duplicated": sum(v > 1 for v in calls), "excess": sum(max(v - 1, 0) for v in calls),
            "lookup": sum(int(row["lookup"]) for row in rows),
            **{key: distribution(rows, key) for key in ("firstUs", "bothUs", "settledUs")}}


def run(path, variant, mode, revisions):
    manifest = json.loads((path / "manifest.json").read_text(encoding="utf-8"))
    require(manifest["complete"] and manifest["unexpected"] == 0, "Aborted or unexpected provider endpoint")
    require(manifest["variant"] == variant and manifest["mode"] == mode, "Incorrect run label")
    require(manifest["seed"] == 1342 and len(set(manifest["pids"])) >= 2, "Unexpected seed/process count")
    revision = manifest["commit"], manifest["buildSha256"], manifest["sources"]
    require(revisions.setdefault(variant, revision) == revision, "Revision drift within a variant")
    require(manifest["limits"]["manualRecovery"] == (mode == "fault"), "Unexpected recovery policy")
    if mode == "fault":
        expected = set(range(1000, 1051))
    else:
        start = 1 if mode == "normal" else 101
        expected = set(range(start, start + 100)) | set(range(500, 510)) | set(range(600, 607))
    require(set(manifest["expected"]) == expected and len(manifest["expected"]) == len(expected),
            "Unexpected sample cohort")
    states = indexed(path / "states.csv", expected)
    effects = indexed(path / "effects.csv", expected)
    counts = defaultdict(Counter)
    entries = defaultdict(list)
    ends = defaultdict(list)
    with (path / "requests.ndjson").open(encoding="utf-8") as stream:
        for line in stream:
            event = json.loads(line)
            number = event["sample"]
            phase = event["phase"]
            require(number in expected and event["endNs"] >= event["startNs"], "Invalid or unplanned event")
            counts[number][phase] += 1
            if phase == "enter":
                entries[number].append((event["role"], event["startNs"]))
            if phase == "authorize":
                ends[number].append(event["endNs"])
    pair = {}
    for number, state in states.items():
        effect = effects[number]
        require(all(state[key] == value for key, value in {
            "payment": "CAPTURED", "checkout": "PAID", "ordered": "PAID", "stock": "CLAIMED",
            "job": "COMPLETED", "entries": "1", "posted": "17200"}.items()), f"Settlement drift: {number}")
        require(state["group"] == effect["group"] and int(effect["lookup"]) > 0, "Cohort/lookup mismatch")
        require(effect["authorizeEffects"] == effect["captureEffects"] == effect["captureCalls"] == "1"
                and effect["violations"] == effect["voidCalls"] == "0", f"Effect drift: {number}")
        count = int(effect["authorizeCalls"])
        require(count == counts[number]["authorize"] and int(effect["lookup"]) == counts[number]["lookup"]
                and counts[number]["capture"] == 1 and count > 0, "Missing provider events")
        if variant == "B":
            require(count == (2 if state["group"] == "HIDE_ONCE" else 1), "Unexpected authorize count")
        if mode == "fault":
            require(0 < int(state["settledUs"]) <= 120_000_000, "Recovery exceeded 120s")
        else:
            require(0 < int(state["settledUs"]) <= 5_000_000 and state["reached"] == state["requests"],
                    "Request loss or normal convergence over 5s")
            if state["group"] == "pair":
                arrivals = entries[number]
                require(len(arrivals) == 2 and len({role for role, _ in arrivals}) == 2,
                        "No evidence of two controllers")
                overlap = max(t for _, t in arrivals) < min(ends[number])
                require(overlap == (state["overlap"] == "true"), "Overlap disagrees with monotonic clock")
                pair[number] = {**state, **effect, "leadingNode": min(arrivals, key=lambda item: item[1])[0]}
    if mode == "fault":
        checkpoints = defaultdict(list)
        actual = []
        for row in csv_rows(path / "recovery.csv"):
            checkpoints[int(row["sample"])].append(row["phase"])
            if row["clock"] == "actual":
                actual.append(int(row["sample"]))
        require(len(actual) == 3 and set(actual) == {1050} and checkpoints.keys() == expected,
                "Missing actual-time recovery")
        require(int(states[1050]["settledUs"]) >= 60_000_000, "Lease did not elapse in real time")
        for phases in checkpoints.values():
            require(phases == ["before", "settled", "replayed"], "Missing recovery checkpoint")
    else:
        require(len(pair) == 100 and csv_rows(path / "resources.csv"), "Missing pair or resource samples")
    return manifest, pair


def paired(a, b, order):
    ma, aa = a
    mb, bb = b
    for field in ("host", "runtime", "limits", "seed", "mode"):
        require(ma[field] == mb[field], f"Config drift: {field}")
    for name, digest in ma["sources"].items():
        if "/src/test/" in name or name.endswith("build.gradle"):
            require(mb["sources"].get(name) == digest, f"Harness drift: {name}")
    first, second = (ma, mb) if order == "AB" else (mb, ma)
    require(datetime.fromisoformat(first["ended"].replace("Z", "+00:00"))
            <= datetime.fromisoformat(second["started"].replace("Z", "+00:00")), "Overlapping or reversed runs")
    require(aa.keys() == bb.keys(), "Different planned inputs")
    return [(aa[i], bb[i]) for i in sorted(aa) if aa[i]["overlap"] == bb[i]["overlap"] == "true"]


def paired_summary(samples):
    return {arm: {**summary([p[index] for p in samples]),
                  "leadingNodes": dict(Counter(p[index]["leadingNode"] for p in samples))}
            for index, arm in enumerate(("A", "B"))}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("baseline", type=Path)
    parser.add_argument("candidate", type=Path)
    args = parser.parse_args()
    revisions, rounds, pooled = {}, [], []
    for number, order in enumerate(("AB", "BA", "BA", "AB"), start=1):
        left, right = args.baseline / str(number), args.candidate / str(number)
        pairs = paired(run(left, "A", "normal", revisions), run(right, "B", "normal", revisions), order)
        original = len(pairs)
        if original < 100:
            pairs += paired(run(left.with_name(f"{number}-extra"), "A", "supplement", revisions),
                            run(right.with_name(f"{number}-extra"), "B", "supplement", revisions), order)
        require(len(pairs) >= 100, f"Pair {number}: fewer than 100 demonstrated overlaps")
        selected = pairs[:100]
        pooled.extend(selected)
        rounds.append({"pair": number, "order": order, "initialNonOverlap": 100 - original,
                       "supplementUsed": 100 - original, "supplementEligible": len(pairs) - original,
                       **paired_summary(selected)})
    run(args.candidate / "fault", "B", "fault", revisions)
    require(revisions["A"][1] != revisions["B"][1], "Identical A and B builds")
    rounds.append({"pair": "pooled", **paired_summary(pooled)})
    hold = []
    for item in rounds:
        if item["A"]["duplicated"] == 0:
            hold.append(f"{item['pair']}: needed hypothesis did not reproduce")
        for arm in ("A", "B"):
            if len(item[arm]["leadingNodes"]) != 2:
                hold.append(f"{item['pair']}: {arm} did not exercise both arrival orders")
        for field in ("bothUs", "settledUs"):
            for p in ("p95", "p99"):
                if item["B"][field][p] > 1.1 * item["A"][field][p]:
                    hold.append(f"{item['pair']}: {field}.{p} > 110%")
    print(json.dumps({"unit": "microseconds", "rounds": rounds, "hold": hold}, indent=2))
    if hold:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
