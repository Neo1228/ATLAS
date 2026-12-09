#!/usr/bin/env python3
"""Aggregate the per-rate artefacts written by run-hot-sku-coordinator.sh into one table + report.json."""
import glob
import json
import os
import re
import sys

# docker compose --scale app=N 이 만드는 컨테이너 이름(`<project>-app-1`, `-app-2`, ...)을 모두 잡는다.
APP_NAME_PATTERN = re.compile(r"-app-\d+$")


def read_snapshot(path):
    snap = {"tables": {}, "rows": {}, "gate": {}, "fail_open": {}, "load_shedding": {}, "ls_duration": {}}
    for line in open(path):
        parts = line.rstrip("\n").split("|")
        key = parts[0]
        if key == "epoch":
            snap["epoch"] = float(parts[1])
        elif key == "xact":
            snap["xact"] = int(parts[1])
        elif key == "locxact":
            snap["locxact"] = int(parts[1])
        elif key == "wal":
            snap["wal_records"], snap["wal_bytes"] = int(parts[1]), int(parts[2])
        elif key == "tbl":
            snap["tables"][parts[1]] = tuple(int(x) for x in parts[2:5])
        elif key == "rows":
            snap["rows"][parts[1]] = int(parts[2])
        elif key == "gate":
            if len(parts) == 4:
                snap["gate"][f"{parts[1]}:{parts[2]}"] = float(parts[3])
            else:
                snap["gate"][parts[1]] = float(parts[2])
        elif key == "fail_open":
            snap["fail_open"][f"{parts[1]}:{parts[2]}"] = float(parts[3])
        elif key == "load_shedding" and len(parts) == 5:
            snap["load_shedding"][f"{parts[2]}:{parts[3]}"] = float(parts[4])
        elif key == "lsdur" and len(parts) == 5:
            # 필터 점유 시간(admitted) 누적 합과 건수. priority:sum 또는 priority:count
            snap["ls_duration"][f"{parts[2]}:{parts[3]}"] = float(parts[4])
        elif key == "hikari_timeout_total":
            snap["hikari_timeout_total"] = float(parts[1])
    return snap


def parse_invariant(log_path):
    text = open(log_path, errors="replace").read()
    match = re.search(r'INVARIANT (\{.*?\})(?:"| source)', text)
    if not match:
        return None
    raw = match.group(1).replace('\\"', '"')
    try:
        return json.loads(raw)
    except ValueError:
        return None


def read_window(run_dir):
    """k6 측정 창(epoch 초)을 읽는다. warmup과 JIT 구간을 CPU 통계에서 제외하는 기준이다."""
    path = os.path.join(run_dir, "k6-window.txt")
    if not os.path.exists(path):
        return None
    try:
        start, end = (float(x) for x in open(path).read().split())
    except (OSError, ValueError):
        return None
    return start, end


def in_window(timestamp, window):
    return window is None or window[0] <= timestamp <= window[1]


def series(path, name, window=None):
    values = []
    if not os.path.exists(path):
        return values
    for line in open(path):
        parts = line.split()
        if len(parts) >= 3 and parts[1].split("{")[0] == name:
            try:
                timestamp = float(parts[0])
                if not in_window(timestamp, window):
                    continue
                values.append(float(parts[-1]))
            except ValueError:
                pass
    return values


def docker_cpu(path, window=None):
    result = {}
    if not os.path.exists(path):
        return result
    for line in open(path):
        parts = line.split()
        if len(parts) < 3:
            continue
        try:
            timestamp = float(parts[0])
            if not in_window(timestamp, window):
                continue
            cpu = float(parts[2].rstrip("%"))
        except ValueError:
            continue
        result.setdefault(parts[1], []).append(cpu)
    return result


