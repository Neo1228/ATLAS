# EXP-199 Spring 자원 최적화와 코드 구조 정리 검증

- 상태: 검증 완료
- 날짜: 2026-12-15
- 관련: [#1297](https://github.com/Neo1228/ATLAS/issues/1297), [ADR-0176](../02-decisions/adr/ADR-0176-spring-resource-and-code-structure-cleanup.md), [D-269](../00-governance/decision-log.md)

## 목적

- 요청·스케줄러 경로의 반복 meter 등록, 해시·직렬화 객체 생성, 무한 cell/gauge 증가를 제거한다.
- Hikari, Hibernate, Tomcat, test JUnit 설정을 같은 기준으로 맞춘다.
- CI shard 가중치 누락과 서비스 계층 이름·nested 구조 불일치, raw 실험 파일 추적을 정리한다.

## 조건

- 코드 기준: `perf/1297-spring-resource-optimization`
- 테스트/CI 기준: `atlas-application` test class 180개, 최근 성공 Backend CI 실행 `49469427452`, `49472833452`의 `CLASSTIME`
- 외부 공식 문서 조사: ADR-0176의 Micrometer, JDK 25, Jackson, Spring transaction/TestContext, JUnit, Gradle, Testcontainers 링크
- 부하·지연 측정: 이번 회차에서 별도 load 실험 미실행(구조·설정 변경과 회귀 검증만 수행)

## 결과

### shard 가중치

- `python3 scripts/ci/update-test-shard-weights.py --run 49469427452 --run 49472833452 --write`
  - 수집 성공 2회, 클래스 180개, 실행당 클래스 시간 합 평균 1,568초(최소 1,530, 최대 1,606)
  - 기존 파일: 클래스 91개, 실행마다 파일에 없는 클래스 평균 88.5개(시간 1,067초, 합의 68%)가 이름 해시로 배정
  - 기존 최대 shard 클래스 시간 합 평균 522초, 최대/평균 1.331
  - 새 가중치 학습 실행 기준 399초, 최대/평균 1.018
  - 5회 미만 수집이라 참고값이며 CI 반복 실행으로 재확인 필요

### 적용 항목

| 영역 | 변경 | 검증 상태 |
|---|---|---|
| 광고 입찰·이벤트 | finite meter 사전 등록, `ThreadLocal` SHA-256, `HexFormat` | `AdServingIntegrationTest` 통과 |
| 인증·장바구니 | `ThreadLocal` SHA-256/hex 재사용 | `AuthAttemptLimiterIntegrationTest`, `CheckoutBehaviorTest` 통과 |
| 상품 검색 | 기존 `JsonMapper` 재사용 | `OpenSearchProductSearchRepositoryTest` 통과 |
| 위치 호출 | endpoint 사전 검증, cell별 meter 재사용, unknown UUID cell/gauge 생성 차단 | `RemoteLocationClientCellGuardTest` 통과 |
| transaction | `holds`, `preview`, 광고 조회 `readOnly = true` | `ModuleBoundaryTest`, `CheckoutBehaviorTest` 통과 |
| Hikari/JPA/HTTP/테스트 | validation/connection timeout 정렬, batching, JUnit timeout | 설정 검증·전체 `clean check` 결과 참고 |
| 이름·nested | `Worker`→`Scheduler`, `Processor`/`Workflow` 대체 이름, `Jdbc*Repository` 접두사 제거, 단일 호출자 helper nested | `ModuleBoundaryTest`와 impacted module test 통과 |
| 저장소 정리 | raw JSON/log/JSONL/text 실험 덤프 git 제외, 재사용 하네스 ignore 예외, 관련 문서 경로 수정 | `git ls-files -ci --exclude-standard` 0건 |

### 실행 명령

- targeted: `./gradlew :atlas-order:test --tests 'com.atlas.order.service.impl.CartCheckoutAllocationPolicyTest' --tests 'com.atlas.order.service.impl.CheckoutBehaviorTest' :atlas-application:test --tests 'com.atlas.ModuleBoundaryTest' --tests 'com.atlas.application.provider.location.RemoteLocationClientCellGuardTest' --tests 'com.atlas.account.AuthAttemptLimiterIntegrationTest' --tests 'com.atlas.ad.AdServingIntegrationTest' --tests '*SchedulerTest' --console=plain` → BUILD SUCCESSFUL
- 전체: `./gradlew clean check --console=plain` → BUILD SUCCESSFUL (10m 49s, exit 0)

### 추가 정리 (2026-12-15)

- helper top-level class 10개 제거·nested 병합: `PaymentPreconditions`, `BuyerHoldLimits`, `OrderHistoryReader`, `GaugeSnapshot`, `ReservationRequestNormalizer`, order/payment `OwnerLockRegistry`, `LocationCellGuard`, `ReplyAmountGuard`, `ReplyLanguageGuard`
- 테스트 클래스 6개 삭제(891줄) 및 중복·구현 세부 메서드 축약:
  - live 모델 평가 하네스 `ReturnRecommendationLiveReviewEvaluation`(134줄), `ShoppingAssistantLiveModelEvaluation`(437줄)
  - 중복 보안·이벤트·metric·lock 시험 `AccountControllerSecurityTest`(67줄), `PaymentWebhooksAuthorizationEventTest`(88줄), `FxOutboundMetricContractTest`(69줄), order `OwnerLockRegistryTest`(96줄)
  - 내부 상수·annotation·로그 문자열·private reflection·기본값·중복 cursor/리뷰 검증과 trivial method 축약
  - 보존: 돈·재고·권한·동시성·lock/lease/fencing·transaction·복구·정산·state machine·모듈 경계 시험
- 로컬 찌꺼기 삭제: ignored raw 실험 덤프 31개(약 120K), main `.local/out` 구형 PNG·log·임시 PR 초안(약 312K), `traffic-audit-2026-12.jsonl`, 빈 evidence cache 디렉터리
- 보존: EXP 문서가 embed하는 실제 GUI PNG, `load-tests/evidence` 재현 스크립트·compose·대시보드, 각 실험의 해시 표·요약 md

### GUI 캡처 (PR #1298)

- 실제 Grafana `atlas-ad` 대시보드 패널 2·3, `ad-bid-load.js` RATE=100 60초 부하, 2026-12-15 15:54~15:55 KST
- PNG 2장 SHA-256: `d3817a04c14d74b67c146ac9bb9d92e0e8176908aa53dcdd4e68666e39fbafcf`(`res1297-ad-outcome.png`), `8ae30b26446f7b073e92bd5464f5358265f47a58bf2bfa15ac7dea9193911aaa`(`res1297-ad-nobid.png`)
- `evidence/pr-1298/`에 게시·HTTP 200·sha256 일치 확인

### 이벤트·과분리 후속 패치 (ADR-0177, D-270)

- Kafka publisher 4개를 `EventBrokerPublishers` nested adapter 4개와 공통 `BatchSender`로 합침: chunk, flush, ack timeout, `event-id` header 규칙 공통화. 기존 conditional property·topic·JSON 계약 유지
- 이벤트 정확성:
  - `EventInboxRepository.claim` INSERT/SELECT 경합 재시도, 빈 상태를 완료가 아닌 retryable `IN_FLIGHT`로 반환
  - `SettlementEntryEventConsumer` 필수 문자열·정수·UUID·Instant 엄격 검증, 누락·문자열 숫자 거부
  - `SettlementEntryEventRepository.advanceAudit` cursor 단조 조건 추가
  - `DomainAuditEventRepository` transaction annotation·group 검증 추가
  - `ReservationWebhookOutboxRepository` V61 `lease_token` claim/update fencing, 이전 worker 덮어쓰기 차단
  - `NotificationEventConsumer` meter 캐시·lease 상실 `completion_lost` 기록, `ProductChangeEventConsumer` schemaVersion 검증·meter 캐시
- 과분리 병합·중복 제거:
  - controller 5개 병합: webhook retry history→`PayPalWebhookOperatorController`, inventory adjustment→`InventoryLocationController`, seller-sku admission policy→`HotSkuQueueController`, balance report ingestion→`PayPalBalanceReportOperatorController`, seller campaign close→`CampaignController`
  - 중복 DTO `LocationReservationItemRequest`→`LocationReservationRequest.Item`
  - 중복 helper 3곳 병합: checkout cart snapshot, payment minorUnits, payout operator action 기록
  - 모듈 경계 결론: `atlas-ad`, `atlas-ai`, `atlas-inventory-location`은 별도 테이블/런타임/LLM 경계로 분리 유지

## 한계

- 처리량·지연·CPU 절감량은 부하 profile 측정 전까지 수치로 주장하지 않는다.
- shard 가중치 수치는 2회 CI 실행 기반 참고값이다.
- 대용량 통합 테스트, Testcontainers 공유, Spring context cache 공유는 위험·자원 측정 후속 과제다.
