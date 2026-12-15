# EXP-199 Spring 자원 최적화와 코드 구조 정리 검증

- 상태: 검증 완료
- 날짜: 2026-12-15
- 관련: [#1297](https://github.com/Neo1228/ATLAS/issues/1297), [ADR-0176](../02-decisions/adr/ADR-0176-spring-resource-and-code-structure-cleanup.md), [D-269](../00-governance/decision-log.md)

## 목적

- 요청·스케줄러 경로의 반복 meter 등록, 해시와 직렬화 객체 생성, 무한 cell/gauge 증가 제거
- Hikari, Hibernate, Tomcat, test JUnit 설정의 기준 정렬
- CI shard 가중치 누락과 서비스 계층 이름·nested 구조 불일치, raw 실험 파일 추적 정리

## 조건

- 코드 기준: `perf/1297-spring-resource-optimization`
- 테스트·CI 기준: `Atlas-application` test class 180개, 최근 성공 Backend CI 실행 `49469427452`, `49472833452`의 `CLASSTIME`
- 외부 공식 문서 조사: ADR-0176의 Micrometer, JDK 25, Jackson, Spring transaction/TestContext, JUnit, Gradle, Testcontainers 링크
- 부하와 지연 측정: 이번 회차 별도 load 실험 미실행, 구조·설정 변경과 회귀 검증만 범위

## 결과

### shard 가중치

- `python3 scripts/ci/update-test-shard-weights.py --run 49469427452 --run 49472833452 --write`
  - 수집 성공 2회, 클래스 180개, 실행당 클래스 시간 합 평균 1,568초(최소 1,530, 최대 1,606)
  - 기존 파일: 클래스 91개, 실행마다 파일에 없는 클래스 평균 88.5개(시간 1,067초, 합의 68%)의 이름 해시 배정
  - 기존 최대 shard 클래스 시간 합 평균 522초, 최대/평균 1.331
  - 새 가중치 학습 실행 기준 399초, 최대/평균 1.018
  - 5회 미만 수집으로 참고값, CI 반복 실행 재확인 조건

### 적용 항목

| 영역 | 변경 | 검증 상태 |
|---|---|---|
| 광고 입찰·이벤트 | finite meter 사전 등록, `ThreadLocal` SHA-256, `HexFormat` | `AdServingIntegrationTest` 통과 |
| 인증·장바구니 | `ThreadLocal` SHA-256/hex 재사용 | `AuthAttemptLimiterIntegrationTest`, `CheckoutBehaviorTest` 통과 |
| 상품 검색 | 기존 `JsonMapper` 재사용 | `OpenSearchProductSearchRepositoryTest` 통과 |
| 위치 호출 | endpoint 사전 검증, cell별 meter 재사용, unknown UUID cell/gauge 생성 차단 | `RemoteLocationClientCellGuardTest` 통과 |
| transaction | `holds`, `preview`, 광고 조회 `readOnly = true` | `ModuleBoundaryTest`, `CheckoutBehaviorTest` 통과 |
| Hikari/JPA/HTTP/테스트 | validation/connection timeout 정렬, batching, JUnit timeout | 설정 검증과 전체 `clean check` 결과 참고 |
| 이름·nested | `Worker`→`Scheduler`, `Processor`/`Workflow` 대체 이름, `Jdbc*Repository` 접두사 제거, 단일 호출자 helper nested | `ModuleBoundaryTest`와 impacted module test 통과 |
| 저장소 정리 | raw JSON/log/text 실험 덤프 git 제외, 재사용 하네스 ignore 예외, 관련 문서 경로 수정, `traffic-audit-2026-12.jsonl` 정본 추적 유지 | `git ls-files -ci --exclude-standard` 0건 |

### 실행 명령

- targeted: `./gradlew :Atlas-order:test --tests 'com.atlas.order.service.impl.CartCheckoutAllocationPolicyTest' --tests 'com.atlas.order.service.impl.CheckoutBehaviorTest' :Atlas-application:test --tests 'com.atlas.ModuleBoundaryTest' --tests 'com.atlas.application.provider.location.RemoteLocationClientCellGuardTest' --tests 'com.atlas.account.AuthAttemptLimiterIntegrationTest' --tests 'com.atlas.ad.AdServingIntegrationTest' --tests '*SchedulerTest' --console=plain` → BUILD SUCCESSFUL
- 전체: `./gradlew clean check --console=plain` → BUILD SUCCESSFUL (1h 51m 24s, exit 0)

### 추가 정리 (2026-12-15)

- helper top-level class 10개 제거·nested 병합: `PaymentPreconditions`, `BuyerHoldLimits`, `OrderHistoryReader`, `GaugeSnapshot`, `ReservationRequestNormalizer`, order/payment `OwnerLockRegistry`, `LocationCellGuard`, `ReplyAmountGuard`, `ReplyLanguageGuard`
- 테스트 클래스 6개 삭제(891줄)와 중복·구현 세부 메서드 축약:
  - live 모델 평가 하네스 `ReturnRecommendationLiveReviewEvaluation`(134줄), `ShoppingAssistantLiveModelEvaluation`(437줄)
  - 중복 보안, 이벤트, metric, lock 시험 `AccountControllerSecurityTest`(67줄), `PaymentWebhooksAuthorizationEventTest`(88줄), `FxOutboundMetricContractTest`(69줄), order `OwnerLockRegistryTest`(96줄)
  - 내부 상수, annotation, 로그 문자열, private reflection, 기본값, 중복 cursor/리뷰 검증과 trivial method 축약
  - 보존: 돈, 재고, 권한, 동시성, lock/lease/fencing, transaction, 복구, 정산, state machine, 모듈 경계 시험
- 로컬 찌꺼기 삭제: ignored raw 실험 덤프 31개(약 120K), main `.local/out` 구형 PNG, log, 임시 PR 초안(약 312K), 빈 evidence cache 디렉터리, `traffic-audit-2026-12.jsonl`은 정본으로 복원
- 보존: EXP 문서가 embed하는 실제 GUI PNG, `load-tests/evidence` 재현 스크립트, compose, 대시보드, 각 실험의 해시 표와 요약 md

### GUI 캡처 (PR #1298)

- 실제 Grafana `Atlas-ad` 대시보드 패널 2·3, `ad-bid-load.js` RATE=100 60초 부하, 2026-12-15 15:54~15:55 KST
- PNG 2장 SHA-256: `d3817a04c14d74b67c146ac9bb9d92e0e8176908aa53dcdd4e68666e39fbafcf`(`res1297-ad-outcome.png`), `8ae30b26446f7b073e92bd5464f5358265f47a58bf2bfa15ac7dea9193911aaa`(`res1297-ad-nobid.png`)
- `evidence/pr-1298/` 게시, HTTP 200과 sha256 일치 확인

### 이벤트·과분리 후속 패치 (ADR-0177, D-270)

- Kafka publisher 4개를 `EventBrokerPublishers` nested adapter 4개와 공통 `BatchSender`로 병합: chunk, flush, ack timeout, `event-id` header 공통화, 기존 conditional property, topic, JSON 계약 유지
- 이벤트 정확성:
  - `EventInboxRepository.claim` INSERT/SELECT 경합 재시도, 빈 상태를 완료가 아닌 retryable `IN_FLIGHT`로 반환
  - `SettlementEntryEventConsumer` 필수 문자열, 정수, UUID, Instant 엄격 검증, 누락·문자열 숫자 거부
  - `SettlementEntryEventRepository.advanceAudit` cursor 단조 조건 추가
  - `DomainAuditEventRepository` transaction annotation·group 검증 추가
  - `ReservationWebhookOutboxRepository` V61 `lease_token` claim·update fencing, 이전 worker 덮어쓰기 차단
  - `NotificationEventConsumer` meter 캐시, lease 상실 `completion_lost` 기록, `ProductChangeEventConsumer` schemaVersion 검증·meter 캐시
- 과분리 병합·중복 제거:
  - controller 5개 병합: webhook retry history→`PayPalWebhookOperatorController`, inventory adjustment→`InventoryLocationController`, seller-sku admission policy→`HotSkuQueueController`, balance report ingestion→`PayPalBalanceReportOperatorController`, seller campaign close→`CampaignController`
  - 중복 DTO `LocationReservationItemRequest`→`LocationReservationRequest.Item`
  - 중복 helper 3곳 병합: checkout cart snapshot, payment minorUnits, payout operator action 기록
  - 모듈 경계 결론: `Atlas-ad`, `Atlas-ai`, `Atlas-inventory-location`은 별도 테이블, 런타임, LLM 경계로 분리 유지

### 모듈 명칭·설정·약한 nested 병합 (ADR-0178, D-271)

- top-level module 디렉터리와 Gradle project 이름 `Atlas-*` 통일, rootProject `Atlas`, jar, Docker build context, CI task, 문서, 스크립트 경로 갱신, Java package `com.atlas.*`와 Docker image tag, Kafka group, thread 이름은 런타임 계약으로 소문자 유지
- 메인 체크아웃 오래된 ignored `ATLAS-*` 디렉터리 삭제
- 죽은·중복 설정 정리:
  - `spring.catalog.cache.*` YAML을 실제 `atlas.catalog.cache.*`로 이동, README 수정
  - 사용하지 않는 `spring.security.oauth2.client.*` PayPal block·테스트 override 삭제
  - `AdProperties.defaultStatsDays` 제거, `AdConfiguration`+`@EnableConfigurationProperties`는 constructor binding용으로 유지
  - 중복 `LlmCircuitSettings`→`LlmProperties.CircuitBreaker` 통일
- subagent 약한 nested 병합(같은 layer·owner 안, cross-layer 책임 이동 금지):
  - application 12개 top-level 정리(설정 property holder 4개 nested, config bean, security converter, exception helper, controller route 같은 layer 병합)
  - order·payment 18개 정리(DTO/projection record를 같은 persistence/dto layer owner nested로, payment repository 1개 통합)
  - settlement, catalog, admission, account, ai, ad, inventory, inventory-location 46개 정리(projection record를 `*Projections` container nested로, composite id/entity 내부 nested, assistant repository 2개→1개)
  - 경계 crossing으로 판단한 `ClientOrigin`(security→controller), `InventoryErrorResponse`(dto→exception), `RefundHeader`(projection→repository) 원래 layer·package 복원
  - controller는 HTTP handler만 유지, 다른 layer helper/logic 침범 금지 확인

- 검증: `./gradlew clean check --console=plain` → `BUILD SUCCESSFUL in 1h 51m 24s`(exit 0, 86 tasks: 29 executed, 56 cache, 1 up-to-date), 호스트 부하와 179개 integration test class 실행 시간 포함

## 한계

- 처리량, 지연, CPU 절감량은 부하 profile 측정 전까지 미주장
- shard 가중치 수치는 2회 CI 실행 기반 참고값
- 대용량 통합 테스트, Testcontainers 공유, Spring context cache 공유는 위험·자원 측정 후속 과제
