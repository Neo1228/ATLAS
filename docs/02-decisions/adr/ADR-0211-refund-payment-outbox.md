# ADR-0211: 환불 provider 실행 outbox

- 상태: 채택
- 날짜: 2026-12-17
- 관련: [#1362](https://github.com/Neo1228/ATLAS/issues/1362), [ADR-0206](ADR-0206-eda-transition-program-and-boundaries.md), [ADR-0209](ADR-0209-refund-payment-result-process-manager.md), [EDA 이벤트 계약 목록](../eda-event-contracts.md)
- 관련 결정: [D-299](../../00-governance/decision-log.md)

## 문제

- 환불 요청이 주문 transaction 뒤 같은 요청 경로에서 PayPal refund 실행과 결과 적용까지 동기 호출
- provider 호출 중 클라이언트 연결 종료나 프로세스 종료 시 실행 상태가 요청 transaction 밖에 잔존. 재시도는 사용자 재요청이나 복구 job에 의존
- 제공자 호출을 Kafka로 분리만 하고 outbox를 두지 않으면 DB 상태와 발행 사이에 event 유실 구간이 생김

## 결정

1. `refund_payment_outbox` table을 주문 경계의 outbox로 추가
   - key는 `refund_id`, 결제 operation과 주문, checkout, 금액, 결제 멱등 키를 저장
   - status는 `PENDING`, `PUBLISHED`, `DONE`, lease, attempts, next_attempt_at, last_error_code로 재시도와 전달 상태를 관리
   - 환불 요청 transaction에서 outbox 행을 기록하고 요청 경로는 `PENDING` 응답을 반환
2. `RefundPaymentEventRelayScheduler`가 due PENDING 행을 lease로 claim해 Kafka topic으로 내보내고 전송 뒤 `PUBLISHED`로 표시
   - 전송 실패는 lease 반납과 지수 backoff, lease 상실은 fencing으로 완료 표시 거부
   - 중복 전달은 consumer inbox와 payment idempotency key로 흡수
3. `RefundPaymentEventConsumer`가 `atlas.refund.events` topic을 구독해 `RefundPaymentEventService`를 실행
   - `RefundPaymentEventService`는 `payments.refundOrder` 또는 `payments.refundCheckout` 실행 뒤 `OrderRefundService.reconcilePayPalRefund`로 주문 환불과 process manager를 반영하고 outbox를 `DONE`으로 표시
   - inbox claim, 완료, offset commit 순서를 유지하고 실패 시 inbox lease를 반납
   - eventId는 `refundId:paymentOperationId`로 고정, schemaVersion은 v1
4. `atlas.refund.outbox.enabled` 기본 `false`, relay와 consumer는 각각 별도 flag로 옵트인
   - 기존 동기 환불 경로는 flag false에서 유지
   - relay·consumer 활성화 시 Kafka event 계약 시험과 장애 회차에서 승격 여부를 판단

## 조건과 한계

| 조건 | 동작 |
|---|---|
| flag false | 기존 동기 환불 실행 경로 유지 |
| flag true + relay·consumer 활성화 | 요청은 outbox 기록과 PENDING 응답, relay가 Kafka event 발행, consumer가 provider 실행과 결과 반영 |
| provider 결과 PENDING·UNKNOWN | 결과 상태를 기록하고 payment recovery job이 같은 provider request id로 재개 |
| relay 전송 실패 | outbox PENDING 유지, lease 반납과 backoff 재시도 |
| consumer 처리 실패 | inbox lease 반납, Kafka backoff 재시도와 DLQ 보존 |
| 준비 단계 | 환불 요청의 payment operation 준비와 settlement 예약은 아직 요청 transaction에 잔존 |

- outbox event는 환불 provider 실행 분리 단계
- payment operation 준비 호출과 settlement 예약의 교차 모듈 transaction 제거는 [ADR-0213](ADR-0213-refund-preparation-transaction-split.md)의 옵트인 경로로 분리하며, 기본 경로 제거는 후속 P2 작업
- 환불 결과 이벤트의 별도 payment topic 발행과 Kafka consumer 계약은 이 단계 범위 밖

## 검증

- `RefundPaymentOutboxIntegrationTest`: 요청 transaction의 outbox 기록, relay 발행과 PUBLISHED 전환, event service refund 실행과 DONE 전환, 중복 event service 호출 멱등과 원장·재고 중복 0, relay 실패 defer와 재시도 검증
- 기존 `OrderRefundLifecycleIntegrationTest`와 기존 환불 회귀는 PR CI에서 검증
