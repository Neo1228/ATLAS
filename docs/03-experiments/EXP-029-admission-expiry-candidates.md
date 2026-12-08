# EXP-029: admission expiry keyset index

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

**상태:** PostgreSQL 18.6 local synthetic query 측정 ,  운영 SLA 아님

## 목적과 범위

- Admission expiry worker: due ticket rows에서 seller-SKU 판독
- pair별 bulk expiry/promotion 실행
- Candidate query: `(expires_at, ticket_id)` keyset으로 page 연결
- 비교 대상: 기존 timestamp-only expiry index
- V1 baseline composite index (구 V41)의 first/cursor candidate page access path
- 측정 범위 제외: Java service loop, counter lock, bulk update
- promotion 및 concurrent workers

## 환경·데이터·workload

- PostgreSQL 18.6 disposable container, single session, image defaults
- `admission_ticket` 1,000,000 rows
  - due 500,000 (`WAITING`), future expiry 500,000
- Seller 100명 × SKU 10,000 조합; due/future ticket 분포 균등
- Candidate page: `status IN ('WAITING','CHECKOUT_ACTIVE')`, `expires_at <= CURRENT_TIMESTAMP`, `ORDER BY expires_at,ticket_id`, `LIMIT 200`
- Cursor page는 첫 page의 마지막 `(expires_at,ticket_id)` 이후 tuple comparison을 사용

## 결과

| Candidate page | V1 timestamp-only index | V1 baseline `(expires_at,ticket_id)` index (구 V41) |
|---|---:|---:|
| First page, 200 rows | 176.840 ms ,  Parallel Index Scan + Incremental Sort | 2.369 ms ,  ordered Index Scan |
| Cursor page, 200 rows | 188.910 ms ,  Parallel Index Scan + Incremental Sort | 2.585 ms ,  ordered Index Scan |

- V1 baseline index (구 V41): **39 MB**, 1,000,000 active rows(부분 index의 future-expiry rows 포함)
- 기존 V1 expiry index 대체, 추가 index 아님
- Candidate query: bounded page용 seller/SKU를 heap에서 선택, column 포함보다 index 축소

## Interpretation and limits

- 기존 index는 `expires_at`만 정렬, 동일 expiry row는 `ticket_id` 기준 `Incremental Sort` 사용
- cursor 조건으로 page마다 넓은 due range scan/sort 실행
- composite keyset index: filter/cursor column 동시 정렬, 200 rows 이후 PostgreSQL 중지
- tick 사이 cursor 진행 보장, busy pair 포함
- service: window마다 seller-SKU 기준 candidate row 중복 제거
- process-local cursor: 마지막 소비 ticket으로 전진
- restart 시 cursor 초기화, 멱등 처리라 처음부터 안전 시작
- 결과: local warm-cache SQL timing, single session, synthetic distribution
- 설계상 제외: index write amplification, high-concurrency lock wait
- 설계상 제외: production skew 및 HTTP latency

## Reproduction

`docs/03-experiments/EXP-029-admission-expiry-candidates.sql` builds the synthetic table, applies the V1 baseline index (구 V41), and runs first/cursor `EXPLAIN (ANALYZE, BUFFERS)` queries

## 검증 상태

- 측정: 100만 행 synthetic, first와 cursor page 각 200행, V1 176.840/188.910 ms 대 V1 baseline 2.369/2.585 ms
- 계산: V1 baseline index (구 V41) 39 MB, 100만 active rows, due 500,000과 future 500,000
- 가정: seller 100 × SKU 10,000 균등 분포, single session warm cache
- 설계상 제외: Java service loop, counter lock, bulk update, promotion, concurrent workers, write amplification, production skew, HTTP latency
