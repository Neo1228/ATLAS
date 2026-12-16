#!/usr/bin/env python3
"""EXP-224 원자료 판정. 불완전한 실행은 채택 근거에서 제외하되 실패 건을 분모에서 빼지 않는다."""

import argparse
import csv
import json
import math
from collections import defaultdict
from datetime import datetime
from pathlib import Path

INF = math.inf
PERCENTILES = (50, 95, 99)
NORMAL = {"before", "after"}
ORDERS = ("AB", "BA", "BA", "AB")


def quantiles(samples):
    values = sorted(samples)
    result = {}
    for p in PERCENTILES:
        value = values[(p * len(values) + 99) // 100 - 1] if values else None
        result[f"p{p}"] = "+inf" if value == INF else value
    return result


def seconds(value):
    return int(value) / 1e9


def elapsed(start, end):
    a, b = (datetime.fromisoformat(value.replace("Z", "+00:00")) for value in (start, end))
    result = (b - a).total_seconds()
    if result < 0:
        raise ValueError("커밋·관측 시각 역전")
    return result


def read_csv(path):
    with path.open(encoding="utf-8", newline="") as source:
        return list(csv.DictReader(source))


def by_id(rows):
    keyed = {row["n"]: row for row in rows}
    if len(keyed) != len(rows):
        raise ValueError("중복 합성 입력 번호")
    return keyed


def latency(inputs, commits, stopped_ns):
    records = by_id(inputs)
    results = by_id(commits)
    if records.keys() != results.keys():
        raise ValueError("입력과 관측의 표본 불일치")
    visible, applied, source, queue, waits = [], [], [], [], []
    events, fallback, rejected = [], [], 0
    for n, row in records.items():
        seen = results[n]
        ok = row["result"] == "committed"
        rejected += not ok
        queue.append(seconds(row["start_ns"]) - seconds(row["due_ns"]))
        source.append(seconds(row["returned_ns"]) - seconds(row["start_ns"]) if ok else INF)
        observed = seen["visible"] == "true" and ok
        if ok:
            events.append((int(row["returned_ns"]), 1))
            if observed:
                events.append((int(seen["poll_end_ns"]), -1))
            else:
                waits.append(max(0, stopped_ns - int(row["returned_ns"])) / 1e9)
        if not observed:
            visible.append(INF)
            applied.append(INF)
        elif not all(seen[key] for key in ("refund_commit", "adjustment_commit", "observed")):
            # DB 시각이 없는 실행은 별도 보조군이다. 단조 시계 상·하한만 기록한다.
            lower = max(0, int(seen["previous_miss_ns"] or 0) - int(row["returned_ns"]))
            upper = int(seen["poll_end_ns"]) - int(row["before_commit_ns"])
            fallback.append({"n": n, "min_s": lower / 1e9, "max_s": upper / 1e9})
            visible.append(INF)
            applied.append(INF)
        else:
            committed = elapsed(seen["refund_commit"], seen["adjustment_commit"])
            delay = elapsed(seen["refund_commit"], seen["observed"])
            if delay < committed:
                raise ValueError("보정 커밋보다 빠른 관측 시각")
            applied.append(committed)
            visible.append(delay)
    backlog = peak = tail = 0
    last_input = max((ts for ts, delta in events if delta == 1), default=0)
    for ts, delta in sorted(events):
        backlog += delta
        peak = max(peak, backlog)
        if ts <= last_input:
            tail = backlog
    duration = (last_input - min((ts for ts, _ in events), default=0)) / 1e9
    finite = [delay for delay in visible if delay != INF]
    return {
        "offered": len(records), "rejected_or_unknown": rejected, "pending": len(waits),
        "fallback": fallback, "oldest_pending_s": max(waits, default=None),
        "peak_backlog": peak, "backlog_at_last_input": tail,
        "backlog_growth_per_s": tail / duration if duration > 0 else None,
        "visible_s": quantiles(visible), "visible_complete_s": quantiles(finite),
        "commit_s": quantiles(applied), "commit_complete_s": quantiles(v for v in applied if v != INF),
        "max_visible_s": max(finite, default=None),
        "over_60s_fraction": sum(d > 60 for d in visible) / len(visible) if visible else None,
        "source_s": quantiles(source), "submit_lag_s": quantiles(queue),
    }


def db_cpu(state):
    for line in state["dbCpuStat"].splitlines():
        if line.startswith("usage_usec "):
            return int(line.split()[1])
    return None


def summarize(path):
    config = json.loads((path / "config.json").read_text(encoding="utf-8"))
    if not config.get("finished"):
        raise ValueError("실행 중단 또는 아직 기록 중")
    case = config["run"]
    inputs = read_csv(path / "input.csv")
    latency_data = latency(inputs, read_csv(path / "commits.csv"), config["observedUntilNs"])
    rows = 0 if case["load"] == "idle" else case["targets"]
    if case["matrix"] not in {"pilot", "ab"} or case["load"] not in {"idle", "burst", "steady-one", "steady-two"}:
        raise ValueError("미등록 실행군")
    if case["matrix"] == "ab":
        targets = 3600 if case["load"].startswith("steady-") else 600
        if case["targets"] != targets or case["history"] not in {0, 10000, 100000}:
            raise ValueError("사전 등록한 이력·대상 건수 불일치")
    if case["width"] != (2 if case["load"] == "steady-two" else 1):
        raise ValueError("환불당 항목 수 불일치")
    if len(inputs) * case["width"] != rows or any(int(i["width"]) != case["width"] for i in inputs):
        raise ValueError("사전 등록한 변경 건수·항목 수와 입력 불일치")
    diffs = read_csv(path / "diff.csv")
    cycles = read_csv(path / "cycles.csv")
    if any(None in cycle for cycle in cycles):
        raise ValueError("회차 CSV 열 개수 불일치")
    waits = read_csv(path / "waits.csv")
    statements = json.loads((path / "statements.json").read_text(encoding="utf-8"))
    plans = json.loads((path / "plans.json").read_text(encoding="utf-8"))
    if [d["stage"] for d in diffs] != ["drained", "replay"] or not cycles or len(plans) != 3:
        raise ValueError("대조·회차·계획 증거 부족")
    failures = []
    for diff in diffs:
        if (any(int(diff[key]) for key in ("missing", "extra", "wrong_net", "duplicates"))
                or diff["original_changed"] != "false" or int(diff["new_rows"]) != rows
                or int(diff["new_micros"]) != -10_000_000_000 * rows):
            failures.append(f"대조 차이:{diff['stage']}")
    if config["failures"] or config["replayInserted"] or any(
            c["result"] == "error" or int(c["errors"]) for c in cycles):
        failures.append("회차 오류 또는 재검사 추가분")
    if latency_data["rejected_or_unknown"] or latency_data["pending"] or latency_data["fallback"]:
        failures.append("미완료·오류 또는 커밋 시각 미확인")
    if rows and case["phase"] in NORMAL and case["matrix"] == "ab":
        p95 = latency_data["visible_s"]["p95"]
        if p95 == "+inf" or p95 > 60:
            failures.append("가시화 p95 목표 초과")
    if (config["nanoCpus"] != 2_000_000_000 or config["memory"] != 4 << 30
            or config["heapLimit"] != 1 << 30 or not config["jdk"].startswith("25")
            or config["db"]["fsync"] != "on" or config["db"]["commit_clock"] != "on"):
        failures.append("실험 자원 또는 커밋 설정 불일치")
    direct = "reconcileConversionAdjustments"
    scheduled = "reconcileForClose"
    scans = [cycle for cycle in cycles if cycle["phase"] in {direct, scheduled}]
    if not scans or any(int(c["reservation_locks"]) != case["history"] + case["targets"] for c in scans):
        failures.append("전체 순회 잠금 수 불일치")
    if config.get("schedulerEntry") == scheduled:
        uses_scheduler = case["phase"] not in {"adjustment", "observer-off"}
        if uses_scheduler != any(cycle["phase"] == scheduled for cycle in scans):
            failures.append("스케줄러 대조 자료 불일치")
    first = scans[0] if scans else None
    first_scan_s = seconds(first["end_ns"]) - seconds(first["start_ns"]) if first else None
    before, after = (db_cpu(config[point]) for point in ("before", "after"))
    summary = {
        "case": case, "path": path.name, "failures": failures,
        "db_cpu_s": (after - before) / 1e6 if after is not None and before is not None else None,
        "replay_s": seconds(config["replayNanos"]), "polls": len(scans),
        "cycle_sql_calls": sum(int(c["queries"]) for c in cycles),
        "reservation_locks": sum(int(c["reservation_locks"]) for c in cycles),
        "page_reads": sum(int(c["pages"]) for c in cycles),
        "db_rows_including_observer": sum(row["rows"] for row in statements),
        "db_lock_peak": max((int(row["db_lock"]) for row in waits), default=None),
        "pool_wait_peak": max((int(row["waiting"]) for row in waits), default=None),
        "first_adjustment_s": first_scan_s if first and first["phase"] == direct else None,
        "first_scheduled_reconcile_s": first_scan_s if first and first["phase"] == scheduled else None,
        **latency_data,
    }
    return config, summary


def evaluate(root):
    groups = defaultdict(dict)
    result = {"runs": [], "pairs": [], "invalid": [], "complete_conditions": []}
    for path in sorted(item for item in root.iterdir() if item.is_dir() and item.name.startswith(("pilot-", "ab-"))):
        try:
            config, run = summarize(path)
            c = config["run"]
            key = (c["matrix"], c["load"], c["phase"], c["history"], c["pair"])
            variant = "A" if c["page"] == 200 else "B"
            if variant in groups[key] or c["page"] not in {200, 600} or c["pair"] not in range(1, 5):
                raise ValueError("실행군 또는 반복 번호 오류")
            groups[key][variant] = (config, run)
            result["runs"].append(run)
        except (OSError, TypeError, ValueError, KeyError, IndexError) as error:
            result["invalid"].append({"path": path.name, "reason": str(error)})
    covered = defaultdict(set)
    controls = {}
    for key, arms in sorted(groups.items()):
        if set(arms) != {"A", "B"}:
            result["invalid"].append({"condition": key, "reason": "비교군 누락"})
            continue
        a, baseline = arms["A"]
        b, candidate = arms["B"]
        same = ("original", "counts", "paidAt", "jdk", "os", "heapLimit", "nanoCpus", "memory",
                "imageId", "revision", "seed", "db")
        first, second = (arms[k][0] for k in ORDERS[key[-1] - 1])
        control = controls.setdefault(key[:-1], a)
        if (any(a.get(k) != b.get(k) or a.get(k) != control.get(k) or a.get(k) is None for k in same)
                or elapsed_order_invalid(first["finish"], second["start"])):
            result["invalid"].append({"condition": key, "reason": "시드·환경·순서 불일치"})
            continue
        x, y = (sample["source_s"]["p95"] for sample in (baseline, candidate))
        ratio = y / x if isinstance(x, (float, int)) and x > 0 and isinstance(y, (float, int)) else None
        if key[0] == "ab" and baseline["offered"] and (ratio is None or ratio > 1.1):
            candidate["failures"].append("원천 p95 10% 초과 악화 또는 비교 불가")
        result["pairs"].append({"condition": key, "source_p95_B_over_A": ratio})
        if key[0] == "ab":
            covered[key[:-1]].add(key[-1])
    result["complete_conditions"] = [key for key, pairs in covered.items() if len(pairs) == 4]
    if not groups:
        result["invalid"].append({"reason": "실험 자료 없음"})
    return result


def elapsed_order_invalid(finish, start):
    return datetime.fromisoformat(finish.replace("Z", "+00:00")) > datetime.fromisoformat(start.replace("Z", "+00:00"))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    parser.add_argument("--require-four", action="store_true", help="모든 조건에 AB·BA·BA·AB 네 쌍 필수")
    parser.add_argument("--require-grid", action="store_true", help="유휴·변경·연속 유입의 전체 정상군 필수")
    args = parser.parse_args()
    report = evaluate(args.root)
    if args.require_grid:
        required = {("ab", load, phase, history) for history in (0, 10000, 100000)
                    for load in ("idle", "burst", "steady-one", "steady-two")
                    for phase in NORMAL if load != "idle" or phase == "before"}
        for condition in sorted(required.difference(report["complete_conditions"])):
            report["invalid"].append({"condition": condition, "reason": "정상군 4쌍 미완료"})
    print(json.dumps(report, ensure_ascii=False, indent=2, allow_nan=False))
    if report["invalid"] or (args.require_four and len(report["complete_conditions"]) * 4 != len(report["pairs"])):
        return 2
    return 1 if any(run["failures"] for run in report["runs"]) else 0


if __name__ == "__main__":
    raise SystemExit(main())
