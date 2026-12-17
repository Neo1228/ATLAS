# ADR-0208: checkout 결제 process manager

- 상태: 채택
- 날짜: 2026-12-17
- 관련: [#1362](https://github.com/Neo1228/ATLAS/issues/1362), [ADR-0206](ADR-0206-eda-transition-program-and-boundaries.md), [ADR-0207](ADR-0207-order-payment-result-process-manager.md), [EDA 전환 배경과 기준선](../eda-transition-boundaries.md)
- 관련 결정: [D-295](../../00-governance/decision-log.md)

## 문제

- `CheckoutPaymentServiceImpl.applyPaymentResult` 한 transaction 안의 checkout, child order 잠금과 settlement 원장 기록
- 같은 transaction의 inventory claim과 release, coupon redeem과 release, fulfillment 초기화, payment owner 적용
- 로컬 checkout의 cross-module service 호출이 주문 transaction에 묶여 경계 결합과 lock 보유 시간을 만듦
- crash나 lease 만료 뒤 같은 결제 결과 재적용 시 단계 중복과 부분 상태 가능성

## 결정

1. `checkout_payment_process` table 추가
   - key `checkout_id`, `attempt_id`, 목표 `outcome`, `required_steps`, `completed_steps`, lease, attempts, next_attempt_at, last_error_code
   - 이미 예약된 process의 `outcome`은 바꾸지 않고 `attempt_id`는 NULL에서만 채우며 `required_steps`는 합집합으로 늘리기만 함
   - `claim`은 `next_attempt_at <= now`인 PENDING 행만 claim해 backoff와 defer 우회 차단
2. 단계는 `PROVIDER_VOID`, `SETTLEMENT`, `REMOTE_CLAIM`, `REMOTE_RELEASE`, `INVENTORY`, `COUPON`, `FINALIZE`, `OWNER_APPLIED`
   - `PROVIDER_VOID`는 취소, 만료 대상의 활성 authorization을 provider에서 해제하고 pending 결과는 `PROVIDER_VOID_PENDING` defer로 재시도
   - `PROVIDER_VOID` 실행 중 캡처가 이미 확정됐으면 완료 단계 0인 process를 `PAID`로 다시 계획
   - settlement는 `(checkoutId, attemptId)` 멱등 계약으로 checkout 원장을 기록
   - remote claim은 원격 workflow가 CLAIMED인지 확인하고 대기 중이면 process를 defer
   - remote release는 비캡처 종료 시 원격 workflow를 취소하고 해제 대기 중이면 process를 defer
   - inventory는 로컬 child order reservation만 claim 또는 release
   - coupon은 child order의 제한 쿠폰 redemption을 redeem 또는 release
   - finalize는 주문 local transaction으로 checkout, child order 상태와 fulfillment 갱신
   - owner 적용은 payment attempt 상태 확인으로 반복 실행 흡수
3. 적용 대상은 로컬 checkout 전체와 원격 예약 checkout의 capture·비캡처 terminal 결과
   - 로컬 예약 checkout의 구매자 취소와 provider 작업 없는 취소 마감도 checkout process manager의 CANCELLED 경로로 전환
   - 로컬 만료 checkout과 원격 예약 checkout 만료·비결제 취소는 EXPIRED 또는 CANCELLED outcome으로 REMOTE_RELEASE 포함 단계 실행
   - 만료 대상 checkout의 결제 결과는 checkout `cancellationTarget`이 EXPIRED이면 EXPIRED outcome으로 finalize
   - 원격 예약 checkout의 claim 대기는 REMOTE_CLAIM defer, 비캡처 취소·거절은 REMOTE_RELEASE 뒤 finalize
   - `atlas.checkout.payment-process.enabled` 기본 `true`, `false`는 기존 단일 transaction rollback 경로
   - terminal이 아닌 결제 상태는 checkout, child order local 상태만 갱신
4. `CheckoutPaymentProcessScheduler`가 due PENDING process를 재개
   - 최대 시도 초과 시 FAILED 정지와 pending, resumed, poll 지표 노출

## 조건과 한계

| 조건 | 동작 |
|---|---|
| 로컬 checkout 정상 결제 | settlement, inventory, coupon, finalize, owner 적용 후 DONE |
| 원격 예약 checkout capture | process manager 적용, claim 대기는 REMOTE_CLAIM defer |
| 원격 예약 checkout 비캡처 취소와 거절 | REMOTE_RELEASE로 원격 취소·해제, 대기 중이면 defer, 완료 뒤 terminal finalize |
| 로컬 예약 checkout 구매자 취소 | checkout, child order CANCEL_PENDING 뒤 INVENTORY, COUPON, FINALIZE 단계로 취소 |
| 로컬 만료 checkout | checkout, child order CANCEL_PENDING 뒤 EXPIRED outcome으로 취소, 만료 기록 |
| 만료 checkout submit | CANCEL_PENDING 전환 뒤 EXPIRED outcome process 실행, 기존 CONFLICT 응답 유지 |
| checkout submit 준비 | payment attempt 준비는 payment transaction, 주문·checkout 상태 갱신은 order transaction으로 분리 |
| 예약 workflow 실패, NEEDS_REVIEW, mapping 부재 | FAILED outcome process로 coupon 해제와 terminal finalize 실행 |
| 원격 만료·비결제 취소 | CANCEL_PENDING 뒤 REMOTE_RELEASE, INVENTORY, COUPON, FINALIZE 단계로 EXPIRED 또는 CANCELLED |
| 결제 시도가 있는 취소 | checkout, child order CANCEL_PENDING 뒤 PROVIDER_VOID, 필요 시 REMOTE_RELEASE, INVENTORY, COUPON, FINALIZE 실행 |
| provider void pending | `PROVIDER_VOID_PENDING` defer와 lease 반납, backoff 재시도 |
| provider void 실행 중 캡처 확정 | 완료 단계 0인 process를 `PAID`로 다시 계획 |
| 단계 예외 | PENDING과 lease 해제, backoff 재시도 |
| lease 상실 | 기존 작업자 완료 표시 거부 |
| 최대 시도 초과 | FAILED로 정지, 운영 확인 대상 |

- 로컬 checkout 전체와 원격 예약 checkout capture·비캡처 terminal 경로 전환
- refund command outbox와 Kafka consumer 전환은 후속 P2 작업
- 물리 DB·JVM 분리나 이벤트 버스 기본 경로 승격 의미 아님

## 대안

| 대안 | 기각 이유 |
|---|---|
| 기존 단일 transaction 유지 | P2 공유 transaction 제거 목표 충돌 |
| 원격 checkout까지 한 번에 전환 | remote workflow claim·compensation 계약과 함께 별도 검증 필요 |
| Kafka command를 먼저 기본 경로로 | 로컬 transaction 분리와 복구 상태 검증 전 broker 장애만 추가 |

## 검증

- `CheckoutPaymentProcessIntegrationTest`: capture 완료와 멱등 재호출, backoff 중 재진입 차단, 완료 표시 상실 가정 재실행의 원장 중복 0, 단계 실패 PENDING 복구, 취소 inventory 해제와 finalize 검증
- `RemoteReservationCheckoutIntegrationTest`: 원격 capture defer 복구, 비캡처 취소·만료 process의 원격 해제와 terminal finalize 검증
- `CheckoutCancelWithoutAttemptIntegrationTest`, `CheckoutPaymentProcessIntegrationTest`: 로컬 예약 취소, provider 작업 없는 취소 마감, 로컬 만료 EXPIRED process와 만료 checkout submit process 검증
- `BuyerFlowIntegrationTest`, `CheckoutBehaviorTest`: checkout submit의 payment attempt 준비와 주문·checkout 상태 갱신 transaction 분리 뒤 회귀 검증
- `RemoteReservationCheckoutIntegrationTest`, `LocationFaultConvergenceIntegrationTest`: 예약 workflow 실패, NEEDS_REVIEW, mapping 부재 checkout의 FAILED process 정리와 원격 해제 검증
- `CheckoutCancelProviderVoidIntegrationTest`: provider void pending defer와 재개, 캡처 확정 경쟁에서 PAID 재계획 검증
- 기존 checkout 회귀: BuyerFlow, SplitAllocation, SellerCoupon, RemoteReservation(claim 확정과 defer 복구 포함), CheckoutAmountOverflow, CheckoutBuyerHoldLimit, CheckoutCancelWithoutAttempt
- schema 계약: BaselineSchema, EnumCheckConstraintContract, ModuleBoundary, ModularDataOwnership
