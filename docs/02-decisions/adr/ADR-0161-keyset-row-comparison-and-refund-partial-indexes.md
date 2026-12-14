# ADR-0161: keyset 튜플 비교와 환불 부분 인덱스

- 상태: Accepted
- 날짜: 2026-12-09
- 관련 결정: [ADR-0101](ADR-0101-queue-poll-partial-indexes-and-keep-queue-layout.md), [ADR-0113](ADR-0113-buyer-checkout-hold-limits.md)
- 추적: [Issue #1218](https://github.com/Neo1228/ATLAS/issues/1218), [EXP-178](../../03-experiments/EXP-178-hot-table-query-plans-at-scale.md)

## 문제

| 질의 | 3M 주문 규모 읽기 | 원인 |
|---|---:|---|
| 판매자 주문 다음 쪽(중간 cursor) | 26,763 buffer | `OR` 풀어쓰기는 index 조건이 되지 못해 cursor 깊이만큼 읽고 filter로 버림 |
| claim 보상 대기 목록 | 440,410 buffer | checkout마다 환불 표 Seq Scan(`LIKE` 패턴이 행마다 다름) |
| 환불 대사 후보 sweep(limit 500) | 4,832 buffer | 대기 상태 인덱스 부재 |
| claim 게이지 `FAILED` count | 2,658 buffer | 접두사 조건을 받는 인덱스 부재 |

## 결정

- 주문·반품 keyset 다음 쪽 조건을 `(created_at, order_id) < (:c, :o)` 튜플 비교로 바꾼. 인덱스가 두 열 모두 DESC인 경우에만 적용
- claim 보상 목록은 `purchase_order(checkout_id)`로 주문을 좁힌 뒤 환불 조회. 스키마 변경 0건
- V39 부분 인덱스 2개: `payment_refund_operation_pending_idx`, `order_refund_request_claim_rejected_idx`
- 롤백은 `scripts/db/rollback/V39__undo_refund_sweep_partial_indexes.sql`. 이전 코드는 인덱스를 몰라도 결과가 같

## 대안과 trade-off

| 대안 | 판단 |
|---|---|
| 범위 조건 `created_at <= :c AND (...)` | 읽는 양은 튜플 비교와 같고 문장이 복잡해 기각 |
| 환불 key 접두사 컬럼화 | 스키마, backfill, 쓰기 경로 변경이 필요해 기각 |
| `payment_attempt` 부분 인덱스로 drift scan 가속 | 3M에서 39% 감소지만 큰 쓰기 표에 인덱스 추가, 기본 비활성 5분 scan이라 기각 |
| 리뷰 gate, buyer hold, 감사 존재, queue 위치 인덱스 추가 | 읽는 양이 대상 한 명의 행 수에만 비례, 변경 0건 |

## 결과

- 3M 규모에서 Q1 10, Q2 목록 750, Q3 306, 게이지 3–10 buffer
- 쓰기 비용은 부분 인덱스라 조건에 맞는 행만 담고(3M에서 32 kB, 80 kB), 관측 가능한 차이를 분리 실패(EXP-178 한계)
- 재검토 조건: drift scan 1회가 30초를 넘거나 scanner를 기본 활성으로 바꿀 때, 한 구매자 주문 10,000건 초과 시 Q5, 운영자 감사 이벤트 100,000건 초과 시 Q7
