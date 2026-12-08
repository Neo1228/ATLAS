# EXP-163: Redis Sentinel app e2e failover

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `100/s`, VU `max 500`, S/P `S3/P2`

- 트래픽·용량 가정: [2026-12 실험 트래픽·용량 가정](traffic-assumptions-2026-12.md)

- 상태: 측정 완료, 단일 호스트
- 날짜: 2026-12-08
- 관련: [ADR-0144](../02-decisions/adr/ADR-0144-redis-sentinel-admission-gate.md), [#1132](https://github.com/Neo1228/ATLAS/issues/1132)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S3/P2 |
| rate | 100/s |
| VU/thread | max 500 |
| duration | 60s |
| dataset | app 1; Redis 3+2 |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | app 1; n=1 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- 이전 Redis primary를 정지했을 때 Sentinel이 replica를 승격하고, admission gate가 fail-closed/fail-open으로 동작하는가
- 장애 창이 끝난 뒤 gate가 새 primary에서 admitted를 재개하는가

## 조건

- app 1대, order PostgreSQL 1대, location 1대
- Redis primary 1대, replica 1대, Sentinel 3대, quorum 2
- `GATE=redis-sentinel`, app `MasterReplica` 연결
- `STOCK=1000000`, `SKUS=1`, `RATES=100`
- fail-closed: `DURATION=60s`, `REDIS_STOP_PRIMARY_AFTER=10`
- fail-open: `DURATION=60s`, `REDIS_STOP_PRIMARY_AFTER=10`, `FAIL_OPEN=true`
- k6 1 generator, max VUs 500
- 실행: measure-lock 단독, `load-tests/run-hot-sku-coordinator.sh`

## 결과

| 조건 | 요청 | admitted | fail_closed | fail_open | 202 | 503 | dropped |
|---|---:|---:|---:|---:|---:|---:|---:|
| fail-closed | 6,001 | 5,558 | 443 | 0 | 5,558 | 443 | 0 |
| fail-open | 6,000 | 5,558 | 0 | 442 | 6,000 | 0 | 0 |

fail-open 사유: `breaker_open` 400, `error` 21, `half_open` 20, `timeout` 1

### fail-closed 시계열

- failover 전 admitted 증가
- old primary 정지 뒤 fail_closed 411~443, 503 발생
- 6초 뒤 admitted 재개, 최종 5,557~5,558
- 새 primary에서 gate 연결 재개

Grafana:

![fail-closed gate outcomes](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1134/grafana-exp162-failclosed.png)

### fail-open 시계열

- failover 중 fail_open 442, fail_closed 0
- 모든 요청 202, workflow RESERVED 6,000
- `breaker_open` 400, `error` 21, `half_open` 20, `timeout` 1
- fail-open: gate만 우회, location 조건부 UPDATE가 초과 예약을 방어

Grafana:

![fail-open gate outcomes](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1134/grafana-exp162-failopen.png)

## 해석

- fail-closed: Redis 장애를 503으로 노출하고, 복구 뒤 정상화
- fail-open: 가용성을 유지하고, gate 판정 실패를 fail_open counter로 분리
- 두 조건 모두 재고 invariant 유지
- `MasterReplica` 연결은 old primary 정지 뒤 새 primary에서 재개

## 한계

- app 1대, 단일 호스트, n=1 arm. 다중 app, AZ, network partition 미측정
- failover는 old primary 정지로 유도했고, Sentinel quorum 손실·cluster는 범위 밖
- fail-open: 정본 재고 정확성 보장 0건, location 조건부 UPDATE가 최종 방어선
- GUI: Grafana 12.1.1, Prometheus 3.5.0, 2초 scrape
- closed PNG sha256 `cd9f01f50d3321728b6f2920881800a0acce1019ded0b3250cd4b4ab277cc7c6`
- open PNG sha256 `c295b5080098c03c3be61fc65e79a369640571c89657c92edda2ca1b3fed949f`

## 재현

```sh
GATE=redis-sentinel REDIS_STOP_PRIMARY_AFTER=10 \
RATES=100 DURATION=60s STOCK=1000000 \
OBSERVABILITY=1 KEEP_STACK=1 \
OUT="$PWD/.local/redis-sentinel/closed" \
bash load-tests/run-hot-sku-coordinator.sh

ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_FAIL_OPEN=true \
GATE=redis-sentinel REDIS_STOP_PRIMARY_AFTER=10 \
RATES=100 DURATION=60s STOCK=1000000 \
OBSERVABILITY=1 KEEP_STACK=1 \
OUT="$PWD/.local/redis-sentinel/open" \
bash load-tests/run-hot-sku-coordinator.sh
```

## 결론

- fail-closed: 443건 503, 장애 창 뒤 admitted 재개
- fail-open: 442건 fail_open, 503 0, 전 요청 202
- app의 Sentinel 연결이 새 primary를 따라감
