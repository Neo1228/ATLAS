# ADR-0213: 환불 준비 단계의 요청 transaction 분리

- 상태: 채택
- 날짜: 2026-12-17
- 관련: [#1362](https://github.com/Neo1228/ATLAS/issues/1362), [ADR-0206](ADR-0206-eda-transition-program-and-boundaries.md), [ADR-0211](ADR-0211-refund-payment-outbox.md), [ADR-0212](ADR-0212-payment-refund-result-outbox.md)
- 관련 결정: [D-301](../../00-governance/decision-log.md)

## 문제

- 환불 요청 transaction이 주문 환불 요청 저장과 함께 payment operation 준비와 settlement 예약을 호출해 세 도메인의 쓰기가 한 transaction에 결합
- 이 구조에서는 payment 또는 settlement의 lock 대기, 장애, transaction rollback이 주문 환불 요청 저장을 함께 되돌림
- 환불 provider 실행은 outbox와 Kafka event로 분리됐지만 준비 호출이 요청 transaction에 남아 분리 목적 미완성

## 결정

1. `refund_payment_preparation` table을 주문 경계의 durable 준비 단계로 추가
   - 환불 요청 transaction은 `order_refund_request`, 항목, 준비 행만 기록
   - payment operation과 settlement 예약은 준비 worker의 별도 단계가 실행
2. `RefundPaymentPreparationServiceImpl`이 lease와 fencing으로 due 행을 claim하고 다음 순서로 실행
   - payment의 `prepareRefundOrder` 또는 `prepareRefundCheckout`으로 operation 준비
   - settlement `reserveRefund`로 환불 예약
   - 주문 local transaction에서 payment operation 연결, payment 상태 갱신, `refund_payment_outbox` 기록, 준비 DONE 표시
3. 실패는 lease 반납과 지수 backoff로 재시도. 최대 시도 초과 시 준비 FAILED, 환불 payment 상태 FAILED, 예약 해제를 시도
4. `atlas.refund.preparation.enabled` 기본 `false`, worker는 `atlas.refund.preparation.worker-enabled` 별도 옵트인
   - 준비 단계는 `atlas.refund.outbox.enabled=true` 환경에서만 생성자를 통과
   - false에서는 기존 요청 transaction 경로를 유지

## 조건과 한계

| 조건 | 동작 |
|---|---|
| flag false | 기존 요청 transaction에서 payment 준비와 settlement 예약 실행 |
| flag true + 환불 outbox 활성화 | 요청 transaction은 주문 행만 기록, worker가 준비, 예약, outbox 기록 후 DONE |
| worker crash 또는 lease 만료 | 같은 refundId와 payment key로 준비, 예약, outbox 기록을 멱등 재실행 |
| 최대 시도 초과 | 준비 FAILED, payment 상태 FAILED, settlement 예약 해제 시도 |
| 환불 outbox relay 또는 consumer 정지 | 준비 DONE 뒤 provider 실행과 결과 반영 지연 |
| flag true + 환불 outbox 비활성화 | 애플리케이션 시작 실패 |

- settlement 예약은 payment 준비와 주문 연결 사이에 실행되므로 worker 재시도에서 멱등 재시도 대상
- 기존 요청 transaction 경로 제거와 전체 shadow 대사는 후속 P2·P4 작업

## 검증

- `RefundPaymentOutboxIntegrationTest`: 준비 worker 실행 전 payment operation과 outbox 부재, 실행 뒤 operation 연결, 예약, outbox 기록, provider 실행과 완료 검증
- `BaselineSchemaIntegrationTest`, `EnumCheckConstraintContractTest`, `ModuleBoundaryTest`, `ModularDataOwnershipTest`로 schema와 경계 검증
