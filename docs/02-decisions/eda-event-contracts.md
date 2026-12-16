# EDA 이벤트 계약 목록

- 상태: 설계 계약
- 날짜: 2026-12-16
- 관련: [ADR-0187](adr/ADR-0187-eda-event-contract-dlq-replay-and-owner-reads.md), [ADR-0188](adr/ADR-0188-eda-polling-ordering-dlq-retry-and-schema-contracts.md), [ADR-0190](adr/ADR-0190-domain-ordering-freshness-and-terminology.md), [도메인별 처리 순서와 조회 최신성](domain-ordering-and-freshness.md), [ADR-0179](adr/ADR-0179-eda-transition-preconditions-and-evidence.md)
- 외부 근거: REF-162~168

## 공통 규칙

- Kafka 레코드 header에 `event-id`와 `schema-version`을 싣는다. payload 봉투에도 `eventId`·`schemaVersion`을 둔다.
- 호환 변경은 필드 추가와 optional 필드 제거만 허용한다. 의미·타입·필수 여부를 바꾸면 `schemaVersion`을 올리고 소비자 계약 시험을 갱신한다.
- 현재 외부 소비자 0개와 단일 모듈 배포이므로 runtime schema registry를 두지 않는다. 대신 `EventBrokerPublishers` 단일 producer 경로, header 검증, producer·consumer 계약 시험을 CI에서 강제한다. 외부 소비자나 다른 언어 producer가 생기면 registry 도입을 재검토한다.
- 읽을 수 없는 레코드는 `<topic>.dlq`로 원본 partition·key·value·위치 header와 함께 보존한다. 소비자는 offset을 durable 효과 뒤에만 commit한다.

## 이벤트

| 이벤트 | topic | producer → consumer | key | 멱등 키 | 순서·재처리 규칙 | 의미 검증 |
|---|---|---|---|---|---|---|
| 예약 workflow | `atlas.order-inventory.events` | `EventBrokerPublishers.Reservation` → 예약 projection 소비자 | workflowId | `eventId` = `workflowId:aggregateVersion` | `(tx_id, event_seq)` xmin-safe cursor; aggregate version gated | eventType, aggregateVersion, workflowId, occurredAt |
| 정산 원장 ENTRY | `atlas.settlement.ledger-entries` | `EventBrokerPublishers.Settlement` → `SettlementEntryEventConsumer` | sellerId | `ledgerEntryId` | `(tx_id, event_seq)` xmin-safe cursor; 합계는 교환 법칙, watermark는 GREATEST | accountCode·entrySide·양수 amount, eventId header 일치 |
| 정산 CHECKSUM | 같은 topic | 같은 producer → 같은 consumer | sellerId | `sellerId:checksum:fromTx:fromSeq:toTx:toSeq` | xmin-safe 구간 대사, 같은 구간 재계산은 같은 eventId | 구간 끝 순서, hash·건수 |
| 상품 변경 | `atlas.catalog.product-changes` | `ProductChange` outbox relay → `ProductChangeEventConsumer` | productId | eventId + product version | version-gated upsert, 현재 product snapshot, orphan row 제거 | schemaVersion, productId, version, status |
| 알림 | `atlas.notification.events` | `Notification` relay → `NotificationEventConsumer` | accountId | payload eventId + inbox `event_id` | inbox lease claim, 효과 뒤 complete, offset commit 마지막. `requestedAt`보다 최신 토큰이 있으면 오래된 요청은 skipped | purpose, accountId, requestedAt, schemaVersion |
| 감사 | `atlas.audit.events` | `Notification` relay → audit listener | aggregateId | payload eventId + inbox `event_id` | `(tx_id, event_id)` xmin-safe cursor; inbox 중복 제거 | eventType, aggregateId, eventId, schemaVersion |

## 검증과 한계

- producer header 계약: `EventBrokerPublishersEnvelopeTest`, `SettlementEntryEventPayloadContractTest`
- consumer 계약: `SettlementEntryEventConsumerTest`, `ProductChangeEventConsumerIntegrationTest`, `NotificationEventConfigurationTest`, `EventEnvelopeHeadersTest`
- DLQ 보존·replay 계약: `EventDeadLetterOperatorServiceTest`, `EventDeadLetterOperatorSecurityTest`
- 재분배·중복·중단 시 정합성은 각 소비자의 멱등 키와 integration 시험으로 확인한다. Kafka broker 재분배 부하 실험은 아직 별도 회차로 측정하지 않았다.