def app_cpu_summary(path, window=None, expected_replicas=None):
    """app replica별 샘플을 시각별로 합산한다. 반환: (합계 avg/max/n, 인스턴스 수).

    expected_replicas가 있으면 그 수만큼 샘플이 있는 시각만 합산한다. 일부 replica가 빠진
    샘플을 합산하면 2대 합계가 절반으로 보여 CPU 여유를 과대평가할 수 있기 때문이다.
    """
    per_timestamp = {}
    names = set()
    if not os.path.exists(path):
        return None, 0
    for line in open(path):
        parts = line.split()
        if len(parts) < 3 or not APP_NAME_PATTERN.search(parts[1]):
            continue
        try:
            timestamp = float(parts[0])
            if not in_window(timestamp, window):
                continue
            value = float(parts[2].rstrip("%"))
        except ValueError:
            continue
        names.add(parts[1])
        per_timestamp.setdefault(parts[0], []).append(value)
    if not names:
        return None, 0
    total_timestamps = len(per_timestamp)
    totals = [sum(values) for values in per_timestamp.values()
              if expected_replicas is None or len(values) == expected_replicas]
    if not totals:
        return None, len(names)
    return {"max": max(totals), "avg": sum(totals) / len(totals), "n": len(totals),
            "samples_complete": len(totals), "samples_total": total_timestamps}, len(names)


def stats(values):
    if not values:
        return None
    return {"max": max(values), "avg": sum(values) / len(values), "n": len(values)}


def merge_summaries(summaries):
    """generator별 summary를 합산한다. latency 분위수는 generator별 최댓값(보수적 상한)이다."""
    merged = {
        "offeredRate": sum(x.get("offeredRate", 0) for x in summaries),
        "duration": summaries[0].get("duration"),
        "stock": summaries[0].get("stock"),
        "skus": summaries[0].get("skus", 1),
        "testRunSeconds": max(x.get("testRunSeconds", 0.0) for x in summaries),
        "vusMax": sum(x.get("vusMax", 0) for x in summaries),
        "iterations": sum(x.get("iterations", 0) for x in summaries),
        "droppedIterations": sum(x.get("droppedIterations", 0) for x in summaries),
        "completedPerSecond": sum(x.get("completedPerSecond", 0.0) for x in summaries),
        "statusCounts": {},
        "latencyMs": {},
    }
    for x in summaries:
        for k, v in (x.get("statusCounts") or {}).items():
            merged["statusCounts"][k] = merged["statusCounts"].get(k, 0) + v
        for group, values in (x.get("latencyMs") or {}).items():
            target = merged["latencyMs"].setdefault(group, {})
            for key, value in values.items():
                if key == "count":
                    target[key] = (target.get(key) or 0) + (value or 0)
                elif isinstance(value, (int, float)):
                    target[key] = max(target.get(key, value), value)
    merged["generators"] = len(summaries)
    # EXP-180 필드.
    for key in ("executor", "rampSeconds", "preAllocatedVUs", "maxVUsConfigured", "summaryEpochMs", "testRunDurationMs"):
        merged[key] = summaries[0].get(key)
    merged["slowCounts"] = {}
    for x in summaries:
        for cls, buckets in (x.get("slowCounts") or {}).items():
            target = merged["slowCounts"].setdefault(cls, {})
            for key, value in buckets.items():
                target[key] = target.get(key, 0) + value
    return merged


def scheduled_per_second(executor, rate, ramp_seconds, seconds):
    """초 s에 도착하도록 예정된 iteration 수. constant는 rate, ramp는 0에서 rate까지 선형 증가의 적분."""
    def cumulative(t):
        if executor != "ramp":
            return rate * t
        return rate * t * t / (2 * ramp_seconds) if t <= ramp_seconds else rate * (ramp_seconds / 2 + (t - ramp_seconds))
    return [cumulative(s + 1) - cumulative(s) for s in range(seconds)]


def read_progress(path):
    """k6 stdout의 1초 진행 줄을 [(경과 초, 활성 VU, 누적 완료 수)]로 읽는다. warmup 로그는 읽지 않는다."""
    points = []
    if not os.path.exists(path):
        return points
    pattern = re.compile(r"^running \((?:(\d+)m)?([0-9.]+)s\), (\d+)/\d+ VUs, (\d+) complete")
    for line in open(path, errors="replace"):
        m = pattern.match(line)
        if m:
            points.append((int(m.group(1) or 0) * 60 + float(m.group(2)), int(m.group(3)), int(m.group(4))))
    return points


