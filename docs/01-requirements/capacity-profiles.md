# 용량 프로필과 트래픽 가정

- 목적: 부하 시나리오를 만들 때 쓰는 offered, 사용자 행동, dataset, SLO를 같은 기준으로 고정
- 적용: 로컬 탐색 실험과 운영 전 검증; 운영 SLO 보장 문서 아님
- 산식: [ADR-0160](../02-decisions/adr/ADR-0160-capacity-model-and-saga-boundaries.md)
- 계산기: `load-tests/capacity-model.py`

## 프로필

| 프로필 | 목적 | offered | dataset | SLO | 상태 |
|---|---|---:|---|---|---|
| `P1` | 단일 기능 smoke | 10 rps | 1k product | error < 1% | 기준 |
| `P2` | read path 탐색 | 30 rps | 100k product | p95 < 300ms, drop < 1% | EXP-161 |
| `P3` | read path cache off | 30 rps | 100k product | p95 < 300ms, drop < 1% | EXP-161 |
| `H1` | hot SKU 단일 row | 1,000/s | 1 SKU, 1k stock | p95 < 300ms, drop < 1% | EXP-131 |
| `H2` | hot SKU 재고 분산 | 2,000/s | SKU 1개(재고 1,000)와 SKU 10개(각 100) | 완료 ≥ 1,900/s, dropped ≤ 1%, p95 ≤ 300ms, p99 ≤ 1s | EXP-156 |
| `G1` | 2 replica global gate | 12 critical VU | 2 app, 1 Redis | critical shed 0 | EXP-159 |
| `K1` | Kafka pause | 100 event/s | 20s pause | lost 0, first-delivery 위반 0 | EXP-155 |
| `F1` | 장애 주입 | 10 rps | 1 app, dependency fault | 불변식 위반 0 | EXP-070 |
| `S1` | settlement batch | batch size 1,000 | 100 seller | ledger drift 0 | ADR-0135 |

- `offered`는 완료 rate와 다름. drop이 있는 실험은 완료와 offered를 분리
- `SLO`는 실험 판정 기준이며 운영 계약과 별개
- `dataset`은 seed script와 row count를 함께 기록. row count가 없으면 capacity 비교 불가

## 사용자 행동 가정

### P2/P3 read path

| 단계 | 비율 | 요청 |
|---|---:|---|
| 목록 진입 | 100% | `GET /api/products?limit=10` |
| 다음 page | 60% | cursor 목록 |
| 가격 필터 | 30% | `minPriceWon`, `maxPriceWon` |
| 관련도 검색 | 40% | `GET /api/products/search?q=...` |
| 상품 상세 | 35% | `GET /api/products/{id}` |

- `offered`는 이 5단계의 합이 아니라 사용자 도착 rate. 요청 rate는 단계 비율의 합으로 계산
- P2는 검색 query 8개 고정. 실제 long tail은 별도 dataset 대상
- P3는 cache adapter를 만들지 않은 arm. P2와 같은 시각 창, 같은 dataset, 같은 VU 사용

```text
request_rate = offered × Σ(step_ratio)
```

- 예: offered 30, step 합 2.65면 HTTP request rate는 79.5/s. k6 `http_reqs`와 비교해 검증

### H1/H2 hot SKU

| 단계 | 비율 | 요청 |
|---|---:|---|
| 주문 제출 | 100% | `POST /api/internal/order-inventory/reservations` |
| stock seed | setup 1회 | 관리 API |
| teardown | 1회 | stock 복원 |

- 사용자 행동이 아니라 재고 row 경쟁 실험. read 단계 혼합 0건
- offered는 예약 요청 rate. 재고 수량과 성공 조건을 함께 기록
- `H2`는 총 재고 1,000을 SKU 10개로 나눠 재고 행 경합이 줄어드는지 검토. 같은 주문에 여러 SKU를 넣는 multi-row lock 조건은 측정 0건

### G1 global gate

| 단계 | 값 |
|---|---|
| critical VU | 12 |
| low VU | 1 |
| global limit | 4 |
| window | 15s |

