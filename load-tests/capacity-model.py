#!/usr/bin/env python3
"""ATLAS 용량 산식 계산기.

이 스크립트는 측정기가 아니다. 이미 측정한 offered, p95, hit ratio를 받아
Little's law, DB QPS, pool, Redis ops, Kafka bytes를 계산한다. 입력하지 않은
값은 추정하지 않고 null로 남긴다.

예:
  python3 load-tests/capacity-model.py \
    --offered 30 --p95-ms 11013.9 --hit-ratio 0.841 \
    --db-latency-ms 16.3 --app-instances 2 --json
"""

from __future__ import annotations

import argparse
import json
import math
import sys
from dataclasses import asdict, dataclass
from typing import Optional


@dataclass(frozen=True)
class CapacityInput:
    offered_rps: float
    p95_ms: float
    hit_ratio: Optional[float] = None
    db_latency_ms: Optional[float] = None
    redis_ops_per_hit: float = 2.0
    redis_ops_per_miss: float = 4.0
    db_pool_max: Optional[int] = None
    safety_factor: float = 1.3
    app_instances: Optional[int] = None
    measured_rps_per_instance: Optional[float] = None
    event_fanout: Optional[int] = None
    event_bytes: Optional[float] = None
    target_bytes_per_partition: Optional[float] = None


@dataclass(frozen=True)
class CapacityResult:
    offered_rps: float
    p95_s: float
    hit_ratio: Optional[float]
    little_concurrency: float
    miss_rps: Optional[float]
    db_qps: Optional[float]
    required_pool: Optional[int]
    redis_ops_per_s: Optional[float]
    required_instances: Optional[int]
    kafka_events_per_s: Optional[float]
    kafka_bytes_per_s: Optional[float]
    required_partitions: Optional[int]


def little_concurrency(offered_rps: float, p95_ms: float) -> float:
    """L = lambda * W. W uses p95 seconds, not mean."""
    return offered_rps * (p95_ms / 1000.0)


def cache_db_qps(offered_rps: float, hit_ratio: float) -> float:
    """Cache hit does no DB read; every miss does one or more."""
    return offered_rps * (1.0 - hit_ratio)


def required_pool(db_qps: float, db_latency_ms: float, safety: float) -> int:
    """Connections occupied by DB work: QPS * hold time, with safety."""
    if db_latency_ms <= 0:
        raise ValueError("db_latency_ms must be positive")
    return max(1, math.ceil(db_qps * (db_latency_ms / 1000.0) * safety))


def redis_ops(offered_rps: float, hit_ratio: float, per_hit: float, per_miss: float) -> float:
    """Version read is charged to every request; miss adds get/set/lock."""
    return offered_rps * (1.0 + hit_ratio * per_hit + (1.0 - hit_ratio) * per_miss)


def required_instances(offered_rps: float, measured_rps_per_instance: float, safety: float) -> int:
    if measured_rps_per_instance <= 0:
        raise ValueError("measured_rps_per_instance must be positive")
    return max(1, math.ceil((offered_rps / measured_rps_per_instance) * safety))


def kafka_partitions(events_per_s: float, event_bytes: float, target_bytes_per_partition: float) -> int:
    if event_bytes <= 0 or target_bytes_per_partition <= 0:
        raise ValueError("event_bytes and target_bytes_per_partition must be positive")
    return max(1, math.ceil((events_per_s * event_bytes) / target_bytes_per_partition))


