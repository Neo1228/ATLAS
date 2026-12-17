# ADR-0214: 환불 결과 event shadow 대사

- 상태: 채택
- 날짜: 2026-12-17
- 관련: [#1362](https://github.com/Neo1228/ATLAS/issues/1362), [ADR-0212](ADR-0212-payment-refund-result-outbox.md), [ADR-0213](ADR-0213-refund-preparation-transaction-split.md), [도메인별 처리 순서와 조회 최신성](../domain-ordering-and-freshness.md)
- 관련 결정: [D-302](../../00-governance/decision-log.md)

## 문제

- 환불 결과 event delivery가 옵트인 경로로 열려도 relay, consumer 정지와 누락을 기존 원장 대사 scanner의 감지 범위 밖
- 결과 outbox가 DONE이어도 주문 환불 상태나 금액이 다를 수 있고, 자동 반영을 끄는 전환 구간에서 drift를 조기에 찾을 수단 부재

## 결정

1. 기존 `ReconciliationFindingService`에 환불 결과 outbox drift 검사 두 개를 추가
   - `REFUND_RESULT_EVENT_NOT_DELIVERED`: 결과 outbox가 `PENDING` 또는 `PUBLISHED` 상태로 `atlas.reconciliation.refund-result.stale-after`를 넘긴 refundOperationId
   - `REFUND_RESULT_OUTBOX_ORDER_MISMATCH`: 결과 outbox `DONE` 행의 operationId, amountWon, resultStatus와 주문 환불의 payment 상태, 금액 불일치 또는 주문 환불 부재
2. payment와 order의 읽기 전용 대사 계약에 조회 메서드를 추가
   - payment는 `deliveredRefundResultDeliveries`와 `staleRefundResultOutboxIds`
   - order는 `paymentRefundFactsByOperationIds`
3. 결과는 기존 `reconciliation_finding`에 `OPEN`으로 upsert, 자금 이동과 provider 호출 미수행
4. stale 기준 기본값은 `PT5M`, `atlas.reconciliation.refund-result.stale-after`로 조정

## 조건과 한계

| 조건 | 동작 |
|---|---|
| 결과 outbox flag false | 결과 outbox 행 0건으로 drift 0건 |
| 결과 outbox relay 또는 consumer 지연 | stale 기준 초과 시 `REFUND_RESULT_EVENT_NOT_DELIVERED` 기록 |
| 결과 outbox DONE과 주문 환불 불일치 | `REFUND_RESULT_OUTBOX_ORDER_MISMATCH` 기록 |
| scanner flag false | 검사와 finding 기록 0건 |
| 조치 | 운영자가 reconciliation finding 절차로 원인 확인과 재처리 판단 |

- scanner는 관측과 기록만 하고 자동 재전송과 환불 재실행 미수행
- 기존 동기 reconcile 호출 경로 제거와 event 전용 cutover는 후속 P2·P4 작업

## 검증

- `ReconciliationFindingServiceTest`: stale, 상태 불일치, 금액 불일치, 주문 부재 drift 수집 검증
- `RefundPaymentOutboxIntegrationTest`: 실제 DB에서 `deliveredRefundResultDeliveries`와 `paymentRefundFactsByOperationIds` 조회 일치 검증
