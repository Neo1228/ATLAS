# ADR-0212: 환불 결과 outbox와 Kafka event 전달

- 상태: 채택
- 날짜: 2026-12-17
- 관련: [#1362](https://github.com/Neo1228/ATLAS/issues/1362), [ADR-0206](ADR-0206-eda-transition-program-and-boundaries.md), [ADR-0209](ADR-0209-refund-payment-result-process-manager.md), [ADR-0211](ADR-0211-refund-payment-outbox.md), [EDA 이벤트 계약 목록](../eda-event-contracts.md)
- 관련 결정: [D-300](../../00-governance/decision-log.md)

## 문제

- 환불 요청과 provider 실행은 Kafka로 분리됐지만 payment의 terminal 환불 결과는 웹훅, sweep, 복구 job이 주문 서비스를 동기 호출해 전달
- payment 결과 기록과 주문 반영 사이에 호출자·스케줄러 장애가 끼면 결과 전달이 복구 job 재실행에 의존
- 결과 topic을 따로 두지 않으면 결제 도메인 사건을 구독하는 후속 소비자가 생길 때 payment DB를 다시 조회해야 함

## 결정

1. `payment_refund_result_outbox` table을 payment 경계의 outbox로 추가
   - `payment_refund_operation`이 `COMPLETED` 또는 `FAILED`로 종결되는 같은 transaction에서 결과 행을 기록
   - key는 `refund_operation_id`, 상태는 결과 status와 relay status, lease, attempts, next_attempt_at, last_error_code로 관리
   - `PENDING`과 `UNKNOWN` 결과는 발행 제외
2. `PaymentRefundResultEventRelayScheduler`가 due PENDING 행을 lease로 claim해 `atlas.payment.events` topic으로 내보내고 전송 뒤 `PUBLISHED`로 표시
   - eventId는 `refundOperationId:aggregateVersion`, partition key는 `refundOperationId`, schemaVersion은 1
   - 전송 실패는 lease 반납과 지수 backoff, lease 상실은 fencing으로 완료 표시 거부
3. `PaymentRefundResultEventConsumer`가 topic을 구독해 `PaymentRefundResultEventService`를 실행
   - inbox로 eventId 중복을 제거하고 `OrderRefundService.reconcilePayPalRefund`로 주문 환불과 process manager를 반영한 뒤 outbox를 `DONE`으로 표시
   - inbox claim, 완료, offset commit 순서를 유지하고 실패 시 inbox lease를 반납
   - 읽을 수 없는 레코드는 기존 DLQ 보존 규칙 대상
4. `atlas.payment.outbox.enabled` 기본 `false`, relay와 consumer는 각각 별도 flag로 옵트인
   - 기존 동기 reconcile 호출은 flag false에서 유지
   - relay·consumer 활성화 시 중복 소비의 주문 환불과 process manager 이중 적용 금지

## 조건과 한계

| 조건 | 동작 |
|---|---|
| flag false | 결과 outbox 기록과 동기 reconcile 호출 없음, 기존 웹훅, sweep, 복구 경로 유지 |
| flag true + relay·consumer 활성화 | 결과 transaction에서 outbox 기록, relay가 Kafka event 발행, consumer가 주문 환불 반영과 outbox DONE 기록 |
| provider 결과 PENDING·UNKNOWN | 결과 outbox 행을 만들지 않음, payment recovery job이 같은 provider request id로 재조정 |
| relay 전송 실패 | outbox PENDING 유지, lease 반납과 backoff 재시도 |
| consumer 처리 실패 | inbox lease 반납, Kafka backoff 재시도와 DLQ 보존 |
| 중복 event 소비 | inbox와 주문 환불 reconcile 멱등 경로로 원장·재고 중복 0 |
| `atlas.refund.result-event.async-delivery=true` | 자동 reconcile 호출자가 동기 반영을 생략하고 payment 결과 event consumer가 반영 |
| 운영자 수동 만료 환불 처리 | 자동 경로와 별개로 동기 reconcile 유지 |

- 기존 동기 reconcile 호출자를 한 번에 모두 제거하지 않고 옵트인 경로와 병행
- `atlas.refund.result-event.async-delivery=true`는 payment outbox write, relay, consumer를 함께 켠 환경에서만 사용
- 운영자 수동 만료 환불 처리와 event 전용 cutover는 후속 P2·P4 작업
- 결과 event shadow 대사는 [ADR-0214](ADR-0214-refund-result-event-shadow-reconciliation.md)

## 검증

- `RefundPaymentOutboxIntegrationTest`: terminal 결과 outbox 기록, relay 발행과 PUBLISHED 전환, event service 주문 반영과 DONE 전환, 중복 event service 호출의 원장·재고 중복 0 검증
- 기존 환불 회귀 시험과 PR CI로 기존 동기 경로 보존 확인
