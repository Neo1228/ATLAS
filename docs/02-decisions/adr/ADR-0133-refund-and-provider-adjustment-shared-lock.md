# ADR-0133: 환불과 provider 조정의 공유 잠금

- 상태: Accepted
- 날짜: 2026-12-07
- 관련:
  - [#1053](https://github.com/Neo1228/ATLAS/issues/1053)
  - [ADR-0030](ADR-0030-paypal-currency-boundary.md)
  - [ADR-0111](ADR-0111-provider-originated-adjustments.md)
  - [ADR-0116](ADR-0116-provider-refund-and-reversal-reconciliation.md)

## 배경

- 우리 환불(`PaymentRefundWorkflow`): attempt 단위 advisory lock, `refundedTotalsForAttempt` 기반 capture 잔액 검사
- Provider 발 환불·역전(`ProviderAdjustmentRecorder`): `payment_attempt` 행 잠금, 같은 누계 기반 잔액 검사
- 서로 다른 잠금의 동시 실행: 양쪽의 잔액 0 판독과 capture 전액 환불·차감 중복
- 결과: 판매자 payable 음수 가능성, 금전 정합성 결함

## 결정

**`payment_attempt` 행 잠금을 두 경로의 공통 직렬화 지점으로 사용한다.**

1. `PaymentRefundWorkflow.reserveRefundOperation`: refund operation 판독 전 `findWithLockByAttemptId`로 attempt 행 잠금
2. Provider 발 환불·역전: 기존 `findWithLockByProviderCaptureId`로 같은 attempt 행 잠금
3. 잠금 순서: `payment_attempt → seller payout`, provider 경로의 seller 미잠금으로 순환 대기 부재
4. 환불 누계·capture 잔액 검사: 잠금 안에서 수행, 잠금 밖 attempt 값의 상한 판단 금지

## 결과

- 같은 capture의 두 경로 동시 실행: 선행 경로의 잔액 소비 후 후행 경로의 감소 잔액 판독
- 기존 advisory lock: 같은 JVM·같은 attempt의 조기 직렬화로 유지, 정합성 정본은 행 잠금
- 잠금 대기 시간: 증가 가능, provider 호출 전 짧은 DB transaction 범위

## 검증

- `ConcurrentRefundGuardTest.refundWaitsForThePaymentAttemptRowLockUsedByProviderAdjustments`
- 기존 `ConcurrentRefundGuardTest.concurrentRefundsWithDifferentKeysCannotExceedTheCapturedAmount`
- `ProviderOriginatedMoneyEventIntegrationTest.ourRefundDashboardRefundAndReversalShareOneRemainingCapture`

## 환불 원장 source

`payment_refund_operation`의 settlement journal source: `refund_operation_id`가 아니라 `order_refund_request.refund_id`

- `PayPalReportMatchRepository`: `order_refund_request.payment_refund_operation_id` 연결로 `refund_id` 판독
- 연결 없는 과거·합성 행: `refund_operation_id` fallback
