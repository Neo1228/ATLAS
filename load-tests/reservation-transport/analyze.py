"""Pure audit functions. No database or service access, wall-clock time or hidden samples."""
import csv
import json
import math
import random
import re
from bisect import bisect_right
from collections import Counter, defaultdict
from itertools import pairwise
from pathlib import Path
from statistics import median

LOCATION = "00000000-0000-0000-0000-000000000001"
SELLER = "00000000-0000-0000-0000-000000000011"
POST = f"/internal/v1/fulfillment-locations/{LOCATION}/reservations"
STOCK = 1_000_000
INPUT_MS = 120_000
DRAIN_MS = 60_000
MAX_SKEW_MS = 5
INVENTORY_FIELDS = ("initial_capacity", "available_quantity", "reserved_quantity", "claimed_quantity")


class Invalid(ValueError):
    """Missing evidence. Never assign a zero cost or quietly skip a pair."""


class Violation(ValueError):
    """Business invariant failed. Not an equipment exclusion."""


def require(condition, reason, error=Invalid):
    if not condition:
        raise error(reason)


def read(file):
    return json.loads(Path(file).read_text())


def save(file, data):
    # A partial report must never be accepted as a completed trial.
    file = Path(file)
    tmp = file.with_suffix(file.suffix + ".new")
    tmp.write_text(json.dumps(data, indent=2, ensure_ascii=False, allow_nan=False) + "\n")
    tmp.replace(file)


def rows(file):
    with Path(file).open(newline="") as src:
        yield from csv.DictReader(src)


def quantile(values, q):
    values = sorted(values)
    return values[max(0, math.ceil(q * len(values)) - 1)] if values else None


def interval(samples, resolution=1):
    """Intersection of round-trip brackets, not the midpoint of a slow request."""
    require(samples and all(a <= b for a, _, b in samples), "missing or reversed clock probe")
    lo = max(t - b for a, t, b in samples) - resolution
    hi = min(t - a for a, t, b in samples) + resolution
    require(lo <= hi, "clock stepped between samples")
    return lo, hi


def clock_bound(host, k6):
    result = {}
    for when in ("before", "after"):
        pg_lo, pg_hi = interval(host[when]["order"], 0.001)
        for role in ("app", "location"):
            j_lo, j_hi = interval(host[when][role])
            k_lo, k_hi = interval(k6[when, role])
            # PG-k6 = (PG-host) - (JVM-host) + (JVM-k6)
            bound = max(abs(pg_lo - j_hi + k_lo), abs(pg_hi - j_lo + k_hi), abs(k_lo), abs(k_hi))
            require(bound <= MAX_SKEW_MS, f"{when}/{role} clock uncertainty {bound:.3f} ms")
            result[f"{when}/{role}"] = bound
    return result


def trace(path, summary, detailed=True):
    starts, finishes, clocks = {}, {}, defaultdict(list)
    anchors = []
    for line in path.read_text().splitlines():
        if "ATLAS_" not in line:
            continue
        # A redirected console sink may include a logrus suffix even in raw mode.
        tag, *cells = line[line.index("ATLAS_"):].split('"', 1)[0].split()[0].split(",")
        if tag == "ATLAS_START":
            anchors.append(int(cells[0]))
        elif tag == "ATLAS_CLOCK":
            stage, role, a, t, b = cells
            clocks[stage, role].append((int(a), int(t), int(b)))
        elif tag == "ATLAS_BEGIN":
            order, key, number, start = cells
            require(order not in starts and number == "1", "duplicate start or retry in first-attempt cohort")
            starts[order] = (key, int(start))
        elif tag == "ATLAS_END":
            order, number, end, status, workflow, outcome = cells
            require(order not in finishes and number == "1", "duplicate finish or retry")
            finishes[order] = (int(end), int(status), workflow, outcome)
        else:
            raise Invalid("unexpected request log schema")
    require(len(anchors) == 1 and anchors[0] > 0, "missing or duplicated scenario clock")
    s = anchors[0]
    if not detailed:
        return s, {}, clocks
    require(starts.keys() == finishes.keys() and len(starts) == summary["iterations"], "incomplete request log")
    requests = {}
    keys = set()
    statuses = Counter()
    for oid, (key, started) in starts.items():
        ended, status, workflow, outcome = finishes[oid]
        require(ended >= started and s <= started < s + INPUT_MS, "invalid request interval")
        match = re.fullmatch(re.escape(summary["runId"]) + r"-i([0-9]+)", key)
        require(match and key not in keys, "duplicate or malformed logical key")
        keys.add(key)
        require(oid == f"{summary['runId'][:8]}-0000-4000-8000-{int(match[1]):012d}", "order/key mismatch")
        requests[oid] = {"order": oid, "key": key, "start": started, "end": ended, "status": status,
                             "workflow": workflow, "outcome": outcome, "attempt": 1}
        statuses[str(status) if str(status) in summary["statusCounts"] else "other"] += 1
    require(dict(statuses) == summary["statusCounts"], "k6 status totals differ from trace")
    return s, requests, clocks


