# ADR-0209: 환불 결제 결과 적용 process manager

- 상태: 채택
- 날짜: 2026-12-17
- 관련: [#1362](https://github.com/Neo1228/ATLAS/issues/1362), [ADR-0206](ADR-0206-eda-transition-program-and-boundaries.md), [ADR-0207](ADR-0207-order-payment-result-process-manager.md), [ADR-0208](ADR-0208-checkout-payment-result-process-manager.md), [ADR-0180](ADR-0180-external-io-transaction-boundary.md)
- 관련 결정: [D-296](../../00-governance/decision-log.md)

## 문제

- `OrderRefundServiceImpl.finalizeRefund` 한 transaction 안의 환불 상태 갱신, 재고 복원, 원격 재입고 staging, 정산 환불 기록, 환불 요약 갱신, payment owner 적용
- 재고와 정산은 owning 모듈의 local write이며, 정산 실패 시 환불 전체 rollback 대신 재시도 가능한 중간 상태 유지
- Lease 상실이나 crash 뒤 같은 환불 단계를 다시 실행해도 재고 복원과 정산 원장이 중복 0건

## 결정

1. `refund_payment_process` table 추가
   - key `refund_id`, `payment_operation_id`, 목표 `outcome(COMPLETED, FAILED)`, required·completed 비트마스크, lease, attempts, next_attempt_at, last_error_code
   - outcome은 고정하고 required 단계는 합집합으로 늘리기만 함. claim은 `next_attempt_at <= now`인 PENDING만 잡음
2. 단계는 `INVENTORY`, `SETTLEMENT`, `FINALIZE`, `RELEASE`, `OWNER_APPLIED`로 분리
   - `INVENTORY`는 주문 잠금 아래 로컬 재고 복원 또는 원격 재입고 staging을 실행
   - 로컬 재고 복원은 `inventory_restoration_effect` idempotency key로 같은 환불·SKU 재실행 효과를 1회로 제한
   - 원격 재입고 staging은 기존 `order_inventory_restock` 키 중복 무시 계약 사용
   - `SETTLEMENT`는 `(refundId)` 멱등 계약인 정산 환불 기록 호출
   - `FINALIZE`는 완료 환불 합계를 절대값으로 재계산해 요약을 갱신하고 환불 상태를 기록
   - `RELEASE`는 FAILED 결과의 정산 환불 예약 해제
   - `OWNER_APPLIED`는 payment refund owner 적용 표시
3. `OrderRefundServiceImpl.finalizeRefund`는 payment 결과와 terminal 상태만 local transaction에서 확정하고 process 예약 뒤 transaction 밖에서 실행
   - `atlas.refund.payment-process.enabled` 기본 `true`, `false`는 기존 단일 transaction 경로 rollback 스위치
   - scheduler가 due PENDING을 재개하고 pending, resumed, poll 지표 노출
   - PayPal 환불 webhook의 `reconcilePayPalRefund`는 payment webhook transaction commit 뒤 별도 transaction에서 실행
   - 최대 시도 초과 시 FAILED 정지

## 조건과 한계

| 조건 | 동작 |
|---|---|
| 환불 완료 | INVENTORY, SETTLEMENT, FINALIZE, OWNER_APPLIED 후 DONE |
| 정산 단계 예외 | 이전 완료 단계 유지, PENDING과 lease 해제, backoff 재시도 |
| 환불 실패 결과 | RELEASE로 정산 예약 해제 후 OWNER_APPLIED, DONE |
| 비재시도 provider 환불 실패 | FAILED 결과로 process 예약, RELEASE 단계에서 정산 예약 해제 |
| lease 상실 | 기존 worker 완료 표시 거부 |
| 최대 시도 초과 | FAILED 정지, 운영 확인 대상 |
| flag false | 기존 단일 transaction 경로 사용 |

- 환불 요청 생성, 금액 계산, 재고 가용성 판정은 owning order와 inventory 경로 유지
- 환불 process는 동기 환불 API 응답 뒤 후속 단계를 같은 호출에서 한 번 실행하되 실패 시 scheduler가 재개
- refund command outbox, Kafka consumer, 물리 DB 분리 전환은 후속 P2·P3 작업
- `inventory_restoration_effect`와 `refund_payment_process` 행 정리는 retention 결정 뒤 별도 작업으로 남김

## 대안

| 대안 | 기각 이유 |
|---|---|
| 기존 단일 transaction 유지 | 정산 실패가 재고·환불 상태를 모두 rollback하고 owner 호출까지 묶는 구조 |
| 재고 복원을 제거 | 원격 재입고 staging과 로컬 claimed 복원 불변식 충돌 |
| 매번 재고 복원 후 실패 시 보상 복원 | provider 없이 재고만 다시 빼는 조작이 복잡하고 중복 위험 증가 |
| process 없이 outbox만 추가 | 재시도, lease, 단계 상태 없이는 중복과 부분 진행 추적 불가 |

## 검증

- `OrderRefundLifecycleIntegrationTest`: 환불 완료, 멱등 재호출, 정산 실패 뒤 PENDING과 재개 시 원장 중복 0·재고 복원 1회, 환불 요약 절대값 갱신
- `PayPalWebhookServiceTest`: 환불 webhook 반영이 payment webhook transaction과 owner lock 밖에서 실행되는지 검증
- `OrderRefundServiceImplTest`: 비재시도 provider 환불 실패가 process FAILED 예약과 process 실행으로 위임되는지 검증
- 기존 환불 회귀: ConcurrentRefundMoneyInvariant, OrderReturnWindow, ReturnRecommendation, RemoteReservationCheckout
- schema 계약: BaselineSchema, EnumCheckConstraintContract, ModuleBoundary, ModularDataOwnership
- `./gradlew clean check`와 PR CI 결과는 PR 본문에 기록
