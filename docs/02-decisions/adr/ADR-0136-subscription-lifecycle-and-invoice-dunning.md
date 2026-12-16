# ADR-0136: subscription billing와 dunning

- 상태: Accepted(1단계)
- 날짜: 2026-12-07
- 관련:
  - 후속 제안: [ADR-0205 구독 변경과 청구 결과의 처리 순서](ADR-0205-subscription-state-race.md)
  - [ADR-0083](ADR-0083-admission-operational-values-and-lock-failure.md)
  - [ADR-0130](ADR-0130-checkout-claim-rejection-compensation-and-finalizer-fencing.md)
  - [Issue #1074](https://github.com/Neo1228/ATLAS/issues/1074)

## 배경

- 반복 구매 상품의 plan, 구독 상태, billing 주기, 실패 재시도 부재
- 현재 PayPal provider의 merchant-initiated capture와 vault 미지원
- 자동 결제 우선 구현의 위험: provider 계약과 dunning의 미검증 결합

## 결정

**1단계는 plan, subscription lifecycle, invoice 생성, dunning 상태까지 구현하고 auto-charge는 후속으로 분리한다.**

1. `atlas-order` 모듈의 subscription 하위 도메인
   - `subscription_plan`, `subscription`, `subscription_invoice`
   - seller plan API, buyer subscribe/pause/resume/skip/cancel API
2. billing
   - ACTIVE 구독의 `next_billing_at`이 지나면 기간 invoice 생성
   - `(subscription_id, period_start)` unique로 반복 worker 멱등
   - invoice 생성 뒤 다음 기간으로 전진
3. skip
   - 다음 한 주기를 건너뛰고 기간, `next_billing_at`만 전진, invoice 생성 0건
4. dunning
   - open invoice 실패 기록: attempt 1회, 다음 시도 +1일
   - 3회 실패: invoice `FAILED`, subscription `PAST_DUE`
   - 성공: invoice `PAID`, subscription `ACTIVE`, failed count 0
5. provider 경계
   - auto-charge provider, payment method vault, webhook은 이번 단계 제외
   - billing worker는 invoice만 생성하고 provider 호출 0건
6. 금액
   - 구독 시점 plan 단가, 주기를 snapshot, plan 변경의 기존 구독 소급 미적용

## 결과

- 반복 구매 상품의 plan과 구독 상태를 먼저 검증 대상
- auto-charge 없이 invoice, dunning, pause/skip/cancel의 불변식을 테스트
- 결제 연동 시 invoice 상태와 provider 결제 시도를 연결할 경계가 생김
- 자동 결제 완료 주장 금지

## 검증

- `SubscriptionIntegrationTest`: plan → subscribe → due invoice 멱등
- 3회 실패 시 invoice `FAILED`, subscription `PAST_DUE`
- pause/resume/skip/cancel과 다음 billing window
- `./gradlew check`

## 남은 범위

- PayPal subscription/vault provider와 webhook
- invoice → payment attempt 연결
- dunning backoff 정책의 운영 임계값
- plan 변경, proration, trial