def compute(value: CapacityInput) -> CapacityResult:
    if value.offered_rps < 0:
        raise ValueError("offered_rps must be non-negative")
    if value.p95_ms <= 0:
        raise ValueError("p95_ms must be positive")
    if value.hit_ratio is not None and not 0.0 <= value.hit_ratio <= 1.0:
        raise ValueError("hit_ratio must be between 0 and 1")
    if value.safety_factor < 1.0:
        raise ValueError("safety_factor must be at least 1.0")

    db_qps = None
    required_pool_size = None
    redis = None
    if value.hit_ratio is not None:
        db_qps = cache_db_qps(value.offered_rps, value.hit_ratio)
        redis = redis_ops(value.offered_rps, value.hit_ratio,
                          value.redis_ops_per_hit, value.redis_ops_per_miss)
        if value.db_latency_ms is not None:
            required_pool_size = required_pool(db_qps, value.db_latency_ms, value.safety_factor)

    instances = None
    if value.measured_rps_per_instance is not None:
        instances = required_instances(value.offered_rps, value.measured_rps_per_instance,
                                       value.safety_factor)

    events_per_s = None
    bytes_per_s = None
    partitions = None
    if value.event_fanout is not None:
        events_per_s = value.offered_rps * value.event_fanout
        if value.event_bytes is not None:
            bytes_per_s = events_per_s * value.event_bytes
            if value.target_bytes_per_partition is not None:
                partitions = kafka_partitions(events_per_s, value.event_bytes,
                                              value.target_bytes_per_partition)

    return CapacityResult(
        offered_rps=value.offered_rps,
        p95_s=value.p95_ms / 1000.0,
        hit_ratio=value.hit_ratio,
        little_concurrency=round(little_concurrency(value.offered_rps, value.p95_ms), 3),
        miss_rps=round(value.offered_rps * (1.0 - value.hit_ratio), 3)
        if value.hit_ratio is not None else None,
        db_qps=round(db_qps, 3) if db_qps is not None else None,
        required_pool=required_pool_size,
        redis_ops_per_s=round(redis, 3) if redis is not None else None,
        required_instances=instances,
        kafka_events_per_s=round(events_per_s, 3) if events_per_s is not None else None,
        kafka_bytes_per_s=round(bytes_per_s, 3) if bytes_per_s is not None else None,
        required_partitions=partitions,
    )


def parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description="ATLAS capacity formulas")
    p.add_argument("--offered", type=float, required=True, help="offered requests per second")
    p.add_argument("--p95-ms", type=float, required=True, help="p95 service time in milliseconds")
    p.add_argument("--hit-ratio", type=float, help="cache hit ratio 0..1")
    p.add_argument("--db-latency-ms", type=float, help="DB connection hold time for a miss")
    p.add_argument("--db-pool-max", type=int, help="observed Hikari maximumPoolSize")
    p.add_argument("--redis-ops-hit", type=float, default=2.0)
    p.add_argument("--redis-ops-miss", type=float, default=4.0)
    p.add_argument("--safety-factor", type=float, default=1.3)
    p.add_argument("--app-instances", type=int)
    p.add_argument("--measured-rps-per-instance", type=float)
    p.add_argument("--event-fanout", type=float)
    p.add_argument("--event-bytes", type=float)
    p.add_argument("--target-bytes-per-partition", type=float)
    p.add_argument("--json", action="store_true")
    return p


def check_pool(result: CapacityResult, configured: Optional[int]) -> Optional[str]:
    if configured is None or result.required_pool is None:
        return None
    if configured < result.required_pool:
        return f"pool too small: configured={configured} required={result.required_pool}"
    return None


def main(argv: Optional[list[str]] = None) -> int:
    args = parser().parse_args(argv)
    value = CapacityInput(
        offered_rps=args.offered,
        p95_ms=args.p95_ms,
        hit_ratio=args.hit_ratio,
        db_latency_ms=args.db_latency_ms,
        redis_ops_per_hit=args.redis_ops_hit,
        redis_ops_per_miss=args.redis_ops_miss,
        db_pool_max=args.db_pool_max,
        safety_factor=args.safety_factor,
        app_instances=args.app_instances,
        measured_rps_per_instance=args.measured_rps_per_instance,
        event_fanout=args.event_fanout,
        event_bytes=args.event_bytes,
        target_bytes_per_partition=args.target_bytes_per_partition,
    )
    result = compute(value)
    warning = check_pool(result, args.db_pool_max)
    payload = asdict(result)
    if warning:
        payload["warning"] = warning
    if args.json:
        print(json.dumps(payload, ensure_ascii=False, indent=2))
    else:
        for key, item in payload.items():
            print(f"{key}: {item}")
    return 2 if warning else 0


if __name__ == "__main__":
    sys.exit(main())