def events(records, cutoff):
    grouped = defaultdict(list)
    keys, workflow_ids = {}, {}
    for row in records:
        oid, key, wid = row["order_id"], row["logical_key"], row["workflow_id"]
        require(wid and keys.setdefault(key, wid) == wid and workflow_ids.setdefault(wid, oid) == oid,
                "one logical key has multiple workflows or orders", Violation)
        require(row["version"] and row["commit_ms"] and row["occurred_ms"], "incomplete event or lost commit timestamp")
        require(row["event_type"].startswith("RESERVATION_"), "invalid event stream")
        grouped[oid].append(row)
    result = {}
    for oid, history in grouped.items():
        history.sort(key=lambda row: int(row["version"]))
        first = history[0]
        previous = None
        completed = []
        state = "NO_ROW"
        for version, row in enumerate(history, 1):
            require(row["workflow_id"] == first["workflow_id"] and row["logical_key"] == first["logical_key"],
                    "order generated distinct workflow identities", Violation)
            require(int(row["version"]) == version, "event gap, duplicate version or multiple allocations")
            t = float(row["commit_ms"])
            require(math.isfinite(t) and (previous is None or t >= previous), "commit clock reversal")
            previous = t
            if t <= cutoff:
                state = row["event_type"].removeprefix("RESERVATION_")
                if state == "RESERVED":
                    completed.append(t)
        require(len(completed) <= 1, "reservation completed twice", Violation)
        result[oid] = {"first": completed[0] if completed else None, "state": state, "row": first}
    return result


def inventory(records, workflows, run_id, stock=STOCK):
    """Use one location snapshot for quantity conservation, not cumulative R."""
    capacity = None
    seen, keys = {}, set()
    statuses = Counter()
    for row in records:
        require((row["location_id"], row["seller_id"], row["sku_id"]) ==
                (LOCATION, SELLER, "hot-coordinator-" + run_id), "wrong seller/location/SKU", Violation)
        require(all(row[k] for k in INVENTORY_FIELDS), "orphan item or missing stock", Violation)
        values = tuple(int(row[k]) for k in INVENTORY_FIELDS)
        require(capacity is None or values == capacity, "conflicting stock rows", Violation)
        capacity = values
        if not row["reservation_id"]:
            continue
        oid = row["order_id"]
        require(oid in workflows and oid not in seen and row["remote_key"] not in keys,
                "orphan or duplicate remote reservation", Violation)
        keys.add(row["remote_key"])
        order = workflows[oid]["row"]
        require(row["remote_key"] == order["remote_key"] and int(row["quantity"]) == 1,
                "remote key or quantity mismatch", Violation)
        require(row["status"] in ("RESERVED", "EXPIRED", "RELEASED"), "unexpected claim/status", Violation)
        statuses[row["status"]] += 1
        seen[oid] = row["reservation_id"]
    require(capacity is not None, "no stock row", Violation)
    require(len(seen) == len(set(seen.values())), "reservation identity reused", Violation)
    initial, available, reserved, claimed = capacity
    require(min(capacity) >= 0 and initial == stock == available + reserved + claimed
            and claimed == 0 and statuses["RESERVED"] == reserved, "stock not conserved", Violation)
    for oid, workflow in workflows.items():
        order = workflow["row"]
        require((order["location_id"], order["seller_id"], order["sku_id"], order["quantity"]) ==
                (LOCATION, SELLER, "hot-coordinator-" + run_id, "1"), "order allocation mismatch", Violation)
        if workflow["first"] is not None or order["remote_id"]:
            require(order["remote_id"] and seen.get(oid) == order["remote_id"],
                    "location effect missing or from another order", Violation)
    return {"capacity": initial, "available": available, "reserved": reserved, "claimed": claimed,
                "states": dict(statuses), "valid": True}


