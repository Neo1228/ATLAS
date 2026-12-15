# ADR-0177: 이벤트 outbox fencing과 과분리 클래스 병합

- 상태: 채택
- 날짜: 2026-12-15
- 관련: [#1297](https://github.com/Neo1228/ATLAS/issues/1297), [ADR-0103](ADR-0103-eda-read-projection-deferred-event-contract-and-signals.md), [ADR-0167](ADR-0167-settlement-projection-event-driven.md), [ADR-0168](ADR-0168-catalog-search-read-model-event-sync.md), [ADR-0169](ADR-0169-notification-kafka-consumer-group.md), [ADR-0176](ADR-0176-spring-resource-and-code-structure-cleanup.md)
- 관련 결정: [D-270](../00-governance/decision-log.md)

## 문제

- 예약·정산·상품·알림 Kafka publisher가 chunk/ack/시간 제한 코드를 각각 복사해 순서·실패 보장과 schemaVersion 처리가 달랐다.
- 알림 inbox 청구는 `INSERT ... ON CONFLICT` 0행 뒤 `SELECT`가 빈 결과인 경합을 `DUPLICATE`로 오인해 이벤트를 건너뛸 수 있었다.
- 예약 웹훅 outbox claim은 lease owner가 없어 만료된 worker가 새 worker의 전달 상태를 덮어쓸 수 있었다.
- 정산 entry 이벤트 소비자는 필수 숫자 필드가 없거나 문자열이어도 `asLong()` 기본값 0으로 조용히 처리했다.
- 정산 audit cursor는 늦게 도착한 이전 window가 더 큰 cursor를 뒤로 옮길 수 있었다.
- 도메인에 같은 경로·같은 service를 쓰는 controller가 쪼개져 있었고, 위치 예약 item DTO와 cart snapshot·금액 변환·payout 운영자 감사 기록이 중복됐다.
- `Atlas-ad`, `Atlas-ai`, `Atlas-inventory-location`은 각각 별도 테이블/런타임/LLM 경계로 분리 근거가 있어 모듈 병합 대상이 아니다.

## 결정

1. **Kafka publisher 경계 통합**
   - `EventBrokerPublishers` top-level class 아래 `Reservation`, `Settlement`, `ProductChange`, `Notification` nested adapter를 둔다.
   - 공통 `BatchSender`가 `CHUNK_BYTES` 이하 chunk, flush, ack 대기, 시간 초과, `event-id` header를 처리한다(EXP-091 순서 보장 유지).
   - 기존 conditional property, topic, payload JSON 계약, qualifier bean 이름은 유지한다.
2. **이벤트 소비·복구 정확성**
   - `EventInboxRepository.claim`: INSERT/SELECT 경합 시 짧게 재시도하고 상태가 없으면 완료가 아닌 재시도 가능한 `IN_FLIGHT`를 반환한다.
   - `SettlementEntryEventConsumer`: 필수 문자열·숫자·UUID·Instant를 엄격히 검증하고 비정수/누락 숫자를 거부한다.
   - `ProductChangeEventConsumer`: 지원하지 않는 `schemaVersion`을 멈추고 meter는 생성 시 등록한다.
   - `NotificationEventConsumer`: meter를 캐시하고 inbox 완료 실패(lease 상실)를 `completion_lost`로 기록한다.
   - `SettlementEntryEventRepository.advanceAudit`: 새 cursor가 기존보다 작은 경우 갱신하지 않는 단조 조건을 추가한다.
   - `DomainAuditEventRepository`: 메서드 transaction annotation과 consumer group 검증을 추가한다.
   - 예약 웹훅 outbox에 `lease_token`을 추가(V61)하고 claim·delivered·retry·defer를 token fencing으로 묶는다.
3. **과분리 병합과 중복 제거**
   - 같은 경로·service controller를 소유 controller로 병합: webhook retry history → `PayPalWebhookOperatorController`, inventory adjustment → `InventoryLocationController`, seller-sku admission policy → `HotSkuQueueController`, balance report ingestion → `PayPalBalanceReportOperatorController`, seller campaign close → `CampaignController`.
   - 중복 요청 DTO `LocationReservationItemRequest`를 `LocationReservationRequest.Item`으로 병합한다.
   - `cartMatchesOrderItemSnapshot`을 `CartCheckoutServiceImpl` static method로 합치고 `CheckoutFinalizationServiceImpl` 중복을 제거한다.
   - `minorUnits`를 `ProviderAdjustmentRecorder` 한 곳에 두고 `PayPalPullReconciliationServiceImpl` 중복을 제거한다.
   - payout 운영자 감사 기록 중복을 `PayoutOperatorActionStore.recordOrConflict` 한 곳으로 합친다.
   - `Atlas-ad`, `Atlas-ai`, `Atlas-inventory-location` 모듈은 분리 유지한다.

## 대안과 trade-off

- publisher 4개를 하나의 Spring bean으로 합치면 conditional/template 조합이 복잡해지므로, nested adapter 4개와 공통 `BatchSender`로 합쳤다. 빈 등록 조건과 payload 계약은 유지한다.
- webhook outbox는 lease_token 컬럼 추가보다 application-local lock으로 막을 수 없어 DB fencing을 선택했다. 기존 SENDING 행은 lease_token=null이므로 만료 reclaim 뒤 새 token으로 갱신된다.
- 정산 소비자의 poison record는 자동 건너뛰지 않는다. 금전 projection 정합성 때문에 실패 시 offset을 커밋하지 않는 기존 정책을 유지하고, 대신 입력 검증을 강화했다.
- controller 병합은 URL·status·보안 filter 경로를 변경하지 않는다.

## 결과

- 이벤트 publisher 공통 전송 규칙 1곳, 중복 loop 제거
- inbox 경합·webhook lease fencing·정산 cursor 역행·느슨한 숫자 파싱으로 인한 조용한 오류 가능성 감소
- controller 5개·DTO 1개·중복 로직 3곳 제거, 모듈 경계는 유지
- `Atlas-application` V61 migration 추가

## 검증

- `./gradlew clean check --console=plain` 실행 결과와 회귀 test 결과는 PR #1298·EXP-199에 기록.
- 신규 회귀: `SettlementEntryEventConsumerTest`의 누락/문자열 숫자 거부, `ReservationWebhookSchedulerTest` token 인자, `EventBrokerPublishersReservationTest`·payload 계약 test.

## 한계

- 정산 projection consumer의 poison event 운영자 quarantine/DLQ 재생 경로는 별도 작업이다.
- product change relay의 DB transaction 밖 publish 전환(lease token 도입)은 후속 migration·EXP-091 재검증이 필요하다.
- 모듈 분리(`Atlas-inventory-location` 등)는 측정·deploy 예제가 의존하므로 유지한다.
