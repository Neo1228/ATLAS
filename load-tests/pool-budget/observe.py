"""로컬 Docker 실험의 관측 전용 질의. 원본 SQL, HTTP 본문, JWT, JDBC 주소는 기록하지 않는다."""

import concurrent.futures
import csv
import json
import math
import re
import threading
import time
from pathlib import Path

SESSIONS = """
SELECT json_build_object(
    'dbMs', floor(extract(epoch FROM clock_timestamp())*1000),
    'observer', count(*) FILTER (WHERE application_name='pb-observer'),
    'active', count(*) FILTER (WHERE application_name<>'pb-observer' AND state='active'),
    'idle', count(*) FILTER (WHERE application_name<>'pb-observer' AND state='idle'),
    'idleTx', count(*) FILTER (WHERE application_name<>'pb-observer' AND state LIKE 'idle in transaction%'),
    'lockWait',count(*) FILTER (WHERE wait_event_type='Lock'),
    'sessions', count(*) FILTER (WHERE application_name<>'pb-observer'),
    'retiring', count(*) FILTER (WHERE application_name='old1')
) FROM pg_stat_activity WHERE datname=current_database() AND backend_type='client backend'
"""
PROGRESS = """
SELECT json_build_object(
    'first', (SELECT count(*) FROM budget_probe.first_reserved),
    'created', count(*),
    'pending', count(*) FILTER (WHERE state='RESERVATION_PENDING'),
    'nowReserved', count(*) FILTER (WHERE state='RESERVED')
) FROM buyer_checkout WHERE idempotency_key LIKE 'pb-co-%'
"""
RECONCILE = """
WITH first AS (
    SELECT business_key, checkout_id, pg_xact_commit_timestamp(xmin) AS committed, observed_at
    FROM budget_probe.first_reserved
), co AS (
    SELECT c.idempotency_key k, c.state, c.checkout_id, f.committed, f.observed_at, f.business_key first_key,
           f.checkout_id IS NOT NULL AS seen,
           (SELECT count(*) FROM purchase_order o WHERE o.checkout_id=c.checkout_id) AS orders,
           (SELECT count(*) FROM purchase_order o JOIN order_inventory_reservation_workflow w
              ON o.reservation_workflow_id=w.workflow_id AND o.order_id=w.order_id
             WHERE o.checkout_id=c.checkout_id) AS matched
    FROM buyer_checkout c LEFT JOIN first f ON c.checkout_id=f.checkout_id
    WHERE c.idempotency_key LIKE 'pb-co-%'
)
SELECT json_build_object(
    'submitted', count(*),
    'duplicate', count(*) - count(DISTINCT k),
    'unmatched', count(*) FILTER (WHERE seen AND (orders<>1 OR matched<>1 OR first_key<>k)),
    'missingTimestamp', count(*) FILTER (WHERE seen AND committed IS NULL),
    'first', count(*) FILTER (WHERE committed<=to_timestamp(:deadline_ms/1000.0)),
    'expiredAfter', count(*) FILTER (WHERE seen AND state IN ('EXPIRED','CANCELLED')),
    'failed', count(*) FILTER (WHERE state IN ('FAILED','CANCELLED','EXPIRED')),
    'pending', count(*) FILTER (WHERE state IN ('RESERVATION_PENDING','CANCEL_PENDING')),
    'direct', (SELECT count(*) FROM order_inventory_reservation_workflow WHERE idempotency_key LIKE 'pb-direct-%'),
    'directReserved', (SELECT count(*) FROM order_inventory_reservation_workflow
        WHERE idempotency_key LIKE 'pb-direct-%' AND workflow_state='RESERVED'),
    'directDuplicates', (SELECT count(*)-count(DISTINCT order_id) FROM order_inventory_reservation_workflow
        WHERE idempotency_key LIKE 'pb-direct-%'),
    'evidence', coalesce(json_agg(json_build_object('key', k, 'state', state,
        'commitMs', extract(epoch FROM committed)*1000, 'observationMs', floor(extract(epoch FROM observed_at)*1000))
        ORDER BY k), '[]'::json)
) FROM co
"""

POOL_PATTERN = re.compile(
    r'^(atlas_budget_pool_(?:active|pending|connections|max)|hikaricp_connections_timeout_total|'
    r'atlas_order_inventory_recovery_oldest_due_age_seconds|jvm_gc_pause_seconds_(?:count|sum))'
    r'(?:\{([^}]*)\})?\s+([^ ]+)')
ALLOWED = {"primary", "reservation-status-read", "search-read", "catalog-query", "reservation-status"}