def protocols(lines, expected, workflows, s, cutoff):
    """Tomcat %H, not the requested version. Tie evidence to the single command key."""
    required = {w["row"]["remote_key"] for w in workflows.values() if w["first"] is not None}
    known = {w["row"]["remote_key"] for w in workflows.values()}
    counts, connections = Counter(), defaultdict(list)
    observed = set()
    upgrade_ends = {}
    first_http2_starts = {}
    zero_width = 0
    for line in lines:
        if " POST " + POST + " " not in line:
            continue
        start, end, _, _, status, proto, port, key = line.split()
        a, b = int(start), int(end)
        if b < s or a > cutoff:
            continue
        require(a <= b and int(port) > 0 and key in known, "ambiguous location access log")
        transport_key = port, key
        if status == "101":
            # Tomcat records the HTTP/1.1 switch and the actual HTTP/2.0
            # request separately. A switch alone is not a completed request.
            require(expected == "HTTP/2.0" and proto == "HTTP/1.1" and transport_key not in upgrade_ends,
                    "unexpected or duplicate HTTP upgrade")
            upgrade_ends[transport_key] = b
            continue
        if proto == "HTTP/2.0":
            first_http2_starts[transport_key] = min(a, first_http2_starts.get(transport_key, a))
        counts[proto] += 1
        if status in ("200", "201"):
            observed.add(key)
        if a == b:
            zero_width += 1
        else:
            connections[port].extend([(a, 1), (b, -1)])
    require(counts and set(counts) == {expected}, f"negotiation mismatch: {dict(counts)} instead of {expected}")
    # The location client's total read deadline is 2 s. Require evidence of
    # the same upgraded request within that window, not an unrelated retry.
    for transport_key, ended in upgrade_ends.items():
        started = first_http2_starts.get(transport_key)
        require(started is not None and 0 <= started - ended <= 2000, "unpaired HTTP/2 upgrade")
    require(required <= observed, "completed workflows missing successful location POSTs")
    peak = 0
    for changes in connections.values():
        active = 0
        for _, delta in sorted(changes):  # end before start at the same millisecond
            active += delta
            peak = max(peak, active)
    return {"protocols": dict(counts), "peakOverlapPerPort": peak, "uncertainSubMillisecond": zero_width,
                "portsWithPositiveDuration": len(connections), "upgradeTransitions": len(upgrade_ends)}


def cpu(samples, s, cutoff, pool):
    ts = [int(r["ms"]) for r in samples]
    values = [int(r["cpu_ns"]) for r in samples]
    require(len(ts) >= 2 and ts[0] <= s < cutoff < ts[-1], "CPU samples missing around measurement")
    start = bisect_right(ts, s) - 1
    end = bisect_right(ts, cutoff) - 1
    window = samples[start:end+2]
    require(len({r["boot"] for r in samples}) == 1, "JVM restart")
    require(all(r["pool"] == pool and int(r["cpu_ns"]) >= 0 for r in window), "JMX/CPU measurement missing")
    for i in range(start, end + 1):
        require(0 < ts[i+1] - ts[i] <= 2000 and values[i] <= values[i+1], "CPU sample gap/reset")

    def at(index, t):
        fraction = (t - ts[index]) / (ts[index + 1] - ts[index])
        return values[index] + fraction * (values[index + 1] - values[index])
    used = at(end, cutoff) - at(start, s)
    require(used > 0, "CPU counter never advanced")
    return {"cpuNs": used, "lowerNs": max(0, values[end] - values[start + 1]),
                "upperNs": values[end + 1] - values[start],
                "peakWaiting": max(int(r["waiting"]) for r in window),
                "peakActive": max(int(r["active"]) for r in window),
                "maxHeapBytes": max(int(r["heap_bytes"]) for r in window),
                "gcMs": int(window[-1]["gc_ms"]) - int(window[0]["gc_ms"]),
                "throttledUs": (int(window[-1]["throttled_us"]) - int(window[0]["throttled_us"])
                             if int(window[0]["throttled_us"]) >= 0 else None)}


