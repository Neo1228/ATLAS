# ADR-0133: 우리 환불과 provider 발 환불·역전의 공유 잠금

- 상태: Accepted
- 날짜: 2026-12-07
- 관련:
  - [#1053](https://github.com/Neo1228/ATLAS/issues/1053)
  - [ADR-0030](ADR-0030-paypal-currency-boundary.md)
  - [ADR-0111](ADR-0111-provider-originated-adjustments.md)
  - [ADR-0116](ADR-0116-provider-refund-and-reversal-reconciliation.md)

## 배경

우리 환불(`PaymentRefundWorkflow`)은 attempt 단위 advisory lock을 잡고 `refundedTotalsForAttempt`를 읽어 capture 잔액을 검사한다. Provider가 시작한 환불·역전(`ProviderAdjustmentRecorder`)은 `payment_attempt` 행 잠금을 잡고 같은 누계를 읽는다.

두 경로가 서로 다른 잠금을 쓰면 동시에 실행될 때 둘 다 잔액 0을 읽고 각자 capture 전액을 환불·차감할 수 있다. 판매자 payable이 음수가 될 수 있는 정합성 결함이다.

## 결정

**`payment_attempt` 행 잠금을 두 경로의 공통 직렬화 지점으로 쓴다.**

1. `PaymentRefundWorkflow.reserveRefundOperation`은 refund operation을 읽기 전에 `findWithLockByAttemptId`로 attempt 행을 잠근다.
2. Provider 발 환불·역전은 기존처럼 `findWithLockByProviderCaptureId`로 같은 attempt 행을 잠근다.
3. 잠금 순서는 `payment_attempt → seller payout`으로 유지한다. Provider 경로는 seller를 잠그지 않으므로 순환 대기가 생기지 않는다.
4. 환불 누계와 capture 잔액 검사는 잠금 안에서 수행한다. 잠금 밖에서 읽은 attempt 값으로 상한을 판단하지 않는다.

## 결과

- 우리 환불과 provider 발 환불·역전이 같은 capture에서 동시에 실행되면 한쪽이 먼저 잔액을 소비하고, 다른 쪽은 줄어든 잔액을 본다.
- 기존 advisory lock은 같은 JVM·같은 attempt의 조기 직렬화로 남겨 둔다. 정합성의 정본은 행 잠금이다.
- 잠금 대기 시간이 늘 수 있지만, 환불은 이미 provider 호출 전에 짧은 DB transaction만 연다.

## 검증

- `ConcurrentRefundGuardTest.refundWaitsForThePaymentAttemptRowLockUsedByProviderAdjustments`
- 기존 `ConcurrentRefundGuardTest.concurrentRefundsWithDifferentKeysCannotExceedTheCapturedAmount`
- `ProviderOriginatedMoneyEventIntegrationTest.ourRefundDashboardRefundAndReversalShareOneRemainingCapture`

## 환불 원장 source

`payment_refund_operation`의 settlement journal source는 `refund_operation_id`가 아니라 `order_refund_request.refund_id`다. `PayPalReportMatchRepository`는 `order_refund_request.payment_refund_operation_id`로 연결해 `refund_id`를 읽고, 연결이 없는 과거·합성 행만 `refund_operation_id`로 fallback한다.
