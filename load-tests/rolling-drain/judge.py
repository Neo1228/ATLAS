"""EXP-222 원자료 판정. 부분 관측·양성 대조·강제 종료를 정상 교체로 합산하지 않는다."""
import argparse
from collections import Counter, defaultdict
import json
import math
from pathlib import Path
import re

P_CELLS = ("P0", "P1a", "P1b", "P2", "P3a", "P3b", "P4", "P5a", "P5b", "P6", "P7a", "P7b", "P8a", "P8b", "P9")
L_CELLS = ("L0", "L1", "L2", "L3a", "L3b")


def quantiles(values):
    ordered = sorted(values)
    if not ordered:
        return {"n": 0}
    return {"n": len(ordered), **{f"p{q}": ordered[math.ceil(q * len(ordered) / 100) - 1] for q in (50, 95, 99)}}


def recovery(observations, limit):
    first = None
    for event in observations:
        if not event["ready"] or not event["business"]:
            first = None
        elif first is None:
            first = event["seconds"]
        elif 3 <= event["seconds"] - first and event["seconds"] <= limit:
            return (first, event["seconds"])
    return None


def evaluate_load(folder, canary_seconds, grace_seconds):
    doc = json.loads((folder / "result.json").read_text())
    data = [json.loads(row) for row in (folder / "events.jsonl").read_text().splitlines()]
    cell = doc["cell"]
    negative = cell.startswith("L3")
    errors, invalid = [], []
    events = defaultdict(list)
    for event in data:
        events[event["event"]].append(event)
    if not doc["finished"] or not events["main"]:
        return dict(passed=False, valid=False, errors=["incomplete"])
    expected = doc["rate"] * doc["seconds"]
    if not (doc["seed"] == 1337 and doc["grace"] == grace_seconds and doc["seconds"] == 180
            and doc["rate"] in (1, 2) and doc["offered"] == expected):
        invalid.append("input_mismatch")
    if not events["sample"] or not any(e["metrics"] for e in events["sample"]):
        invalid.append("missing_metrics")
    if doc["exit"] or doc["warm_exit"] or events["cleanup_timeout"]:
        errors.append("execution_failure")
    metrics = json.loads((folder / "m.json").read_text())["metrics"]
    offered = int(metrics.get("offered", {}).get("count", 0))
    reserved = int(metrics.get("reserved", {}).get("count", 0))
    drops = int(metrics.get("dropped_iterations", {}).get("count", 0))
    if offered == 0:
        invalid.append("empty")
    if offered != expected or drops or reserved != expected:
        errors.append("incomplete_traffic")
    assignments, entered, received, writes = {}, {}, {}, {}
    active, generation = [], 0
    latency, sessions, term_times = defaultdict(list), {}, {}
    controls = {"hold_13", "hold_47"}
    for event in data:
        kind, seq = event["event"], event.get("seq", "")
        if kind == "route":
            active = event["nodes"]
            generation = event["generation"]
        elif kind == "term":
            term_times[event["node"]] = event["ns"]
        elif kind == "assign":
            if seq in assignments:
                invalid.append("duplicate_sequence")
            assignments[seq] = event
            if event["session"].startswith("m") and (event["node"] not in active or generation != event["generation"]):
                errors.append("excluded_route")
        elif kind == "entered":
            if seq in entered or seq not in assignments or assignments[seq]["node"] != event["node"]:
                invalid.append("unmatched_entry")
            if event["node"] in term_times and event["ns"] > term_times[event["node"]]:
                errors.append("observed_after_term")
            entered[seq] = event
        elif kind == "write":
            writes[seq] = event
        elif kind == "received":
            received[seq] = event
            if seq.startswith("m"):
                if event["status"] != 200:
                    errors.append("http_error")
                if seq not in assignments:
                    invalid.append("orphan_response")
                    continue
                request = assignments[seq]
                label = "fresh" if request["fresh"] else "keepalive"
                latency[label].append(event["elapsed_ns"] / 1e6)
                if request["stage"].startswith("get") and event["state"] == "RESERVED":
                    sessions[request["session"]] = event["checkout"]
    for seq, event in assignments.items():
        if seq in controls:
            continue
        if seq not in entered:
            if any(e["seq"] == seq for e in events["loss"]):
                errors.append("before_acceptance")
            else:
                invalid.append("missing_correlation")
        elif seq in received:
            if seq not in writes or not received[seq]["request_id"] or received[seq]["request_id"] != entered[seq]["request_id"]:
                invalid.append("correlation")
            elif writes[seq]["status"] != received[seq]["status"]:
                errors.append("status_mismatch")
    lost = (set(entered) - set(received)) - controls
    if lost or events["downstream_loss"] or any(e["seq"] not in controls for e in events["loss"]):
        errors.append("client_loss")
    if not any(e["reused"] for e in events["received"] if e["seq"].startswith("m")):
        invalid.append("no_keepalive")
    if not all(latency.get(k) for k in ("fresh", "keepalive")):
        invalid.append("missing_connection_group")
    orders = doc["orders"]
    supplied = {f"m{i}" for i in range(expected)}
    if (set(sessions) != supplied or len(orders) != expected or {o["session"] for o in orders} != supplied
            or len(set(sessions.values())) != expected
            or any(sessions.get(o["session"]) != o["checkout"] or o["state"] != "RESERVED"
                   or o["order"] != "RESERVED" or o["quantity"] != 1 for o in orders)):
        errors.append("reservation_mismatch")
    if doc["stock"] != [1000, 1000 - expected, expected, 0] or doc["payments"] != 0 or doc["migrations"] <= 0:
        errors.append("database")
    terms = events["term"]
    exits = events["exit"]
    needed = {"L0": 0, "L1": 2, "L2": 1, "L3a": 1, "L3b": 1}[cell]
    if len(terms) != needed or len(exits) != needed:
        errors.append("replacement_count")
    if not negative and any(x["forced"] or x["code"] not in (0, 143, -15)
                            or x["seconds"] > grace_seconds for x in exits):
        errors.append("shutdown")
    if negative:
        marker = "hold_13" if cell == "L3a" else "hold_47"
        if (marker not in entered or not any(e["seq"] == marker for e in events["loss"])
                or len(events["negative"]) != 1 or not terms or terms[0]["budget"] != (10 if cell == "L3a" else 45)):
            invalid.append("negative_control")
    if cell == "L2":
        if (not any(e["reason"] == "business" for e in events["abort"])
                or not any(e["ready"] and not e["business"] for e in events["canary"])
                or len(terms) != 1 or len(active) != 1):
            errors.append("replacement_not_halted")
    elif events["abort"]:
        errors.append("aborted")
    restores = {}
    if cell == "L1":
        for node in ("A2", "B2"):
            probes = [e for e in events["canary"] if e["node"] == node]
            restores[node] = recovery(probes, canary_seconds)
            if not restores[node]:
                errors.append("canary")
    return dict(kind="L", cell=cell, arm=doc["arm"], pair=doc["pair"], passed=not errors and not invalid,
                valid=not invalid, errors=sorted(set(errors + invalid)), drops=drops, accepted=len(entered),
                losses=len(lost), completed=len(sessions), proposed=expected, completion=len(sessions) / expected,
                latency_ms={k: quantiles(v) for k, v in latency.items()}, restore=restores, exits=exits,
                negative=negative)


