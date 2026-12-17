# EDA 이벤트 계약 목록

- 상태: 설계 계약(P0 기준, 구현,옵트인 경로와 P2 설계 구분)
- 날짜: 2026-12-17
- 관련: [ADR-0206](adr/ADR-0206-eda-transition-program-and-boundaries.md), [EDA 전환 배포 경계와 기준선](eda-transition-boundaries.md), [ADR-0187](adr/ADR-0187-eda-event-contract-dlq-replay-and-owner-reads.md), [ADR-0188](adr/ADR-0188-eda-polling-ordering-dlq-retry-and-schema-contracts.md), [ADR-0190](adr/ADR-0190-domain-ordering-freshness-and-terminology.md), [도메인별 처리 순서와 조회 최신성](domain-ordering-and-freshness.md), [ADR-0179](adr/ADR-0179-eda-transition-preconditions-and-evidence.md)
- 외부 근거: REF-162~168

## 공통 규칙

- Kafka 레코드 header에 `event-id`와 `schema-version`을 싣는다. payload 봉투에도 `eventId`,`schemaVersion`을 둔다.
- 호환 변경은 필드 추가와 optional 필드 제거만 허용한다. 의미,타입,필수 여부를 바꾸면 `schemaVersion`을 올리고 소비자 계약 시험을 갱신한다.
- 현재 외부 소비자 0개와 단일 모듈 배포이므로 runtime schema registry를 두지 않는다. 대신 `EventBrokerPublishers` 단일 producer 경로, header 검증, producer,consumer 계약 시험을 CI에서 강제한다. 외부 소비자나 다른 언어 producer가 생기면 registry 도입을 재검토한다.
- 읽을 수 없는 레코드는 `<topic>.dlq`로 원본 partition,key,value,위치 header와 함께 보존한다. 소비자는 offset을 durable 효과 뒤에만 commit한다.
- DLQ 보존: `atlas.event-dlq.retention` 기본 14일, 자동 재발행 0건, 운영자 수동 replay, 원본 partition header 보존, 일시 장애 same partition blocking retry, malformed와 계약 위반 DLQ 격리
- P2와 P3 추가 command와 event에 공통 규칙 적용, 표의 `설계(P2)` 행은 P0 계약 초안이며 구현 상태 아님

## 이벤트

