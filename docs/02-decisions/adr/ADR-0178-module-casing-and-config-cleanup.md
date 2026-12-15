# ADR-0178: 모듈 디렉터리 대소문자 통일과 설정 정리

- 상태: 채택
- 날짜: 2026-12-15
- 관련: [#1297](https://github.com/Neo1228/ATLAS/issues/1297), [ADR-0003](ADR-0003-gradle-module-boundaries.md), [ADR-0069](ADR-0069-layered-naming-and-runtime-configuration.md), [ADR-0176](ADR-0176-spring-resource-and-code-structure-cleanup.md)
- 관련 결정: [D-271](../00-governance/decision-log.md)

## 문제

- 저장소 최상위에 `ATLAS-*` 로컬 잔여 디렉터리와 `atlas-*` 추적 디렉터리가 섞여 모듈 이름의 대소문자가 일관되지 않았다.
- 일부 설정은 코드가 읽지 않는 YAML key, 중복 기본값, 다른 이름의 Properties/DTO, 사용하지 않는 필드를 남겨 운영자가 설정을 혼동하게 했다.

## 결정

1. **모듈 디렉터리·Gradle project 이름을 `Atlas-*`로 통일**
   - `Atlas-application`, `Atlas-account`, `Atlas-admission`, `Atlas-ad`, `Atlas-ai`, `Atlas-catalog`, `Atlas-inventory`, `Atlas-inventory-location`, `Atlas-order`, `Atlas-payment`, `Atlas-settlement`.
   - `rootProject.name`도 `Atlas`로 맞추고 Gradle task·project 경로, jar 이름, Docker build context·COPY 경로, CI path/task, 문서·스크립트의 모듈 참조를 함께 갱신.
   - Java 패키지(`com.atlas.*`)와 Docker image tag(`atlas-application:*`), Kafka consumer group, thread name처럼 이미 외부/런타임 계약인 소문자 식별자는 유지한다.
   - 메인 체크아웃의 오래된 ignored `ATLAS-*` 디렉터리는 삭제.
2. **죽은·중복 설정 제거**
   - `spring.catalog.cache.*` YAML을 실제 binding prefix `atlas.catalog.cache.*`로 이동하고 README를 고친다.
   - 사용하지 않는 `spring.security.oauth2.client.*` PayPal block과 테스트 override를 삭제하고 `atlas.payment.paypal.*` 한 곳으로 유지한다.
   - `AdProperties.defaultStatsDays` 제거. `AdProperties`는 `@ConfigurationProperties` record이므로 `@EnableConfigurationProperties`를 가진 `AdConfiguration`을 유지해 constructor binding을 보장한다.
   - 중복 `LlmCircuitSettings`를 없애고 `LlmProperties.CircuitBreaker` 하나로 통일(`disabled()` 포함).
   - Hikari/timeout, JWT/operator security, Redis/gate, Kafka acks/idempotence/timeout, scheduler isolation처럼 실제 운영·보안 제어는 유지한다.

## 대안과 trade-off

- Gradle 권고는 소문자 디렉터리지만, 사용자 요청과 루트에서 보이는 모듈 이름 통일을 우선해 `Atlas-*`를 선택했다. Docker image tag와 package는 소문자 규칙·외부 계약을 유지한다.
- `spring.security.oauth2.client.*`를 남겨 두면 Boot 자동구성과 custom `ClientRegistrationRepository`가 겹쳐 보일 수 있어 제거했다. PayPal 설정은 custom bean 한 곳에서만 읽는다.
- `LlmCircuitSettings.disabled()`는 `LlmProperties.CircuitBreaker`의 static factory로 옮겨 disabled sentinel을 같은 타입으로 표현한다.

## 결과

- 최상위 모듈 디렉터리·Gradle project 이름·jar·문서 참조의 casing 일관성 확보
- 죽은 YAML·중복 설정·불필요한 설정 클래스/필드 제거
- 패키지·layer 책임 경계와 실제 운영 제어는 유지

## 검증

- `./gradlew clean check --console=plain` 결과를 PR #1298에 기록.
- 빌드 task 입력, `.github` workflow, `load-tests` jar 경로, `scripts` module 경로 갱신.