def interpolate(points, t):
    """(시각, 값) 점들 사이를 선형 보간한 t 시점의 값. 범위 밖은 끝 값."""
    if t <= points[0][0]:
        return points[0][1]
    for (t0, v0), (t1, v1) in zip(points, points[1:]):
        if t0 <= t <= t1:
            return v0 + (v1 - v0) * (t - t0) / (t1 - t0) if t1 > t0 else v1
    return points[-1][1]


def analyze_drops(progress, executor, rate, ramp_seconds, seconds):
    """초 단위 dropped 복원: 누적 dropped(t) = 누적 예정 도착(t) - 누적 완료(t) - 진행 중 iteration(t).

    진행 중 iteration은 k6 진행 줄의 활성 VU 수다(VU 하나가 iteration 하나). k6 안에서 초 단위 지표를 만들지 않고
    k6가 이미 쓰는 1초 진행 줄만 쓰므로 generator 부하가 늘지 않는다. 마지막 줄의 누적값은 k6 dropped_iterations와 대조한다.
    """
    if len(progress) < 5:
        return None
    scheduled = scheduled_per_second(executor, rate, ramp_seconds, seconds)
    cumulative_scheduled = [(0.0, 0.0)]
    for index, value in enumerate(scheduled):
        cumulative_scheduled.append((index + 1.0, cumulative_scheduled[-1][1] + value))
    cum = [(t, max(0.0, interpolate(cumulative_scheduled, t) - done - active)) for t, active, done in progress]
    done_points = [(t, done) for t, _, done in progress]
    at = [interpolate(cum, float(s)) for s in range(seconds + 1)]
    by_second = []
    for s in range(seconds):
        dropped = max(0.0, at[s + 1] - at[s])
        completed = interpolate(done_points, float(s + 1)) - interpolate(done_points, float(s))
        by_second.append({"second": s, "scheduled": round(scheduled[s], 1), "completed": round(completed, 1),
                          "dropped": round(dropped, 1),
                          "active_vus": next((a for t, a, _ in progress if t >= s + 1), progress[-1][1])})
    total = sum(x["dropped"] for x in by_second)
    first5 = sum(x["dropped"] for x in by_second if x["second"] < 5)
    from10 = [x for x in by_second if x["second"] >= 10]
    scheduled_from10 = sum(x["scheduled"] for x in from10)
    return {
        "total_dropped_reconstructed": round(total, 1),
        "dropped_first_5s": round(first5, 1),
        "share_first_5s": (first5 / total) if total > 0 else None,
        "dropped_from_10s": round(sum(x["dropped"] for x in from10), 1),
        "scheduled_from_10s": round(scheduled_from10, 1),
        "drop_ratio_from_10s": (sum(x["dropped"] for x in from10) / scheduled_from10) if scheduled_from10 else None,
        "peak_active_vus": max(a for _, a, _ in progress),
        "by_second": by_second,
    }


GOOD_STATUS = ("200", "201", "202", "409")


def good_rate_summary(status, dropped):
    """EXP-181 성공 지표. good은 200/201/202/409, bad는 그 밖의 응답(503, 5xx, 연결 오류 status 0).
    good_rate = good / (good + bad + dropped). 원 EXP-156 기준(완료, dropped, p95, p99)은 이 값과 따로 판정한다."""
    good = sum(v for k, v in status.items() if k in GOOD_STATUS)
    bad = sum(v for k, v in status.items() if k not in GOOD_STATUS)
    total = good + bad + dropped
    return {
        "good": good, "bad": bad, "bad_503": status.get("503", 0), "bad_conn_error": status.get("0", 0),
        "bad_other_5xx": bad - status.get("503", 0) - status.get("0", 0), "dropped": dropped,
        "good_rate": good / total if total else None,
        "bad_503_fraction": status.get("503", 0) / total if total else None,
    }


def shed_by_priority(delta):
    """앱 지표 atlas_http_load_shedding_requests_total의 run 전후 차이를 priority별 {admitted, shed, would_shed}로 묶는다."""
    result = {}
    for key, value in delta.items():
        priority, outcome = key.split(":", 1)
        result.setdefault(priority, {})[outcome] = value
    return result


