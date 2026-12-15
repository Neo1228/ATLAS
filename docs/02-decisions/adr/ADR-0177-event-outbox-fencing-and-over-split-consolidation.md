# ADR-0177: 이벤트 outbox fencing과 과분리 클래스 병합

- 상태: 채택
- 날짜: 2026-12-15
- 관련: [#1297](https://github.com/Neo1228/ATLAS/issues/1297), [ADR-0103](ADR-0103-eda-read-projection-deferred-event-contract-and-signals.md), [ADR-0167](ADR-0167-settlement-projection-event-driven.md), [ADR-0168](ADR-0168-catalog-search-read-model-event-sync.md), [ADR-0169](ADR-0169-notification-kafka-consumer-group.md), [ADR-0176](ADR-0176-spring-resource-and-code-structure-cleanup.md)
- 관련 결정: [D-270](../00-governance/decision-log.md)

## 문제

- 예약, 정산, 상품, 알림 Kafka publisher의 chunk/ack/시간 제한 코드 복사와 순서·실패 보장, schemaVersion 처리의 차이
- 알림 inbox 청구의 `INSERT ... ON CONFLICT` 0행 뒤 `SELECT` 빈 결과 경합을 `DUPLICATE`로 오인한 이벤트 건너뜀 가능성
- 예약 웹훅 outbox claim의 lease owner 부재로 만료된 worker가 새 worker의 전달 상태 덮어쓰기 가능성
- 정산 entry 이벤트 소비자의 필수 숫자 필드 누락이나 문자열 입력을 `asLong()` 기본값 0으로 조용한 해석
- 정산 audit cursor에서 늦게 도착한 이전 window의 더 큰 cursor를 뒤로 이동 가능성
- 같은 경로와 service를 쓰는 controller 분리, 위치 예약 item DTO와 cart snapshot, 금액 변환, payout 운영자 감사 기록 중복
- `Atlas-ad`, `Atlas-ai`, `Atlas-inventory-location` 모듈의 별도 테이블, 런타임, LLM 경계 분리 근거

## 결정

1. **Kafka publisher 경계 통합**
   - `EventBrokerPublishers` top-level class 아래 `Reservation`, `Settlement`, `ProductChange`, `Notification` nested adapter
   - 공통 `BatchSender`의 `CHUNK_BYTES` 이하 chunk, flush, ack 대기, 시간 초과, `event-id` header 처리(EXP-091 순서 보장 유지)
   - 기존 conditional property, topic, payload JSON 계약, qualifier bean 이름 유지
2. **이벤트 소비와 복구 정확성**
   - `EventInboxRepository.claim`: INSERT/SELECT 경합 짧은 재시도, 상태 부재 시 완료가 아닌 재시도 가능한 `IN_FLIGHT` 반환
   - `SettlementEntryEventConsumer`: 필수 문자열, 숫자, UUID, Instant 엄격 검증, 비정수와 누락 숫자 거부
   - `ProductChangeEventConsumer`: 미지원 `schemaVersion` 정지, meter 생성 시 등록
   - `NotificationEventConsumer`: meter 캐시, inbox 완료 실패(lease 상실) `completion_lost` 기록
   - `SettlementEntryEventRepository.advanceAudit`: 새 cursor가 기존보다 작은 경우 갱신하지 않는 단조 조건 추가
   - `DomainAuditEventRepository`: 메서드 transaction annotation과 consumer group 검증 추가
   - 예약 웹훅 outbox `lease_token` 추가(V61), claim, delivered, retry, defer의 token fencing
3. **과분리 병합과 중복 제거**
   - 같은 경로와 service controller의 소유 controller 병합: webhook retry history → `PayPalWebhookOperatorController`, inventory adjustment → `InventoryLocationController`, seller-sku admission policy → `HotSkuQueueController`, balance report ingestion → `PayPalBalanceReportOperatorController`, seller campaign close → `CampaignController`
   - 중복 요청 DTO `LocationReservationItemRequest`를 `LocationReservationRequest.Item`으로 병합
   - `cartMatchesOrderItemSnapshot`을 `CartCheckoutServiceImpl` static method로 병합, `CheckoutFinalizationServiceImpl` 중복 제거
   - `minorUnits`를 `ProviderAdjustmentRecorder` 한 곳에 모으고 `PayPalPullReconciliationServiceImpl` 중복 제거
   - payout 운영자 감사 기록 중복을 `PayoutOperatorActionStore.recordOrConflict` 한 곳으로 병합
   - `Atlas-ad`, `Atlas-ai`, `Atlas-inventory-location` 모듈 분리 유지

## 대안과 trade-off

- publisher 4개의 단일 Spring bean 통합은 conditional과 template 조합 복잡성으로 제외, nested adapter 4개와 공통 `BatchSender` 채택, 빈 등록 조건과 payload 계약 유지
- webhook outbox의 application-local lock 한계로 DB fencing 선택, 기존 SENDING 행은 lease_token null이므로 만료 reclaim 뒤 새 token 갱신
- 정산 소비자 poison record 자동 건너뛰기 미도입, 금전 projection 정합성을 위한 offset 미커밋 정책 유지와 입력 검증 강화
- controller 병합의 URL, status, 보안 filter 경로 무변경

## 결과

- 이벤트 publisher 공통 전송 규칙 1곳, 중복 loop 제거
- inbox 경합, webhook lease fencing, 정산 cursor 역행, 느슨한 숫자 파싱으로 인한 조용한 오류 가능성 감소
- controller 5개, DTO 1개, 중복 로직 3곳 제거, 모듈 경계 유지
- `Atlas-application` V61 migration 추가

## 검증

- `./gradlew clean check --console=plain` 실행 결과와 회귀 test 결과는 PR #1298과 EXP-199 기록
- 신규 회귀: `SettlementEntryEventConsumerTest` 누락/문자열 숫자 거부, `ReservationWebhookSchedulerTest` token 인자, `EventBrokerPublishersReservationTest`와 payload 계약 test

## 한계

- 정산 projection consumer poison event 운영자 quarantine/DLQ 재생 경로는 별도 작업
- product change relay의 DB transaction 밖 publish 전환과 lease token 도입은 후속 migration과 EXP-091 재검증 조건
- 모듈 분리(`Atlas-inventory-location` 등)는 측정과 deploy 예제 의존으로 유지