- critical VU는 사용자 rate가 아니라 동시 요청 수
- global limit은 두 app 합계 동시 4건. `limit × app`으로 해석 금지
- critical shed 0이 판정 기준. rejected total은 arm마다 다름

## dataset 기준

| dataset | row | 생성 | 사용 |
|---|---:|---|---|
| `D1` | 1k product | `seed-catalog-read.sql` 10 seller x 100 | smoke |
| `D2` | 100k product | 200 seller x 500 | EXP-161 |
| `D3` | 200k SKU | 2 SKU per product | EXP-161 |
| `D4` | 1 SKU, 1k stock | hot SKU seed | EXP-131 |
| `D5` | 4 SKU, 1k stock each | hot SKU seed | EXP-156 |

- product row와 SKU row를 따로 집계. product 수만 적으면 검색 비용 재현 불가
- index, `ANALYZE`, cache TTL을 dataset과 함께 기록
- row count는 seed 뒤 `SELECT count(*)` 결과만 사용

## SLO와 판정

| 신호 | 수집 | 판정 |
|---|---|---|
| `http_req_failed` | k6 | < 1% |
| `dropped_iterations` | k6 | offered 대비 < 1% |
| p95 | k6 / Prometheus | 프로필 SLO 이하 |
| p99 | k6 / Prometheus | 참고. SLO가 있으면 함께 판정 |
| Hikari pending | Prometheus | 0에 가까움, 지속 대기 0 |
| pool active | Prometheus | max 미만, 장기 포화 0 |
| Redis error | Prometheus | 0, fail-open 사유 기록 |
| Kafka lost | relay check | 0 |
| 불변식 위반 | 통합 검사 | 0 |

- p95만 통과하고 dropped가 크면 capacity 인정 불가. 완료량을 함께 검토
- error 0이어도 p99가 SLO를 10배 넘으면 운영 후보 제외
- cache 실험은 hit ratio와 miss p95를 함께 기록

## 산식 예

```text
L = offered × p95_s
DB QPS = offered × (1 - hit_ratio)
pool = ceil(DB QPS × db_hold_s × safety)
Redis ops/s = offered × (1 + hit_ops × h + miss_ops × (1 - h))
```

- `p95_s`는 같은 arm의 값만 사용. cache off p95의 cache on pool 계산 사용 금지
- `db_hold_s`는 DB가 connection을 쥔 시간. HTTP p95로 대체 금지
- `safety`는 기본 1.3. 근거가 다른 값이면 문서에 기록
- `Redis ops`는 version read를 모든 요청에 포함. 실제 구현과 다르면 조정

## 측정 체크리스트

- [ ] offered, duration, VU, executor 기록
- [ ] dataset row count와 seed 명령 기록
- [ ] cache TTL, hit ratio, miss p95 기록
- [ ] pool max, active, pending 기록
- [ ] Redis ops/error, Kafka lag/lost 기록
- [ ] drop, error, p95, p99 기록
- [ ] GUI 캡처 경로와 sha256 기록
- [ ] 한계와 측정하지 않은 항목 기록

## seller write 시나리오

| 단계 | 비율 | 요청 |
|---|---:|---|
| 상품 생성 | 20% | `POST /api/sellers/{sellerId}/products` |
| SKU 등록 | 20% | `POST /api/sellers/{sellerId}/products/{productId}/skus` |
| 가격 변경 | 30% | `PUT /api/sellers/{sellerId}/products/{productId}/skus/{skuId}/price` |
| 재고 조정 | 20% | inventory location command |
| 주문 상태 조회 | 10% | seller order read |

- seller write는 read path와 dataset이 다름. catalog cache hit의 capacity 근거 사용 금지
- write는 catalog version bump를 생성. cache hit ratio가 하락하는 조건을 함께 기록
- 같은 seller의 동시 write는 advisory lock 또는 row lock 범위를 기록

## payment 시나리오