| 이벤트 | 상태 | topic | producer → consumer | key | eventId/dedupe | schemaVersion | ordering | DLQ,retention,replay | 호환 변경 시험,의미 검증 |
|---|---|---|---|---|---|---|---|---|---|
| 예약 workflow | 구현,옵트인 | `atlas.order-inventory.events` | `EventBrokerPublishers.Reservation` → 예약 projection 소비자 | workflowId | `eventId` = `workflowId:aggregateVersion` | v1 | `(tx_id, event_seq)` xmin-safe cursor, aggregate version gated | DLQ 14일, 원본 partition/key 보존, 수동 replay | `EventBrokerPublishersEnvelopeTest`, `ReservationEventConsumerContractIntegrationTest`, `ReservationEventKafkaIntegrationTest`; eventType,aggregateVersion,workflowId,occurredAt |
| 정산 원장 ENTRY | 구현,옵트인 | `atlas.settlement.ledger-entries` | `EventBrokerPublishers.Settlement` → `SettlementEntryEventConsumer` | sellerId | `ledgerEntryId` | v1 | `(tx_id, event_seq)` xmin-safe cursor; 합계는 교환 법칙, watermark는 GREATEST | DLQ 14일, 원본 partition/key 보존, 수동 replay | `SettlementEntryEventPayloadContractTest`, `SettlementEntryEventConsumerTest`, `SettlementEntryEventIntegrationTest`; accountCode,entrySide,양수 amount, eventId header 일치 |
| 정산 CHECKSUM | 구현,옵트인 | `atlas.settlement.ledger-entries` | 같은 producer → 같은 consumer | sellerId | `sellerId:checksum:fromTx:fromSeq:toTx:toSeq` | v1 | xmin-safe 구간 대사, 같은 구간 재계산은 같은 eventId | DLQ 14일, 원본 partition/key 보존, 수동 replay | `SettlementEntryEventPayloadContractTest`, `SettlementEntryEventIntegrationTest`; 구간 끝 순서,hash,건수 |
| 상품 변경 | 구현,옵트인 | `atlas.catalog.product-changes` | `ProductChange` outbox relay (`EventBrokerPublishers.ProductChange`) → `ProductChangeEventConsumer` | productId | `eventId` + product version | v1 | version-gated upsert, 현재 product snapshot, orphan row 제거 | DLQ 14일, outbox published retention 72시간, 수동 replay | `ProductChangeEventConsumerIntegrationTest`, `CatalogIntegrationTest`(병합 전 `ProductChangeEventIntegrationTest`); schemaVersion,productId,version,status |
| 알림 | 구현,옵트인 | `atlas.notification.events` | `Notification` relay (`EventBrokerPublishers.Notification`) → `NotificationEventConsumer` | accountId | payload eventId + inbox `event_id` | v1 | inbox lease claim, 효과 뒤 complete, offset commit 마지막. `requestedAt`보다 최신 토큰이 있으면 오래된 요청은 skipped | DLQ 14일, 원본 partition/key 보존, 수동 replay | `NotificationEventConfigurationTest`, `AccountNotificationOutboxIntegrationTest`, `NotificationEventKafkaIntegrationTest`; purpose,accountId,requestedAt,schemaVersion |
| 감사 | 구현,옵트인 | `atlas.audit.events` | `Notification` relay (`EventBrokerPublishers.Notification`) → audit listener | aggregateId | payload eventId + inbox `event_id` | v1 | `(tx_id, event_id)` xmin-safe cursor; inbox 중복 제거 | DLQ 14일, 원본 partition/key 보존, 수동 replay | `EventEnvelopeHeadersTest`, `DomainAuditEventIntegrationTest`, `NotificationEventKafkaIntegrationTest`; eventType,aggregateId,eventId,schemaVersion |
| checkout.capture-requested | 설계(P2) | `atlas.checkout.commands` | order process manager → payment | checkoutId | `checkoutId:attemptId:capture` | v1 초안 | checkoutId partition, attemptId phase 순서; payment idempotency key로 재시도 흡수 | DLQ 14일, 수동 replay, command 중복은 inbox,idempotency key로 흡수 | P2 `CheckoutPaymentCommandContractTest` 추가 예정; checkoutId,orderId,attemptId,amount,currency,idempotencyKey |
| payment.capture-result | 설계(P2) | `atlas.payment.events` | payment → order process manager | paymentAttemptId | `paymentAttemptId:aggregateVersion` | v1 초안 | aggregate version gated; provider 결과는 같은 request ID로 재조정 | DLQ 14일, 수동 replay | P2 `PaymentResultEventContractTest` 추가 예정; attemptId,orderId,state,providerCaptureId,amount,currency |
| inventory.claim-requested | 설계(P2) | `atlas.inventory.commands` | order process manager → inventory | workflowId | `workflowId:aggregateVersion` | v1 초안 | workflowId partition, aggregate version, idempotency key | DLQ 14일, 수동 replay | P2 `InventoryClaimCommandContractTest` 추가 예정; workflowId,orderId,items,idempotencyKey |
| inventory.claim-result | 설계(P2) | `atlas.inventory.events` | inventory → order process manager | workflowId | `workflowId:aggregateVersion` | v1 초안 | workflowId partition, aggregate version gated | DLQ 14일, 수동 replay | P2 `InventoryClaimResultContractTest` 추가 예정; workflowId,status,reason,reservationId |
| settlement.capture-requested | 설계(P2) | `atlas.settlement.commands` | order process manager → settlement | orderId | `orderId:settlementCaptureId` | v1 초안 | orderId partition, idempotency key, captureId 중복 흡수 | DLQ 14일, 수동 replay | P2 `SettlementCaptureCommandContractTest` 추가 예정; orderId,captureId,amount,currency,sellerAllocations |
| settlement.capture-result | 설계(P2) | `atlas.settlement.events` | settlement → order process manager | orderId | `orderId:captureId:journalId` | v1 초안 | orderId partition, journalId 중복 흡수 | DLQ 14일, 수동 replay | P2 `SettlementCaptureResultContractTest` 추가 예정; orderId,captureId,status,journalId,amount |
| refund.requested | 구현,옵트인 | `atlas.refund.events` | 주문 환불 outbox relay → `RefundPaymentEventConsumer` | refundId | `refundId:paymentOperationId` | v1 | refundId key, payment idempotency key와 inbox 중복 제거, provider claim fencing | DLQ 14일, 원본 partition·key 보존, 수동 replay | `RefundPaymentOutboxIntegrationTest`; refundId,paymentOperationId,orderId,checkoutId,amountWon,paymentIdempotencyKey |
| refund.result | 구현,옵트인 | `atlas.payment.events` | payment 환불 결과 outbox relay → `PaymentRefundResultEventConsumer` | refundOperationId | `refundOperationId:aggregateVersion` | v1 | aggregate version 1 고정, terminal 결과만 발행, `UNKNOWN` 성공과 실패 추정 금지, inbox 중복 제거 | DLQ 14일, 원본 partition·key 보존, 수동 replay | `RefundPaymentOutboxIntegrationTest`; refundOperationId,attemptId,status,providerRefundId,amountWon,currency,aggregateVersion |

## 검증과 한계

- producer header 계약: `EventBrokerPublishersEnvelopeTest`, `SettlementEntryEventPayloadContractTest`
- consumer 계약: `SettlementEntryEventConsumerTest`, `ProductChangeEventConsumerIntegrationTest`, `NotificationEventConfigurationTest`, `EventEnvelopeHeadersTest`
- DLQ 보존,replay 계약: `EventDeadLetterOperatorServiceTest`, `EventDeadLetterOperatorSecurityTest`
- 재분배,중복,중단 시 정합성은 각 소비자의 멱등 키와 integration 시험으로 확인한다. Kafka broker 재분배 부하 실험은 아직 별도 회차로 측정하지 않았다.
- `설계(P2)` 이벤트는 P0 계약 초안, 구현 전 producer와 consumer 계약 시험, schema payload, topic, partition, retention 설정 추가와 이 표 갱신 대상
- `refund.requested` 구현은 [ADR-0211](adr/ADR-0211-refund-payment-outbox.md)의 outbox, relay, consumer 옵트인 경로이며, 환불 결과 `refund.result`는 [ADR-0212](adr/ADR-0212-payment-refund-result-outbox.md)의 payment outbox와 relay, consumer 옵트인 경로로 전달
- 초기 계약 초안의 `atlas.refund.commands` topic, `RefundCommandContractTest`, `refundOperationId:idempotencyKey` 대신 `atlas.refund.events`, `RefundPaymentOutboxIntegrationTest`, `refundId:paymentOperationId`를 사용
- 초기 계약 초안의 `RefundResultEventContractTest` 대신 `RefundPaymentOutboxIntegrationTest`로 환불 결과 event 계약을 검증
- 외부 소비자 또는 다른 언어 producer 등장 시 schema registry 도입과 DLQ, retention 정책 ADR 재검토
