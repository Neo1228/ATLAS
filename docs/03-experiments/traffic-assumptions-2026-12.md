# 2026-12 실험 트래픽·용량 가정

- 목적: 2026-12-07~08 추가 실험의 offered, dataset, SLO, 공식, 신뢰도를 한 표에 고정
- 정본: [capacity-claim-register](../02-decisions/capacity-claim-register.md), [ADR-0160](../02-decisions/adr/ADR-0160-capacity-model-and-saga-boundaries.md), [EXP-162 capacity model](EXP-162-capacity-model-validation.md)
- 원칙: 측정값과 가정값을 분리; 측정하지 않은 값은 `미측정`으로 기록
- 원칙: 기존 실험 본문의 수치를 바꾸지 0건; 이 표는 해석과 공식을 추가

## 표기

| 기호 | 의미 | 단위 |
|---|---|---|
| `λ` | offered rate | req/s |
| `W` | p95 service time | s |
| `L` | Little's law 동시 처리 | requests |
| `h` | cache hit ratio | 0..1 |
| `S` | scenario | S0..S4 |
| `P` | profile | P0..P5 |

## 공식

```text
L = λ × W
completion = completed / offered
drop_ratio = dropped / (completed + dropped)
shed_ratio = shed / requests
availability = admitted / requests
DB QPS = λ × (1 - h)
pool = ceil(DB QPS × db_hold_s × safety)
CPU headroom = core_limit - max_cpu
```

- `offered`는 완료 rate가 미해당; drop과 shed가 있으면 분모를 명시
- p95와 p99는 같은 arm, 같은 창의 값
- `L`은 p95 기준; p50으로 pool을 잡지 0건
- `S0`/`P0`는 기능·장애 검증이며 용량 주장이 미해당

## 실험별 등록

| 문서 | S/P | offered / window | dataset | 완료/거절 | SLO/판정 | 공식 | 신뢰도 | 한계 |
|---|---|---|---|---|---|---|---|---|
| [EXP-134](EXP-134-kafka-consumer-crash-duplicate-effect.md) | S0/P0 | N=20 events, kill at 5 | Kafka 1 partition, PostgreSQL 1 | dedupe 20 unique, duplicate 0; nodedupe duplicate 5 | 중복 0 vs K=5 | `duplicate = effect rows - unique` | 측정, n=1 | 처리량 아님, offset commit 분리 |
| [EXP-155](EXP-155-kafka-pause20-before-after.md) | S2/P2 | 20 workflow/s × 50s × 3 runs | Kafka 1, order DB 1, app 2 | DB event 2,000, topic distinct 2,000, lost 0 | lost 0, first-delivery 위반 0 | `K = 20 × 50 = 1,000/run` | 측정, n=3 | 순차 block, host load 차이 |
| [EXP-156](EXP-156-hot-sku-multi-sku-gate.md) | S3/P2 | 2,000/s × 60s = 120,000 | SKU 10, stock 1,000 | completed 1,916.5/s, drop 4.2%, p95 495.4ms | 4 기준 중 3 미달 | `completion = 1,916.5×60/120,000` | 측정, n=1 | VU 3,000/6,000 민감도 |
| [EXP-157](EXP-157-hot-sku-multi-sku-jfr.md) | S3/P2 | 2,000/s × 60s = 120,000 | SKU 10, stock 1,000 | completed 1,718.4/s, drop 14.1%, p95 1,944.4ms | JFR 분포, 성능 판정 제외 | `CPU headroom = 300 - 320.2` | 측정, n=1 | JFR overhead, load1 10.84 |
| [EXP-158 auth observation](EXP-158-authn-authorization-observation-ab.md) | S3/P2 | 2,000/s × 60s = 120,000 | SKU 10, stock 1,000 | ON 1,943.8/s, OFF 1,941.3/s | 처리량 개선 0 | `diff = ON/OFF - 1` | 측정, clean 2쌍 | p95 첫 쌍 재현 실패 |
| [EXP-158 priority shedding](EXP-158-prioritized-load-shedding.md) | S3/P1 | critical 4 VU, low 20 VU, 10s | app 1, PG 1 | critical shed 0; low shed 8,711/11,927 | LOW만 shed, CRITICAL 유지 | `shed_ratio = 8,711/11,927 = 73.0%` | 측정, n=1 | 10s, host load 12.70 |
| [EXP-159 OpenAI smoke](EXP-159-openai-multi-provider-smoke.md) | S0/P0 | 2 calls | OpenAI, unreachable provider | 0.623s, 2.565s, failure 0 | 계약/failover 통과 | `failover latency = 2.565s` | 측정, n=2 | rate limit/장애 주입 0 |
| [EXP-159 global shedding](EXP-159-two-replica-global-load-shedding.md) | S3/P2 | critical 12 VU, low 1 VU, 15s | app 2, Redis 1, PG 1 | admitted 9,832, shed 3,203 | global limit 4 동시 | `shed_ratio = 3,203/13,035 = 24.6%` | 측정, n=1 | 15s, lease TTL 미검증 |
| [EXP-160 location cell](EXP-160-location-cell-isolation.md) | S2/P2 | 20 req/s × 20s | cell 2, PG 2 | A p95 4ms, status 500/500 | cell A 악화 0 | `offered = 20×20 = 400` | 측정, n=1/2 | circuit skip 미확정 |
| [EXP-161 catalog cache](EXP-161-catalog-search-redis-cache.md) | S1/P2 | 30/s × 30s = 900 | 200 seller × 500 product | off 296, on 901; p95 11,013.9/16.3ms | drop 0, p95 300ms | `DB QPS = 30×(1-0.841)=4.77` | 측정, n=1 | TTL 60s 실험 |
| [EXP-161 Kafka HA](EXP-161-kafka-ha-broker-failure.md) | S0/P0 | 1 producer event | Kafka 3 broker, RF 3 | acks=all 성공, ISR 18/18 복구 | broker 1대 손실 | `min ISR = 2` | 측정, n=1 | app·부하 client 0 |
| [EXP-162 Redis Sentinel](EXP-162-redis-sentinel-failover.md) | S0/P0 | failover 1회 | Redis 1+1, Sentinel 3 | master .3, ISR 정상 | failover 역할 전환 | `quorum = 2` | 측정, n=1 | app e2e 0 |
| [EXP-162 capacity model](EXP-162-capacity-model-validation.md) | S1/P2 | 30/s model | 기존 EXP | L 330.4/0.49 | 산식 검산 | `L = λ×W` | 재계산 | 새 부하 0 |
| [EXP-163 Redis app failover](EXP-163-redis-sentinel-app-failover.md) | S3/P2 | 100/s × 60s = 6,000 | app 1, Redis 3+2 | closed 5,558, open 6,000 | fail-closed 503, fail-open 유지 | `availability = 5,558/6,000 = 92.6%` | 측정, n=1 | app 1대, 6s 복구 |
| [EXP-164 JFR](EXP-164-hot-path-jfr-flamegraph.md) | S3/P2 | 300/s × 60s = 18,000 | app 1, PG 1, location 1 | completed 18,001, drop 0, p95 5.2ms | CPU profile | `offered = 300×60` | 측정, n=1 | 202 PENDING 8,434 |
| [EXP-165 cache single-flight](EXP-165-catalog-cache-singleflight.md) | S1/P2 | 30/s × 30s = 900 | 200 seller × 500 product | TTL2 743, TTL30 897; p95 7,384.2/16.4ms | TTL30 drop 1 | `completion = completed/900` | 측정, n=1 | loader 11s, lock TTL 2s |