def read_metrics(text):
    values = {}
    for line in text.splitlines():
        match = POOL_PATTERN.match(line)
        if not match:
            continue
        name, raw_tags, value = match.groups()
        tags = dict(re.findall(r'([a-z_]+)="([^"]*)"', raw_tags or ''))
        try:
            number = float(value)
        except ValueError:
            continue
        if not math.isfinite(number):
            continue
        if name.startswith("jvm_"):
            values[name] = values.get(name, 0.0) + number
        elif name.startswith("atlas_order_") and tags.get("stage") == "reservation":
            values["recoveryAge"] = number
        else:
            role = tags.get("role", tags.get("pool"))
            if role in ALLOWED:
                role = {"reservation-status-read": "reservation-status", "search-read": "catalog-query"}.get(role, role)
                key = "timeouts" if name.startswith("hikari") else name.removeprefix("atlas_budget_pool_")
                values[f"{role}:{key}"] = number
    return values


def read_pooler(stack):
    rows = csv.DictReader(stack.pooler("SHOW POOLS;").splitlines())
    actual = [row for row in rows if row.get("database") == "atlas"]
    if not actual:
        raise ValueError("pooler returned no app rows")
    clients = list(csv.DictReader(stack.pooler("SHOW CLIENTS;").splitlines()))
    if any("application_name" not in row for row in clients):
        raise ValueError("missing pooler node attribution")
    return {
        "waiting": sum(int(row["cl_waiting"]) for row in actual),
        "maxwait": max(float(row["maxwait"]) + float(row["maxwait_us"]) / 1e6 for row in actual),
        "active": sum(int(row["sv_active"]) for row in actual),
        "retiring": sum(row.get("application_name") == "old1" for row in clients),
    }


def db_metrics(stack, service):
    result = json.loads(stack.sql(service, SESSIONS))
    stat = stack.container_exec(service, "cat", "/sys/fs/cgroup/cpu.stat")
    usage = dict(line.split() for line in stat.splitlines())
    result["cpuUsec"] = int(usage["usage_usec"])
    result["throttledUsec"] = int(usage["throttled_usec"])
    if service == "db":
        result["progress"] = json.loads(stack.sql(service, PROGRESS))
    return result


def format_prometheus(record, rows):
    # 선택 textfile consumer용. 사전 계산과 현재 연결을 한 시계열로 합치지 않는다.
    output = []
    phase = record["phase"]
    for row in rows:
        if row["phase"] == phase and row["demand"] is not None and row["limit"] is not None:
            labels = f'phase="{phase}",role="{row["target"]}",limitKind="{row["kind"]}",decision="{row["decision"]}"'
            output.extend([f'atlas_budget_plan_{key}{{{labels}}} {row[key]}' for key in ("demand", "limit")])
    for target, values in record["db"].items():
        output.append(f'atlas_budget_sessions{{role="{target}"}} {values["sessions"]}')
        if "progress" in values:
            output.append(f'atlas_budget_first_reserved {values["progress"]["first"]}')
    for pooler, values in record.get("pooler", {}).items():
        for key in ("waiting", "maxwait", "active"):
            output.append(f'atlas_budget_pooler_{key}{{role="{pooler}"}} {values[key]}')
    for role in ("primary", "catalog-query", "reservation-status"):
        for key in ("pending", "active", "timeouts"):
            field = f"{role}:{key}"
            if record["nodes"] and all(field in node for node in record["nodes"].values()):
                total = sum(node[field] for node in record["nodes"].values())
                output.append(f'atlas_budget_observed_{key}{{role="{role}"}} {total}')
    return "\n".join(output) + "\n"


class Observer(threading.Thread):
    def __init__(self, stack, report, path):
        super().__init__(daemon=True)
        self.stack, self.report, self.path = stack, report, Path(path)
        self.state = ("stable", ("old1", "old2"))
        self.done = threading.Event()
        self.error = None

    def run(self):
        try:
            self.collect()
        except Exception as exc:
            self.error = type(exc).__name__

    def collect(self):
        with concurrent.futures.ThreadPoolExecutor(10) as workers, (self.path / "observations.jsonl").open("x") as log:
            while not self.done.is_set():
                start = time.monotonic()
                phase, nodes = self.state
                readings = {"at": int(time.time() * 1000), "phase": phase, "db": {}, "nodes": {}, "missing": []}
                tasks = {}
                for service in self.stack.databases:
                    tasks[("db", service)] = workers.submit(db_metrics, self.stack, service)
                for node in nodes:
                    tasks[("nodes", node)] = workers.submit(self.stack.metrics, node)
                if self.stack.topology == "pooled":
                    tasks[("pooler", "txn")] = workers.submit(read_pooler, self.stack)
                for (kind, name), future in tasks.items():
                    try:
                        readings.setdefault(kind, {})[name] = future.result()
                    except Exception as exc:
                        readings["missing"].append([kind, name, type(exc).__name__])
                log.write(json.dumps(readings, allow_nan=False) + "\n")
                log.flush()
                temporary = self.path / "metrics.tmp"
                temporary.write_text(format_prometheus(readings, self.report["rows"]))
                temporary.replace(self.path / "metrics.prom")
                self.done.wait(max(0.0, 1.0 - (time.monotonic() - start)))

    def finish(self):
        self.done.set()
        self.join(timeout=45)
        if self.is_alive() or self.error:
            raise RuntimeError("observation incomplete")
