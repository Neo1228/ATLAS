# ADR-0210: provider 조정과 주문 원장 반영 경계

- 상태: 채택
- 날짜: 2026-12-17
- 관련: [#1362](https://github.com/Neo1228/ATLAS/issues/1362), [ADR-0180](ADR-0180-external-io-transaction-boundary.md), [ADR-0206](ADR-0206-eda-transition-program-and-boundaries.md), [ADR-0209](ADR-0209-refund-payment-result-process-manager.md)
- 관련 결정: [D-297](../../00-governance/decision-log.md)

## 문제

- `PayPalWebhookService`와 `PayPalReconciliationScheduler`가 payment 조정 기록과 `OrderRefundService.applyProviderAdjustment`를 한 transaction에서 호출
- `applyProviderAdjustment` 안의 settlement 원장 기록과 payment 상태 적용이 payment transaction에 합쳐져 정산 실패가 webhook·pull 관측 commit까지 rollback
- 상품 원장 반영이 끝나지 않은 `POSTING` provider 조정을 재시도하는 경로 부재

## 결정

1. payment webhook과 pull 대조의 provider 사실 기록 transaction을 먼저 commit
   - `PayPalWebhookService`는 payment transaction과 owner lock 밖에서 `applyProviderAdjustment` 호출
   - `PayPalReconciliationScheduler`는 `pullPayments.applyDispute`·`applyRefund` 결과 transaction을 commit한 뒤 order 반영 호출
2. `PaymentRecoveryScheduler`가 `payment_provider_adjustment.status = 'POSTING'` 조정 id를 제한 목록으로 읽어 `applyProviderAdjustment` 재시도
   - 조정 반영 실패는 `provider_adjustment_apply` poll failure counter와 throttle warning으로 기록
   - 다음 poll에서 같은 POSTING 행을 다시 선택해 수렴
3. 주문 원장 반영은 `OrderRefundServiceImpl.applyProviderAdjustment`의 기존 idempotency 계약 유지
   - settlement 환불 예약과 기록은 `adjustmentId`, `refundId` 유일 키로 중복 흡수
   - payment 조정 상태는 `POSTING -> POSTED` 또는 `NEEDS_REVIEW`로만 전이

## 조건과 한계

| 조건 | 동작 |
|---|---|
| webhook 조정 기록 정상 | payment 조정 행 commit 뒤 order 원장 반영 |
| order 원장 반영 예외 | payment 조정은 POSTING 유지, recovery worker가 다음 poll에서 재시도 |
| pull 대조 조정 중복 | payment transaction이 duplicate로 끝나면 order 반영 0건, POSTING 행은 recovery가 수렴 |
| 다중 판매자·주문 소유 불명 | `applyProviderAdjustment`가 기존처럼 NEEDS_REVIEW로 전환 |
| 반영 실패 반복 | throttle warning과 poll failure metric 기록 |

- 조정 반영을 process manager 별도 table로 옮기는 전환은 후속 P2 후보
- provider 조정 상태 전이와 금액 계산 계약은 변경 0건

## 대안

| 대안 | 기각 이유 |
|---|---|
| 기존 단일 transaction 유지 | payment webhook·pull 관측과 order 원장 transaction 결합 |
| order 반영을 webhook 요청에서 제거 | POSTING 상태와 recovery worker가 함께 있어야 실패 시 수렴 가능 |
| 조정 process로 즉시 전환 | 테이블, lease, 단계 추가 비용 대비 현재 POSTING 상태와 idempotent 반영으로 충분 |

## 검증

- `PayPalWebhookServiceTest`: provider 조정 반영이 payment transaction과 owner lock 밖에서 실행되는지 검증
- `PaymentRecoverySchedulerTest`: POSTING provider 조정을 poll에서 반영하는지 검증
- `PayPalReconciliationSchedulerTest`: pull 대조 조정 경로 회귀 검증
- 전체 CI와 schema·ownership 시험은 PR 결과로 확인