def little_from_filter(before, after, test_run_seconds):
    """priority별 필터 점유 시간 누적(admitted)에서 Little 값을 계산한다.
    W = Δsum/Δcount (초), L_obs = Δsum/Δt (평균 동시 점유 수), 단 admitted 요청만의 값이다."""
    result = {}
    for key in after.get("ls_duration", {}):
        priority, kind = key.split(":", 1)
        if kind != "sum":
            continue
        d_sum = after["ls_duration"][key] - before.get("ls_duration", {}).get(key, 0.0)
        d_count = after["ls_duration"].get(f"{priority}:count", 0.0) - before.get("ls_duration", {}).get(f"{priority}:count", 0.0)
        result[priority] = {
            "admitted_count": d_count,
            "w_ms": (d_sum / d_count * 1000) if d_count else None,
            "l_obs": (d_sum / test_run_seconds) if test_run_seconds else None,
        }
    return result


def main():
    out, stock = sys.argv[1], int(sys.argv[2])
    rows = []
    for run_dir in sorted(glob.glob(os.path.join(out, "rate-*")), key=lambda p: int(p.rsplit("-", 1)[1])):
        rate = int(run_dir.rsplit("-", 1)[1])
        row = {"rate": rate}
        summary_files = sorted(glob.glob(os.path.join(run_dir, "summary*.json")))
        try:
            summaries = [json.load(open(path)) for path in summary_files]
            if not summaries:
                raise OSError("no summary")
            summary = merge_summaries(summaries)
        except (OSError, ValueError):
            row["error"] = "no k6 summary"
            rows.append(row)
            continue
        duration = int(open(os.path.join(run_dir, "duration-seconds.txt")).read())
        iterations = summary["iterations"]
        before = read_snapshot(os.path.join(run_dir, "before.txt"))
        after = read_snapshot(os.path.join(run_dir, "after.txt"))
        idle_start = read_snapshot(os.path.join(run_dir, "idle-start.txt"))
        idle_end = read_snapshot(os.path.join(run_dir, "idle-end.txt"))
        idle_seconds = idle_end["epoch"] - idle_start["epoch"]
        window = after["epoch"] - before["epoch"]
        idle_rate = (idle_end["xact"] - idle_start["xact"]) / idle_seconds
        idle_wal = (idle_end["wal_bytes"] - idle_start["wal_bytes"]) / idle_seconds
        raw_xact = after["xact"] - before["xact"]
        corrected_xact = raw_xact - idle_rate * window
        wal_bytes = after["wal_bytes"] - before["wal_bytes"]
        corrected_wal = wal_bytes - idle_wal * window
        status = summary["statusCounts"]
        reserved = status.get("201", 0) + status.get("200", 0)
        rejected = status.get("409", 0)
        pending = status.get("202", 0)
        other = sum(v for k, v in status.items() if k not in ("200", "201", "202", "409"))
        state_counts = {}
        for line in open(os.path.join(run_dir, "workflow-states.txt")):
            if "|" in line:
                state, count = line.strip().split("|")
                state_counts[state] = int(count)
        table_deltas = {}
        for table, (ins, upd, dele) in after["tables"].items():
            b_ins, b_upd, b_del = before["tables"].get(table, (0, 0, 0))
            delta = (ins - b_ins, upd - b_upd, dele - b_del)
            if any(delta):
                table_deltas[table] = delta
        row_deltas = {t: after["rows"][t] - before["rows"].get(t, 0) for t in after["rows"]}
        invariant = None
        invariant_path = os.path.join(run_dir, "invariant.json")
        if os.path.exists(invariant_path):
            invariant = json.load(open(invariant_path))
        if invariant is None:
            for log_path in sorted(glob.glob(os.path.join(run_dir, "k6*.log"))):
                if "warmup" in os.path.basename(log_path):
                    continue
                parsed = parse_invariant(log_path)
                if parsed and parsed.get("readable"):
                    invariant = parsed
        workflow_reserved = state_counts.get("RESERVED", 0)
        workflow_failed = state_counts.get("FAILED", 0)
        inv_ok = None
        if invariant and invariant.get("readable"):
            # reserved는 k6의 누적 201 응답 수다. 원격 TTL이 재고를 회수한 뒤에는 누적 승인 수가
            # 현재 stock보다 클 수 있으므로 판정에 쓰지 않는다. 정본은 location snapshot이다.
            inv_ok = invariant["capacityConserved"] and invariant["notOversold"]
        actuator = os.path.join(run_dir, "actuator.log")
        metric_window = read_window(run_dir)
        if summary.get("summaryEpochMs") and summary.get("testRunDurationMs"):
            # k6 VU 초기화(PRE_VUS가 크면 길다)를 빼고 시나리오가 돈 구간만 CPU 통계에 쓴다.
            end_epoch = summary["summaryEpochMs"] / 1000
            metric_window = (end_epoch - summary["testRunDurationMs"] / 1000 - 2, end_epoch + 1)
        cpu = docker_cpu(os.path.join(run_dir, "docker-stats.log"), metric_window)
        app_instances = {name: stats(values) for name, values in cpu.items() if APP_NAME_PATTERN.search(name)}
        replicas_path = os.path.join(run_dir, "app-replicas.txt")
        app_replicas = int(open(replicas_path).read().strip()) if os.path.exists(replicas_path) else None
        app_cpu, app_instance_count = app_cpu_summary(
                os.path.join(run_dir, "docker-stats.log"), metric_window, app_replicas)
        if app_replicas is None:
            app_replicas = app_instance_count
        redis_cpu = next((stats(v) for k, v in cpu.items() if k.endswith("-redis-1")), None)
        gate_delta = {k: after["gate"].get(k, 0) - before["gate"].get(k, 0) for k in after["gate"]}
        fail_open_delta = {k: after["fail_open"].get(k, 0) - before["fail_open"].get(k, 0) for k in after["fail_open"]}
        mode_path = os.path.join(run_dir, "gate-mode.txt")
        gate_mode = open(mode_path).read().split() if os.path.exists(mode_path) else ["off", "none"]
        timeline = []
        if os.path.exists(os.path.join(run_dir, "k6.log")):
            for m in re.finditer(r"running \(([0-9.]+)s\), \d+/\d+ VUs, (\d+) complete", open(os.path.join(run_dir, "k6.log"), errors="replace").read()):
                timeline.append((float(m.group(1)), int(m.group(2))))
        stop_path = os.path.join(run_dir, "redis-stop-epoch.txt")
        redis_stop_rel = None
        if os.path.exists(stop_path):
            win = open(os.path.join(run_dir, "k6-window.txt")).read().split()
            redis_stop_rel = float(open(stop_path).read()) - float(win[0])
        loc_cpu = next((stats(v) for k, v in cpu.items() if k.endswith("-location-1")), None)
        k6_cpu = next((stats(v) for k, v in cpu.items() if "-k6-run-" in k), None)
        pg_cpu = next((stats(v) for k, v in cpu.items() if "order-postgres" in k), None)
        lat = summary["latencyMs"]
        row.update({
            "offered": summary["offeredRate"],
            "skus": summary.get("skus", 1),
            "stock": summary.get("stock"),
            "iterations": iterations,
            "completed_per_s": iterations / duration,
            "completed_drain_per_s": iterations / summary["testRunSeconds"],
            "completed_in_window_per_s": iterations / duration,
            "test_run_s": summary["testRunSeconds"],
            "cpu_window": "k6" if metric_window else "all",
            "warmup": open(os.path.join(run_dir, "warmup.txt")).read().strip()
            if os.path.exists(os.path.join(run_dir, "warmup.txt")) else None,
            "dropped": summary["droppedIterations"],
            "vus_max": summary.get("vusMax"),
            "reserved": reserved, "rejected_409": rejected, "pending_202": pending, "other": other,
            "status_counts": status,
            "latency_all": lat["all"], "latency_rejected": lat["rejected"], "latency_reserved": lat["reserved"],
            "latency_admitted": lat.get("admitted"), "latency_error": lat.get("error"), "slow_counts": summary.get("slowCounts"),
            "executor": summary.get("executor"), "ramp_seconds": summary.get("rampSeconds"),
            "pre_allocated_vus": summary.get("preAllocatedVUs"),
            "scheduled_offered": sum(scheduled_per_second(summary.get("executor") or "constant", summary["offeredRate"],
                                                           summary.get("rampSeconds") or 0, duration)),
            "drop_analysis": analyze_drops(read_progress(os.path.join(run_dir, "k6.log")), summary.get("executor") or "constant",
                                           summary["offeredRate"], summary.get("rampSeconds") or 0, duration),
            "load_shedding_delta": {k: after["load_shedding"].get(k, 0) - before["load_shedding"].get(k, 0) for k in after["load_shedding"]},
            "shed_by_priority": shed_by_priority({k: after["load_shedding"].get(k, 0) - before["load_shedding"].get(k, 0) for k in after["load_shedding"]}),
            "good_rate": good_rate_summary(status, summary["droppedIterations"]),
            "little_filter": little_from_filter(before, after, summary["testRunSeconds"]),
            "load_shedding_limits": open(os.path.join(run_dir, "load-shedding-limits.txt")).read().strip()
            if os.path.exists(os.path.join(run_dir, "load-shedding-limits.txt")) else None,
            "xact_raw": raw_xact, "xact_per_order_raw": raw_xact / iterations if iterations else None,
            "xact_per_order_net_of_idle": corrected_xact / iterations if iterations else None,
            "idle_xact_per_s": idle_rate, "window_s": window,
            "wal_bytes_per_order_net": corrected_wal / iterations if iterations else None,
            "wal_records_per_order": (after["wal_records"] - before["wal_records"]) / iterations if iterations else None,
            "location_xact_per_order": (after["locxact"] - before["locxact"]) / iterations if iterations else None,
            "workflow_states": state_counts,
            "workflow_failed": workflow_failed,
            "nonterminal_after_settle": int(open(os.path.join(run_dir, "nonterminal.txt")).read()),
            "table_tuple_deltas_ins_upd_del": table_deltas,
            "row_count_deltas": row_deltas,
            "hikari_pending": stats(series(actuator, "hikaricp_connections_pending", metric_window)),
            "hikari_active": stats(series(actuator, "hikaricp_connections_active", metric_window)),
            "hikari_max": stats(series(actuator, "hikaricp_connections_max", metric_window)),
            "hikari_timeout_delta": (after.get("hikari_timeout_total", 0) - before.get("hikari_timeout_total", 0)),
            "process_cpu_usage": stats(series(actuator, "process_cpu_usage", metric_window)),
            "tomcat_busy": stats(series(actuator, "tomcat_threads_busy_threads", metric_window)),
            "gate_mode": gate_mode, "gate_delta": gate_delta, "gate_fail_open_reason": fail_open_delta,
            "generators": summary.get("generators", 1), "docker_cpu_pct_redis": redis_cpu,
            "k6_timeline_cum_complete": timeline, "redis_stop_s_after_k6_launch": redis_stop_rel,
            "workflow_rows_per_order": row_deltas.get("order_inventory_reservation_workflow", 0) / iterations if iterations else None,
            "docker_cpu_pct_app": app_cpu, "docker_cpu_pct_app_instances": app_instances, "app_replicas": app_replicas,
            "docker_cpu_pct_location": loc_cpu, "docker_cpu_pct_k6": k6_cpu, "docker_cpu_pct_order_pg": pg_cpu,
            "invariant": invariant, "invariant_ok": inv_ok,
            "app_error_lines": int(open(os.path.join(run_dir, "app-error-lines.txt")).read().strip() or 0)
            if os.path.exists(os.path.join(run_dir, "app-error-lines.txt")) else None,
        })
        rows.append(row)

    with open(os.path.join(out, "report.json"), "w") as handle:
        json.dump(rows, handle, indent=2)

    def f(value, digits=1):
        return "n/a" if value is None else f"{value:.{digits}f}"

    header = ("skus | offered | completed/window | dropped | 201 responses | 409 rejected | 202/other | "
              "p50/p95/p99 ms (all) | p50 ms rejected | tx/order raw | tx/order net | WAL B/order | "
              "app CPU% sum avg/max (n, window) | pg CPU% avg/max | hikari pending max | k6 CPU% avg/max | "
              "location CPU% avg/max | invariant")
    print(header)
    for r in rows:
        if "error" in r:
            print(f"{r['rate']} | {r['error']}")
            continue
        la = r["latency_all"]
        cpu = r["docker_cpu_pct_app"]
        pg = r["docker_cpu_pct_order_pg"]
        hp = r["hikari_pending"]
        print(" | ".join([
            str(r["skus"]), str(r["offered"]), f(r["completed_per_s"]), str(r["dropped"]), str(r["reserved"]), str(r["rejected_409"]),
            f"{r['pending_202']}/{r['other']}",
            f"{f(la['med'])}/{f(la['p(95)'])}/{f(la['p(99)'])}",
            f((r["latency_rejected"] or {}).get("med")),
            f(r["xact_per_order_raw"], 2), f(r["xact_per_order_net_of_idle"], 2), f(r["wal_bytes_per_order_net"], 0),
            f"{f(cpu['avg'], 0)}/{f(cpu['max'], 0)} ({r['app_replicas']})" if cpu else "n/a",
            f"{f(pg['avg'], 0)}/{f(pg['max'], 0)}" if pg else "n/a",
            f(hp["max"], 0) if hp else "n/a",
            (lambda c: f"{f(c['avg'], 0)}/{f(c['max'], 0)}" if c else "n/a")(r["docker_cpu_pct_k6"]),
            (lambda c: f"{f(c['avg'], 0)}/{f(c['max'], 0)}" if c else "n/a")(r["docker_cpu_pct_location"]),
            str(r["invariant_ok"]),
        ]))
    print()
    for r in rows:
        if "error" in r:
            continue
        print(f"rate {r['rate']}: generators={r['generators']} gate={r['gate_mode']} gate_delta={r['gate_delta']} fail_open_reason={r['gate_fail_open_reason']} workflow_rows/order={f(r['workflow_rows_per_order'], 3)} "
              f"redis_cpu={r['docker_cpu_pct_redis']}")
    for r in rows:
        if "error" in r:
            continue
        lr, la_ = r["latency_rejected"] or {}, r["latency_admitted"] or {}
        ta = r["drop_analysis"] or {}
        print(f"rate {r['rate']}: executor={r['executor']} pre_vus={r['pre_allocated_vus']} vus_max={r['vus_max']} "
              f"rejected p95/p99/max={f(lr.get('p(95)'))}/{f(lr.get('p(99)'))}/{f(lr.get('max'))} "
              f"admitted n={la_.get('count')} p95/p99/max={f(la_.get('p(95)'))}/{f(la_.get('p(99)'))}/{f(la_.get('max'))} "
              f"slow={r['slow_counts']} dropped reconstructed={ta.get('total_dropped_reconstructed')} first5={ta.get('dropped_first_5s')} "
              f"from10={ta.get('dropped_from_10s')}/{ta.get('scheduled_from_10s')} shed={r['load_shedding_delta']}")
        gr = r["good_rate"]
        crit = (r["little_filter"] or {}).get("critical") or {}
        print(f"rate {r['rate']}: good_rate={f(gr['good_rate'] * 100 if gr['good_rate'] is not None else None, 3)}% "
              f"good={gr['good']} bad={gr['bad']} (503={gr['bad_503']} conn={gr['bad_conn_error']} other5xx={gr['bad_other_5xx']}) "
              f"dropped={gr['dropped']} bad503_fraction={f(gr['bad_503_fraction'] * 100 if gr['bad_503_fraction'] is not None else None, 3)}% "
              f"filter critical admitted={f(crit.get('admitted_count'), 0)} W_ms={f(crit.get('w_ms'), 2)} L_obs={f(crit.get('l_obs'), 2)} "
              f"shed_by_priority={r['shed_by_priority']} limits={r['load_shedding_limits']}")
    for r in rows:
        if "error" in r:
            continue
        print(f"rate {r['rate']}: workflow_states={r['workflow_states']} nonterminal={r['nonterminal_after_settle']} "
              f"row_deltas={r['row_count_deltas']} tuple_deltas(ins,upd,del)={r['table_tuple_deltas_ins_upd_del']}")


if __name__ == "__main__":
    main()
