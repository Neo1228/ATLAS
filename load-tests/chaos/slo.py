#!/usr/bin/env python3
"""Turn a k6 summary and the canary timeline into SLO numbers.

Reported for each phase (warmup/fault/recovery/after) and overall:
  - end-to-end checkout p95/p99 (POST /payment start -> checkout PAID)
  - session error rate and completion rate
  - HTTP request failure rate
  - recovery seconds after the fault window ended (two consecutive canary
    successes, one probe interval apart)

A scenario can have a high fault-phase error rate and still pass: what must hold
are the invariants in audit.py. The SLO numbers say what the buyer saw.
"""

import json
import os

PHASES = ("warmup", "fault", "recovery", "after")


def _values(summary, name):
    metric = (summary.get("metrics") or {}).get(name) or {}
    return metric.get("values") or {}


def summarize(summary_path, timeline_path=None, fault_start_ms=None,
              fault_end_ms=None, planned_sessions=None):
    with open(summary_path, encoding="utf-8") as handle:
        summary = json.load(handle)

    phases = {}
    total_sessions = 0
    total_failed = 0
    for phase in PHASES:
        trend = _values(summary, f"checkout_e2e_{phase}")
        sessions = int(_values(summary, f"sessions_{phase}").get("count", 0) or 0)
        failed = int(_values(summary, f"sessions_failed_{phase}").get("count", 0) or 0)
        return_errors = int(_values(summary, f"payment_return_error_{phase}").get("count", 0) or 0)
        total_sessions += sessions
        total_failed += failed
        phases[phase] = {
            "sessions": sessions,
            "failed": failed,
            "completed": sessions - failed,
            "errorRate": round(failed / sessions, 4) if sessions else None,
            "returnErrors": return_errors,
            "p50": _round(trend.get("p(50)")),
            "p95": _round(trend.get("p(95)")),
            "p99": _round(trend.get("p(99)")),
            "avg": _round(trend.get("avg")),
            "max": _round(trend.get("max")),
        }

    http_failed = _values(summary, "http_req_failed")
    http_reqs = _values(summary, "http_reqs")
    dropped = _values(summary, "dropped_iterations")
    planned = planned_sessions
    completion = {
        "sessions": total_sessions,
        "completed": total_sessions - total_failed,
        "planned": planned,
        "rate": round((total_sessions - total_failed) / total_sessions, 4)
        if total_sessions else None,
        "plannedRate": round((total_sessions - total_failed) / planned, 4) if planned else None,
    }
    overall = {
        "p95": phases["after"]["p95"] or phases["warmup"]["p95"] or phases["recovery"]["p95"],
        "p99": phases["after"]["p99"] or phases["warmup"]["p99"] or phases["recovery"]["p99"],
        "httpRequests": int(http_reqs.get("count", 0) or 0),
        "httpFailedRate": round(float(http_failed.get("rate", 0) or 0), 4),
        "droppedIterations": int(dropped.get("count", 0) or 0),
    }
    # Overall end-to-end percentile is not the max of phase percentiles. Take the
    # union of the per-phase trends by re-reading the raw samples is not possible
    # from a summary; report the steady-state ('after') and the worst phase.
    worst_p95 = max((item["p95"] or 0) for item in phases.values())
    overall["worstPhaseP95"] = _round(worst_p95)

    recovery = recovery_seconds(timeline_path, fault_end_ms)
    rto = recovery_seconds(timeline_path, fault_start_ms) if fault_start_ms else None
    return {
        "phases": phases,
        "completion": completion,
        "overall": overall,
        "recoverySeconds": recovery,
        "rtoSeconds": rto,
        "faultWindow": {"startMs": fault_start_ms, "endMs": fault_end_ms},
        "verdict": {
            "completed": completion["rate"] is not None and completion["rate"] >= 0.95,
            "errorRate": (total_failed / total_sessions) if total_sessions else 1.0,
            "recovered": recovery is not None and recovery <= 60,
        },
    }


def recovery_seconds(timeline_path, fault_end_ms):
    if not timeline_path or not fault_end_ms or not os.path.exists(timeline_path):
        return None
    attempts = []
    with open(timeline_path, encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if not line:
                continue
            try:
                attempts.append(json.loads(line))
            except json.JSONDecodeError:
                continue
    ordered = sorted(attempts, key=lambda item: item["ts"])
    for index in range(len(ordered) - 1):
        first, second = ordered[index], ordered[index + 1]
        if first["ts"] < fault_end_ms:
            continue
        if first.get("ok") and second.get("ok"):
            return round((first["ts"] - fault_end_ms) / 1000.0, 1)
    return None


def _round(value):
    return round(float(value), 1) if value is not None else None


def markdown(result):
    lines = [
        "| phase | sessions | completed | error rate | p95 ms | p99 ms |",
        "|---|---|---|---|---|---|",
    ]
    for phase in PHASES:
        item = (result.get("phases") or {}).get(phase) or {}
        lines.append(
            f"| {phase} | {item.get('sessions', '-')} | {item.get('completed', '-')} | "
            f"{_pct(item.get('errorRate'))} | {_num(item.get('p95'))} | {_num(item.get('p99'))} |")
    completion = result.get("completion") or {}
    overall = result.get("overall") or {}
    lines += [
        "",
        f"- 계획 세션: {completion.get('planned') or '-'}"
        f", 완료 {completion.get('completed', '-')}/{completion.get('sessions', '-')}"
        f" (완료율 {_pct(completion.get('rate'))})",
        f"- HTTP 요청 실패율: {_pct(overall.get('httpFailedRate'))}"
        f", dropped iterations {overall.get('droppedIterations', '-')}",
        (f"- 복구 시간(해제 뒤): {result['recoverySeconds']}초"
         if result.get("recoverySeconds") is not None else "- 복구 시간(해제 뒤): 미관측"),
        (f"- RTO(장애 시작 뒤 첫 연속 성공): {result.get('rtoSeconds')}초"
         if result.get("rtoSeconds") is not None else "- RTO: 미관측"),
    ]
    return "\n".join(lines)


def _pct(value):
    return "-" if value is None else f"{value * 100:.2f}%"


def _num(value):
    return "-" if value is None else f"{value:.1f}"


if __name__ == "__main__":
    import argparse
    parser = argparse.ArgumentParser()
    parser.add_argument("summary")
    parser.add_argument("--timeline")
    parser.add_argument("--fault-start", type=int)
    parser.add_argument("--fault-end", type=int)
    parser.add_argument("--planned", type=int)
    parser.add_argument("--json-out")
    args = parser.parse_args()
    data = summarize(args.summary, args.timeline, args.fault_start,
                     args.fault_end, args.planned)
    print(markdown(data))
    if args.json_out:
        with open(args.json_out, "w", encoding="utf-8") as handle:
            json.dump(data, handle, indent=2, ensure_ascii=False)
