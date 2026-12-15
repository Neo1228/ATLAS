# ADR-0178: 모듈 디렉터리 대소문자 통일과 설정 정리

- 상태: 채택
- 날짜: 2026-12-15
- 관련: [#1297](https://github.com/Neo1228/ATLAS/issues/1297), [ADR-0003](ADR-0003-gradle-module-boundaries.md), [ADR-0069](ADR-0069-layered-naming-and-runtime-configuration.md), [ADR-0176](ADR-0176-spring-resource-and-code-structure-cleanup.md)
- 관련 결정: [D-271](../00-governance/decision-log.md)

## 문제

- 저장소 최상위의 `ATLAS-*` 로컬 잔여 디렉터리와 `atlas-*` 추적 디렉터리 혼재, 모듈 이름 대소문자 불일치
- 코드가 읽지 않는 YAML key, 중복 기본값, 다른 이름의 Properties/DTO, 사용하지 않는 필드로 인한 운영 설정 혼동

## 결정

1. **모듈 디렉터리와 Gradle project 이름을 `Atlas-*`로 통일**
   - `Atlas-application`, `Atlas-account`, `Atlas-admission`, `Atlas-ad`, `Atlas-ai`, `Atlas-catalog`, `Atlas-inventory`, `Atlas-inventory-location`, `Atlas-order`, `Atlas-payment`, `Atlas-settlement`
   - `rootProject.name`을 `Atlas`로 맞추고 Gradle task, project 경로, jar 이름, Docker build context와 COPY 경로, CI path와 task, 문서와 스크립트의 모듈 참조 갱신
   - Java 패키지(`com.atlas.*`), Docker image tag(`atlas-application:*`), Kafka consumer group, thread name처럼 external/runtime 계약인 소문자 식별자 유지
   - 메인 체크아웃의 오래된 ignored `ATLAS-*` 디렉터리 삭제
2. **죽은·중복 설정 제거**
   - `spring.catalog.cache.*` YAML을 실제 binding prefix `atlas.catalog.cache.*`로 이동하고 README 수정
   - 사용하지 않는 `spring.security.oauth2.client.*` PayPal block과 테스트 override 삭제, `atlas.payment.paypal.*` 한 곳 유지
   - `AdProperties.defaultStatsDays` 제거, `@ConfigurationProperties` record의 constructor binding을 보장하는 `@EnableConfigurationProperties` 포함 `AdConfiguration` 유지
   - 중복 `LlmCircuitSettings` 제거와 `LlmProperties.CircuitBreaker` 통일(`disabled()` 포함)
   - Hikari/timeout, JWT/operator security, Redis/gate, Kafka acks/idempotence/timeout, scheduler isolation 같은 실제 운영·보안 제어 유지

## 이전 표기

- 이전 모듈 디렉터리: `atlas-application/`, `atlas-account/`, `atlas-admission/`, `atlas-ad/`, `atlas-ai/`, `atlas-catalog/`, `atlas-inventory/`, `atlas-inventory-location/`, `atlas-order/`, `atlas-payment/`, `atlas-settlement/`
- 이전 Gradle task·경로 예시: `:atlas-application:...`, `:atlas-application:bootRun`, `:atlas-application:bootJar`, `:atlas-inventory-location:bootJar`, `atlas-*/src/main/java/`, `atlas-*/src/test/java/`
- 이전 클래스 이름: `SettlementBalanceCheckpointWorker`, `LocationCellGuard`, `PayPalWebhookRetryWorker`, `CheckoutIdempotencyKeys`, `LocationAllocationPolicy`, `PaymentPreconditions`, `BuyerHoldLimits`, `OrderHistoryReader`, `GaugeSnapshot`, `ReservationRequestNormalizer`, `ReplyAmountGuard`, `ReplyLanguageGuard`, `InventoryReservationExpiryWorkerTest`, `LocationAllocationPolicyTest`
- 이전 경로·설정 예시: `atlas-application`, `atlas-application/src/main/java/com/atlas/AtlasApplication.java`, `atlas-application/src/main/resources/`, `:atlas-application`, `atlas-application/build/k6-results/`, `spring.catalog.cache.enabled`, `atlas-catalog`, `atlas-application/src/main/resources/db/migration/V1__baseline.sql`, `atlas-application/src/test/java/com/atlas/payment/PaymentLifecycleIntegrationTest.java`, `atlas-application/src/test/java/com/atlas/payment/PaymentRecoveryIntegrationTest.java`, `atlas-inventory-location/src/test/java/com/atlas/inventorylocation/InventoryReservationIntegrationTest.java`, `atlas-settlement/src/main/resources/ledger-audit/ledger-audit.sql`

## 대안과 trade-off

- Gradle 권고 소문자 디렉터리 대신 사용자 요청과 루트 모듈 이름 통일 우선, Docker image tag와 Java package는 소문자 규칙과 external 계약 유지
- `spring.security.oauth2.client.*` 잔존 시 Boot 자동구성과 custom `ClientRegistrationRepository`의 혼동 가능성으로 삭제, PayPal 설정은 custom bean 한 곳에서만 조회
- `LlmCircuitSettings.disabled()`를 `LlmProperties.CircuitBreaker` static factory로 옮겨 disabled sentinel을 같은 타입으로 표현

## 결과

- 최상위 모듈 디렉터리, Gradle project 이름, jar, 문서 참조의 casing 일관성 확보
- 죽은 YAML, 중복 설정, 불필요한 설정 클래스·필드 제거
- 패키지와 layer 책임 경계, 실제 운영 제어 유지

## 검증

- `./gradlew clean check --console=plain` 결과는 PR #1298에 기록
- 빌드 task 입력, `.github` workflow, `load-tests` jar 경로, `scripts` module 경로 갱신