def cohort(requests, workflows, s, dropped):
    cutoff = s + INPUT_MS + DRAIN_MS
    offered = len(requests) + dropped
    require(offered > 0 and dropped >= 0, "invalid denominator")
    require(workflows.keys() <= requests.keys(), "cohort contains input absent from request log", Violation)
    http, business, cross = Counter(), Counter(), Counter()
    latency, censored = [], []
    buckets = [0] * (INPUT_MS // 5000)
    errors = 0
    for oid, req in requests.items():
        workflow = workflows.get(oid)
        first = None
        state = "NO_ROW"
        if workflow:
            row = workflow["row"]
            require(req["key"] == row["logical_key"] and
                    (not req["workflow"] or req["workflow"] == row["workflow_id"]),
                    "response does not identify the persisted order", Violation)
            first = workflow["first"]
            state = workflow["state"]
            if first is not None:
                require(req["start"] <= first <= cutoff, "negative or post-deadline completion")
                latency.append(first - req["start"])
                if first < s + INPUT_MS:
                    buckets[int((first - s) // 5000)] += 1
                state = "RESERVED"
            elif state not in {"FAILED", "NEEDS_REVIEW", "CANCELLED", "NO_ROW"}:
                state = "PENDING"
                censored.append(cutoff - req["start"])
        code = str(req["status"])
        if state == "NO_ROW" and code in ("200", "201", "202"):
            raise Violation("accepted request has no durable intent by cutoff")
        errors += int(req["outcome"] != "ok" or code not in ("200", "201", "202")
                      or state in ("FAILED", "NEEDS_REVIEW", "CANCELLED", "NO_ROW"))
        http[code] += 1
        business[state] += 1
        cross[code + "/" + state] += 1
    for counter in (http, business, cross):
        counter["DROPPED"] += dropped
        require(sum(counter.values()) == offered, "attempt totals do not reconcile")
    half = len(buckets) // 2
    front, back = sum(buckets[:half]), sum(buckets[half:])
    return {"offered": offered, "http": dict(http), "states": dict(business), "cross": dict(cross),
                "completed": len(latency), "completionFraction": len(latency) / offered,
                "completedPerSecond": len(latency) / 120, "steadyPerSecond": sum(buckets) / 120,
                "commitsPerFiveSeconds": buckets, "halfDrift": abs(back - front) / front if front else None,
                "p50": quantile(latency, .50), "p95": quantile(latency, .95), "p99": quantile(latency, .99),
                "censored": len(censored), "maxCensoredAgeMs": max(censored, default=None),
                "errors": errors, "errorFraction": errors / offered, "dropFraction": dropped / offered}


def stable(arm):
    reasons = []
    for bad, why in [
        (arm["dropFraction"] >= .001, "dropped"),
        (arm["k6CpuMean"] > 80 or arm["k6CpuMax"] > 80, "generator-cpu"),
        (arm["halfDrift"] is None or arm["halfDrift"] >= .05, "drift"),
        (arm["censored"] != 0, "unfinished"),
        (arm["completed"] == 0, "zero-completions"),
        (arm["rate"] * arm["submitP99"] / 1000 > 500, "insufficient-vus"),
        (arm["states"].get("NEEDS_REVIEW", 0) > 0 or arm["pollFailures"] > 0 or arm["maxReview"] > 0,
         "review-or-poll-failure"),
    ]:
        if bad:
            reasons.append(why)
    return reasons


def audit(directory):
    d = Path(directory)
    meta, summary = read(d / "manifest.json"), read(d / "summary.json")
    require(meta["runId"] == summary["runId"] and meta["rate"] == summary["offeredRate"]
            and summary["duration"] == "120s" and summary["stock"] == STOCK and summary["skus"] == 1
            and summary["preAllocatedVUs"] == 300 and summary["maxVUsConfigured"] == 500,
            "scenario differs from manifest")
    actual = summary["iterations"] + summary["droppedIterations"]
    require(abs(meta["rate"] * 120 - actual) <= 1, "planned, started and dropped iterations do not reconcile")
    detailed = meta["samples"]
    for stage in ("reject", "warm", "measure" if detailed else "control"):
        status = read(d / (stage + "-exit.json"))
        require(status["exit"] == 0 and status["result"].startswith("0 false "), "k6 exit or OOM")
    for stage, expected in (("reject", "FAILED"), ("warm", "RESERVED")):
        warm = read(d / (stage + "-states.json"))
        require(warm["pending"] == 0 and re.fullmatch(expected + r"\|[1-9][0-9]*", warm["outcome"]),
                "warm-up missing or unfinished")
    expiry = read(d / "warm-expiry.json")
    require(expiry["after"] == f"{STOCK}|{STOCK}|0|0" and expiry["fixedIdleSeconds"] == 125,
            "warm-up stock remains")
    s, requests, clocks = trace(d / "requests.log", summary, detailed)
    cutoff = s + INPUT_MS + DRAIN_MS
    history = events(rows(d / "events.csv"), cutoff)
    inv = inventory(rows(d / "inventory.csv"), history, meta["runId"])
    save(d / "invariant.json", inv)
    result = {"runId": meta["runId"], "startMs": s, "cutoffMs": cutoff, "rate": meta["rate"],
                  "arm": meta["arm"], "samples": detailed, "inventory": inv, "planned": meta["rate"] * 120,
                  "clockBoundMs": clock_bound(read(d / "clocks.json"), clocks),
                  "offered": actual, "dropped": summary["droppedIterations"],
                  "submitP99": summary["latencyMs"]["all"]["p(99)"],
                  "completed": sum(w["first"] is not None for w in history.values())}
    require(result["submitP99"] is not None and result["submitP99"] > 0, "missing submit latency")
    require(0 < actual and sum(summary["statusCounts"].values()) == summary["iterations"]
            and len(history) <= summary["iterations"], "invalid submitted count")
    if not detailed:
        # Control intentionally lacks per-request traces, access logs and samplers.
        return result
    with (d / "requests.csv").open("w", newline="") as f:
        require(requests, "no attempts")
        out = csv.DictWriter(f, fieldnames=list(next(iter(requests.values()))))
        out.writeheader()
        out.writerows(requests.values())
    result.update(cohort(requests, history, s, summary["droppedIterations"]))
    result.update(protocols((d / "reservation.log").read_text().splitlines(),
                            "HTTP/1.1" if meta["arm"] == "A" else "HTTP/2.0", history, s, cutoff))
    for role, pool in (("app", "audit-order"), ("location", "audit-location")):
        series = list(rows(d / (role + ".csv")))
        result[role] = cpu(series, s, cutoff, pool)
        # Last 10 seconds of fixed idle, before Docker/k6 startup and stock preparation.
        idle = expiry["idleEndMs"]
        require(idle < s, "idle time was not before measurement")
        result[role]["preInputCpuNs"] = cpu(series, idle - 10_000, idle, pool)["cpuNs"]
    for field, key in (("cpuNs", "cost"), ("lowerNs", "costLow"), ("upperNs", "costHigh")):
        ns = result["app"][field] + result["location"][field]
        result[key] = ns / (1_000_000 * result["completed"]) if result["completed"] else None
    samples = [json.loads(line) for line in (d / "samples.jsonl").read_text().splitlines()]
    samples = [x for x in samples if s <= x["ms"] <= cutoff]
    pct = [x["k6"] for x in samples if x["ms"] < s + INPUT_MS and x["k6"] is not None]
    require(len(pct) >= 20 and len(samples) >= 30 and samples[0]["ms"] - s <= 10000
            and cutoff - samples[-1]["ms"] <= 10000
            and all(0 < b["ms"] - a["ms"] <= 10000 for a, b in pairwise(samples)),
            "missing generation or DB/worker samples")
    result.update(k6CpuMean=sum(pct) / len(pct), k6CpuMax=max(pct),
                  maxOrderConnections=max(x["order"]["connections"] for x in samples),
                  maxLocationConnections=max(x["location"]["connections"] for x in samples),
                  maxUnissuedLockCount=max(x["location"]["ungranted"] + x["order"]["ungranted"] for x in samples),
                  maxDueAgeSeconds=max(x["age"] for x in samples),
                  pollFailures=max(x["failures"] for x in samples),
                  maxReview=max(x["review"] for x in samples),
                  recoveryClaims=samples[-1]["claims"] - samples[0]["claims"])
    result["unstable"] = stable(result)
    return result


def ratios(a, b):
    require(a["runId"] == b["runId"] and a["rate"] == b["rate"], "unpaired inputs")
    require(a["cost"] and b["cost"] and a["p95"] and a["p99"], "no denominator for comparison")
    return {"saving": 1 - b["cost"] / a["cost"], "p95": b["p95"] / a["p95"] - 1,
                "p99": b["p99"] / a["p99"] - 1,
                "completionLoss": a["completionFraction"] - b["completionFraction"],
                "errorIncrease": b["errorFraction"] - a["errorFraction"]}


LIMITS = {"p95": .05, "p99": .10, "completionLoss": .005, "errorIncrease": .005}


def collector_impact(off, on):
    require(off["runId"] == on["runId"] and off["arm"] == on["arm"] == "A"
            and not off["samples"] and on["samples"], "invalid collector control")
    delta = on["submitP99"] / off["submitP99"] - 1
    loss = off["completed"] / off["offered"] - on["completed"] / on["offered"]
    impacted = (abs(delta) > LIMITS["p99"] or abs(loss) > LIMITS["completionLoss"]
                or off["dropped"] / off["offered"] >= .001 or bool(on["unstable"]))
    return {"collectorOff": off, "collectorOn": on, "submitP99Change": delta, "completionLoss": loss,
                "materialDifference": impacted}


def compare(pairs, controls, seed):
    require(len(pairs) >= 10 and len(controls) >= 3, "insufficient completed pairs")
    by_order = defaultdict(list)
    rows_out, warnings = [], []
    for first, second in pairs:
        require({first["arm"], second["arm"]} == {"A", "B"}, "incorrect arm order")
        a, b = (first, second) if first["arm"] == "A" else (second, first)
        row = ratios(a, b)
        row.update(runId=a["runId"], order=first["arm"] + second["arm"],
                   violations=[k for k, v in LIMITS.items() if row[k] > v])
        rows_out.append(row)
        by_order[row["order"]].append(row["saving"])
        if a["unstable"] or b["unstable"]:
            warnings.append(a["runId"] + ":unstable")
    require(min(len(by_order["AB"]), len(by_order["BA"])) >= 5, "unbalanced arm order")
    noise = [abs(ratios(a, b)["saving"]) for a, b in controls]
    if any(a["unstable"] or b["unstable"] for a, b in controls):
        warnings.append("unstable A/A controls")
    values = [x["saving"] for x in rows_out]
    rng = random.Random(seed)
    draws = [median(rng.choices(values, k=len(values))) for _ in range(10_000)]
    ci = [quantile(draws, .025), quantile(draws, .975)]
    bounds = {k: {"median": median(x[k] for x in rows_out),
                      "min": min(x[k] for x in rows_out), "max": max(x[k] for x in rows_out)}
              for k in ["saving", *LIMITS]}
    reversed_sign = median(by_order["AB"]) * median(by_order["BA"]) <= 0
    if reversed_sign or max(noise) >= abs(median(values)):
        warnings.append("order reversal or effect within A/A noise")
    repeated = [k for k in LIMITS if sum(k in row["violations"] for row in rows_out) >= 2]
    if repeated:
        warnings.append("repeated guard violations: " + ",".join(repeated))
    meets = median(values) >= .1 and ci[0] > 0 and all(bounds[k]["median"] <= v for k, v in LIMITS.items())
    return {"n": len(rows_out), "ranges": bounds, "bootstrap95": ci, "byOrder": by_order, "noise": noise,
                "warnings": warnings, "pairs": rows_out,
                "decision": "inconclusive" if warnings else ("review-only" if meets else "retain-simple")}