| 단계 | 값 |
|---|---|
| checkout 생성 | 10/s |
| authorize | checkout의 100% |
| capture | authorize 성공의 95% |
| UNKNOWN | 별도 fault arm |

- provider latency는 p95와 timeout을 함께 기록
- capture는 DB transaction 밖. pool hold time에서 provider latency 제외
- UNKNOWN은 성공/실패로 추정 금지. 기존 attempt 재확인 rate를 따로 집계
- 2 JVM 중복 capture는 EXP-132의 196 → 100 조건을 사용

## settlement 시나리오

| 단계 | 값 |
|---|---|
| capture event | payment capture와 동일 |
| ledger posting | capture당 1건 |
| payout batch | 일 1회, seller 1,000 |
| reconciliation | 실패·drift만 재처리 |

- settlement는 online read path와 SLO가 다름. p95 결제 SLO와 batch 완료 시간을 분리
- payout provider call은 transaction 밖. batch 실패가 capture를 막는 경우 0건
- drift finding은 자동 자금 이동 0건, 운영자 검토 경로를 사용

## 측정 범위 밖

- 운영 peak traffic
- 실제 query long tail
- multi-AZ network latency
- PayPal production latency distribution
- Kafka partition byte 상한
- PostgreSQL vacuum·bloat가 row lock capacity에 주는 영향

## 결과

- 새 실험은 프로필 ID를 먼저 선택
- 프로필과 다른 dataset/SLO를 쓰면 새 ID를 생성
- 같은 ID로 조건을 바꾸면 이전 결과와 비교 금지

## 실패 시나리오

| 실패 | 영향 | 측정 신호 | 판정 |
|---|---|---|---|
| Redis cache down | miss 증가, DB QPS 상승 | cache error, DB p95 | fallback 성공, error rate |
| PostgreSQL pool 고갈 | 요청 대기, 503 | Hikari pending, active | pending 0 근접 |
| 단일 row lock | SKU 처리량 고정 | p95, drop | instance 증설 효과 0 |
| Kafka relay 중단 | event lag 증가 | outbox age, lag | lost 0 |
| provider timeout | 결제 p95 상승 | UNKNOWN, attempt | 중복 capture 0 |
| location 서비스 down | workflow PENDING | retry, lease | 보상 가능 |
| settlement drift | payout 보류 | finding | 자동 지급 0 |

- 각 실패는 정상 capacity와 별도 arm으로 측정
- 실패 arm의 p95를 정상 arm capacity로 사용 금지
- fallback이 성공해도 p95가 SLO를 넘으면 capacity 판정은 실패
- 복구 시간과 backlog 소진 시간을 함께 기록
- 보상 실패는 `NEEDS_REVIEW`로 끝내고 수량 추정 금지

## 계산 예

```sh
python3 load-tests/capacity-model.py \
  --offered 30 --p95-ms 11013.9 --hit-ratio 0.841 --json
```

| 출력 | 값 | 해석 |
|---|---:|---|
| `little_concurrency` | 330.417 | 24 VU 상한 초과 |
| `miss_rps` | 4.77 | cache miss DB read |
| `db_qps` | 4.77 | cache off 30/s 대비 6.3배 감소 |
| `redis_ops_per_s` | 99.54 | version + hit/miss 경로 |
| `required_pool` | null | DB hold time 미입력 |

- `required_pool`을 채우려면 miss의 DB connection hold time을 따로 측정
- `required_instances`를 채우려면 같은 dataset에서 instance당 측정 처리량 입력
- `required_partitions`를 채우려면 event bytes와 partition 목표 입력
- 출력값의 운영 SLO 사용 금지. 실험 조건과 함께 참조
- 정정: 이전 표의 `little_concurrency` 330.401, `redis_ops_per_s` 97.55는 계산기 출력(330.417, 99.54)과 달라 계산기 출력으로 교체

- 입력과 출력의 단위 혼용 금지: rate는 초, service time은 초, byte는 byte
- 계산기 출력은 JSON이므로 experiment artifact 저장 대상