## 표 해석

- EXP-156은 완료 기준만 통과했; `drop_ratio`와 p95/p99가 함께 미달
- EXP-157은 JFR 오버헤드 팔; 성능 판정에 쓰지 0건
- EXP-158 auth observation은 2쌍 clean에서 처리량 차이 0.2% 이하이며 p95 이득이 재현되지 않았
- EXP-159 global shed 24.6%는 global limit 4의 동시 처리 상한 결과; 초당 4건과 상이
- EXP-161 cache on/off는 같은 dataset, 같은 query 8개, 같은 30 rps
- EXP-163 fail-closed는 장애 창 443건을 503으로 노출하고 6초 뒤 재개했; fail-open은 6,000건을 모두 202로 통과시켰
- EXP-164 completed 18,001은 offered 18,000과 창 경계 1건 차
- 데이터가 없는 항목은 `미측정`으로 남겼; 표의 빈칸을 추정으로 채우지 0건

## 번호 중복

| 번호 | 파일 | 구분자 |
|---|---|---|
| EXP-158 | auth observation | `auth observation` |
| EXP-158 | prioritized load shedding | `priority shedding` |
| EXP-159 | OpenAI smoke | `OpenAI smoke` |
| EXP-159 | global shedding | `global shedding` |
| EXP-161 | catalog cache | `catalog cache` |
| EXP-161 | Kafka HA | `Kafka HA` |
| EXP-162 | Redis Sentinel | `Redis Sentinel` |
| EXP-162 | capacity model | `capacity model` |

- 파일명은 기존 링크 보존을 위해 바꾸지 0건
- 새 문서는 이 표의 구분자를 제목에 붙인
- 후속 정리에서 파일 rename과 링크 일괄 수정을 별도 PR로 분리

## 검증

- `python3 load-tests/capacity-model.py --offered 30 --p95-ms 11013.9 --hit-ratio 0.841 --json`로 `L`과 `DB QPS` 재계산
- 비율은 기존 EXP 표의 분자·분모로 재계산
- 새 부하 실행 0건
- 수치 변경 0건

## 한계

- 이 표는 기존 실험의 재해석; 새 운영 SLO가 미해당
- EXP-134/155/161 Kafka/162 Redis는 용량 실험이 미해당; `S0/P0` 표기는 기능·장애 검증을 뜻
- EXP-163 복구 6초는 n=1; failover 시간 분포가 미해당
- host load, dataset, image digest는 각 EXP 본문을 따른