def evaluate_protocol(path):
    doc = json.loads(path.read_text())
    cell, arm = doc["cell"], doc["arm"]
    events = [e["event"] for e in sorted(doc["events"], key=lambda e: e["ns"])]
    errors = []
    if (not doc["passed"] or doc["seed"] != 1337 or doc["offered"] != (2 if cell.startswith("P3") else 1)
            or not any(e.startswith("SNAPSHOT ") for e in events) or any("INVALID" in e for e in events)):
        errors.append("incomplete")
    entered, received, upstream, writes = {}, set(), {}, {}
    client_codes = {}
    for e in events:
        fields = e.split()
        if re.match(r"^[AB] ENTER ", e):
            if fields[2] in entered:
                errors.append("duplicate_entry")
            entered[fields[2]] = fields[3]
        if re.match(r"^[AB] WRITE ", e):
            writes[fields[2]] = fields[3]
        if e.startswith("RECEIVED "):
            received.add(fields[1])
            client_codes[fields[1]] = fields[2]
        if e.startswith("UPSTREAM "):
            upstream[fields[1]] = fields[2]
    if (not entered or set(entered) != received or upstream != entered
            or "null" in entered.values() or writes != client_codes):
        errors.append("correlation_or_loss")
    paid = cell in ("P0", "P1a", "P1b", "P2", "P5a", "P5b", "P6", "P7b")
    if doc["effects"] != int(paid) or sum(e.startswith("PAID ") for e in events) != int(paid):
        errors.append("capture")
    if cell == "P3b":
        try:
            stop = events.index("CLAIM_STOP")
            blocked = events.index("B BLOCKED 0")
            next_claim = any(e.startswith("A CLAIM 1 ") for e in events[stop:])
            if not blocked < events.index("A BLOCKED 1") < stop or next_claim != (arm == "mutation"):
                errors.append("batch_control")
            if arm == "guarded" and ("A SKIPPED 1" not in events or
                                      not any(e.startswith("B CLAIM 0 ") for e in events[stop:])):
                errors.append("handoff")
        except ValueError:
            errors.append("missing_barrier")
    if cell == "P9" and ("ABORT replacement" not in events or any(e.endswith(" TERM") for e in events)):
        errors.append("replacement_not_halted")
    return dict(kind="P", cell=cell, arm=arm, pair=doc["pair"], passed=not errors, errors=errors,
                accepted=len(entered), losses=len(set(entered) - received))


def evaluate(root, canary_seconds, grace_seconds):
    rows = [evaluate_protocol(p) for p in sorted((root / "P").glob("*.json"))]
    rows += [evaluate_load(p.parent, canary_seconds, grace_seconds)
             for p in sorted((root / "L").glob("L*/result.json"))]
    expected = {(cell, pair, arm) for cell in P_CELLS + L_CELLS for pair in range(1, 4)
                for arm in (("mutation", "guarded") if cell == "P3b" else ("A", "B1"))}
    actual = Counter((r["cell"], r["pair"], r["arm"]) for r in rows)
    missing = sorted(expected - set(actual))
    duplicates = [k for k, n in actual.items() if n > 1]
    return {"passed": not missing and not duplicates and all(r["passed"] for r in rows),
            "missing": missing, "duplicates": duplicates, "observed": len(rows), "rows": rows}


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--input", type=Path, required=True)
    parser.add_argument("--canary-seconds", type=int, default=60)
    parser.add_argument("--grace-seconds", type=int, default=45)
    args = parser.parse_args()
    if not args.input.is_dir() or (args.canary_seconds, args.grace_seconds) != (60, 45):
        parser.error("invalid input")
    report = evaluate(args.input, args.canary_seconds, args.grace_seconds)
    (args.input / "verdict.json").write_text(json.dumps(report, indent=2))
    print("observed", report["observed"], "missing", len(report["missing"]), "passed", report["passed"])
    raise SystemExit(0 if report["passed"] else 1)
