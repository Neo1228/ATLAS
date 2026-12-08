# ADR-0160: 용량 산식과 saga·서비스 분리 경계

- 상태: Accepted
- 날짜: 2026-12-08
- 관련 결정: [ADR-0059](ADR-0059-independent-inventory-location-service.md), [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md), [ADR-0061](ADR-0061-return-restock-source-shipment.md), [ADR-0067](ADR-0067-event-log-kafka-relay.md), [ADR-0075](ADR-0075-keep-payment-in-process.md), [ADR-0158](ADR-0158-location-scoped-seller-cancellation.md)
- 관련 실험: [EXP-131](../../03-experiments/EXP-131-hot-sku-order-coordinator-ceiling-baseline.md), [EXP-155](../../03-experiments/EXP-155-kafka-pause20-before-after.md), [EXP-159](../../03-experiments/EXP-159-two-replica-global-load-shedding.md), [EXP-161](../../03-experiments/EXP-161-catalog-search-redis-cache.md)
- 추적: [Issue #1172](https://github.com/Neo1228/ATLAS/issues/1172)

## 문제

- 실험마다 offered rate, dataset, pool, p95는 있지만 흐름 전체의 용량 산식이 한곳에 기록
- "서버를 분리하면 좋다"는 판단에 데이터 소유권, transaction 경계, 실패 격리, 운영 비용 비교가 누락
- checkout, location reservation, payment, order, settlement가 어떤 saga 단계와 보상으로 이어지는지 코드와 문서가 분산
- 새 부하 조건을 설계할 때 같은 수치를 다시 계산하거나, 근거 없는 인스턴스 수를 고르는 일이 반복

## 결정

1. 모든 용량 문서는 `offered`, `service time`, `concurrency`, `pool`, `Redis ops`, `Kafka bytes`를 같은 기호로 사용
2. 측정값과 가정값을 표에서 분리; 측정값은 EXP/ADR 링크와 조건을 함께 기록
3. saga 경계는 "로컬 transaction", "provider call", "보상", "복구 worker" 네 칸으로 고정
4. 서비스 분리는 아래 네 조건 중 둘 이상이 성립할 때만 후보로 올림
   - 데이터 소유권이 다르고 transaction 공유가 필요 0건
   - 장애 격리로 보호할 상위 흐름 격리
   - 배포 주기나 자원 프로필 상이
   - 분리 뒤에도 보상과 멱등 계약을 기존 모듈이 소유
5. 조건을 만족하지 않으면 modular monolith 안의 모듈 경계 유지가 기본
6. 이 ADR은 결제 서비스 분리를 승인하지 않으며 ADR-0075의 in-process 결정을 유지; 분리 조건과 측정 항목만 기록

## 기호와 산식

| 기호 | 의미 | 단위 |
|---|---|---|
| `λ` | offered request rate | req/s |
| `W` | 요청 service time | s |
| `L` | 동시 처리 수 | requests |
| `h` | cache hit ratio | 0..1 |
| `P` | DB pool 크기 | connections |
| `B` | app instance 수 | count |
| `R` | Redis operation rate | ops/s |
| `K` | Kafka event rate | events/s |
| `S` | safety factor | 1.2..1.5 |

### Little's law

```text
L = λ × W
```

- `W`는 p50이 아니라 SLO 대상 p95 또는 p99를 사용; 평균으로 pool을 잡으면 tail에서 대기
- `λ`는 완료 rate가 아니라 offered rate; drop이 있는 실험은 완료 rate와 offered를 분리
- cache hit과 miss의 `W`가 다르면 가중 평균을 사용

```text
L = λ × (h × W_hit + (1 - h) × W_miss)
```

### DB pool

```text
DB QPS = λ × (1 - h) + λ × h × read_through_miss
P = ceil(L_db × S)
```

- read-through cache는 hit에서 DB 0건, miss에서 1건 이상
- 다중 statement transaction은 `DB QPS`가 아니라 `connection holding time`으로 계산
- `P`는 Hikari `maximumPoolSize`이고, PostgreSQL `max_connections`와 replica 수를 넘지 0건
- pool 대기 p95가 SLO를 넘으면 `P`를 늘리기 전에 `W`와 lock wait를 먼저 검토

### 캐시

```text
DB QPS_hit  = λ × (1 - h)
Redis QPS   = λ × (get + version) + miss × (set + lock)
hit_ratio   = 1 - unique_keys / offered
```

- `unique_keys`는 TTL 창과 query 분포로 정
- single-flight가 없으면 만료 직후 miss가 동시에 DB로 간; `miss burst = active_instances × expiry_wave`
- TTL은 `staleness 상한`이고, version invalidation은 `write 직후 정확성` 둘은 대체 관계가 미해당

### Kafka

```text
K = λ × fanout
bytes/s = K × avg_event_bytes
partitions >= ceil(bytes/s / target_bytes_per_partition)
```

- `fanout`은 event 종류별 consumer 수
- partition 수는 consumer 수보다 작으면 병렬성이 제한
- relay lag는 `produced_at`과 `sent_at` 차이로 검토; DB row 수만으로 판단0건

### 인스턴스 수

```text
B = ceil(peak_λ / measured_λ_per_instance × S)
```

- `measured_λ_per_instance`는 같은 dataset, 같은 SLO, 같은 cache 상태에서 측정한 값
- CPU, p99, error, drop 중 하나라도 SLO를 넘으면 그 값은 capacity가 미해당
- 앱 인스턴스를 늘려도 단일 row lock, 단일 SKU, 단일 Redis key가 병목이면 `B` 증가 효과는 0건

## 흐름별 기준값

| 흐름 | 기준값 | 조건 | 출처 |
|---|---:|---|---|
| 단일 재고 row 주문 | 772.7/s | offered 1,000/s, p95 2.7s, drop 4,548 | EXP-131 |
| catalog search cache off | 9.9/s | 100k product, 30 rps offered, p95 11.0s | EXP-161 |
| catalog search cache on | 30.0/s | 100k product, hit 84.1%, p95 16.3ms | EXP-161 |
| 2-replica global critical budget | 9,832 admitted | global limit 4, 15s, shed 3,203 | EXP-159 |
| Kafka pause20 | 2,000 DB event / 2,000 distinct / lost 0 | pause 20s, first-delivery 위반 0 | EXP-155 |
| PayPal capture 중복 | 196 → 100 | 2 JVM, 100 checkout, 중복 96 → 0 | EXP-132 |
| 결제 환율 외부 호출 | p50 0.00ms (cache hit) | 60s TTL, single-flight | ADR-0051, EXP-041 |

## 적용 예: catalog search

- offered 30 rps, cache hit 84.1%, miss p95 11.0s, hit p95 16.3ms
- `L = 30 × (0.841 × 0.0163 + 0.159 × 11.0) = 52.9`
- 24 VU로는 `L`을 담지 못 실제 cache-off drop 587건과 일치
- cache-on은 `L = 30 × 0.0163 = 0.49`; 같은 24 VU에서 drop 0건
- DB QPS는 `30 × 0.159 = 4.77/s`; cache off의 30/s와 비교해 약 6.3배 감소
- Redis QPS는 `30 × 2 + miss × 2` 수준 이 workload에서 Redis hop은 p95 16.3ms 안에 진입
- 결론: cache는 `W_miss`를 줄이는 장치가 미해당; `λ` 중 miss 비율을 줄이는 장치; cold miss와 TTL 만료 burst는 single-flight/negative cache로 별도로 분리

## 적용 예: hot SKU

- offered 1,000/s, 단일 row capacity 772.7/s
- `L = 1,000 × 2.7 = 2,700`이지만 실제 완료는 772.7/s; drop이 queue를 대신
- 앱 instance를 늘려도 단일 row UPDATE lock이 남으면 capacity는 772.7/s 근처
- 다음 lever는 row 분할, admission gate, 주문 단위 batch; instance 증설은 첫 번째 lever가 미해당
- global gate는 `limit × instance`가 아니라 공유 budget `limit=4`는 초당 4건이 아니라 동시 4건

## Saga 경계

```mermaid
flowchart LR
  Checkout[checkout local tx] --> Reserve[location reservation workflow]
  Reserve -->|CLAIMED| Pay[PayPal authorize/capture]
  Pay -->|captured| Order[order + ledger]
  Pay -->|REJECTED| Comp[void authorization]
  Reserve -->|FAILED| Comp
  Order --> Refund[refund/return]
  Refund --> Restock[location restock]
  Restock -->|NEEDS_REVIEW| Operator[operator review]
```

| 단계 | 로컬 transaction | 외부/provider | 보상 | 복구 |
|---|---|---|---|---|
| checkout 생성 | checkout, cart snapshot, admission | 0건 | checkout CANCEL_PENDING | finalizer |
| location reserve | workflow, command, lease | inventory-location HTTP | release command | worker retry, lease 만료 |
| claim | workflow state, location claim | inventory-location HTTP | claim REJECTED → refund/void | claim compensation |
| payment authorize | payment attempt, order state | PayPal | void authorization | UNKNOWN reconcile |
| capture | payment, order, ledger, settlement | PayPal | refund | provider reconcile, checkpoint |
| order/shipment | order item, shipment | carrier 0건 | cancel/refund | seller workflow |
| refund/restock | refund row, restock intent | inventory-location HTTP | restock retry | recovery worker, NEEDS_REVIEW |
| settlement payout | payout batch, ledger | PayPal payouts | reverse journal | operator review |

### 공통 계약

- provider call은 DB transaction 밖
- 확정 응답만 주문/재고/ledger에 반영 UNKNOWN은 기존 attempt를 재확인
- 각 단계는 idempotency key를 소유 같은 key의 다른 facts는 CONFLICT
- lease 소유자는 만료 전에만 상태를 사용; fencing token이 없으면 늦은 worker의 write를 신뢰0건
- 보상 실패는 `NEEDS_REVIEW`로 끝내고 자동 수량 추정을 0건
- `domain_audit_event`와 outbox는 상태 변경과 같은 transaction에 기록

## 서비스 분리 판단

| 후보 | 현재 | 데이터 소유 | transaction 공유 | 장애 격리 | 판단 |
|---|---|---|---|---|---|
| inventory-location | 분리 runtime | location 재고 | 0건, command/보상 | location 장애가 주문 전체를 영향 0건 | 유지 |
| payment | in-process | payment attempt, ledger | checkout/order와 강한 결합 | provider 지연이 앱 thread를 점유 | ADR-0075 유지, 조건 충족 시 재검토 |
| catalog cache | shared Redis adapter | catalog read model | 0건 | Redis 장애는 miss fallback | 서비스 분리 0건 |
| settlement payout | in-process batch | ledger, payout | ledger와 강한 결합 | batch 실패가 결제를 차단 0건 | 모듈 유지, worker 분리 후보 |
| event relay | opt-in process/module | outbox | outbox row 공유 | Kafka 장애를 격리 | 현재 opt-in 유지 |

### payment 분리 조건

- provider p95가 앱 thread pool의 30% 이상을 점유하고, 다른 API p95가 같은 시간에 악화
- 결제 배포 주기가 order/catalog와 독립적으로 필요 조건
- provider 장애가 checkout 외 API에 영향을 주지 않아야
- 분리 후에도 payment attempt, order, ledger의 원자성과 UNKNOWN 복구를 유지할 transaction 설계가 존재 여부
- 위 조건 중 둘 이상이 측정으로 확인되기 전에는 in-process 유지

## 결과

- 새 실험은 위 산식으로 offered, `L`, pool, Redis/Kafka 부하를 먼저 계산
- 서버 분리 제안은 데이터 소유권, transaction, 실패 격리, 운영 비용 표를 먼저 기록
- saga 변경은 위 표의 로컬 transaction, provider call, 보상, 복구 칸을 모두 기록
- 측정하지 않은 값은 `미측정`으로 기록; 빈칸을 가정으로 채우지 0건

## 한계

- 기준값은 로컬 단일 host 실험 운영 SLO 보장이 미해당
- PayPal sandbox 응답 분포와 실제 provider 분포는 상이
- Kafka 처리량은 event 크기, compression, broker disk에 따라 상이
- PostgreSQL row lock capacity는 dataset, index, vacuum 상태에 따라 상이
- 이 ADR은 결제 서비스 분리를 승인0건
