# ADR-0127: 설정 키는 실제 설정에 닿아야 하고, 운영자가 바꾸지 않는 값은 상수로 둔다

- 상태: Accepted
- 날짜: 2026-11-30
- 관련: [#821](https://github.com/Neo1228/ATLAS/issues/821), D-217, [ADR-0121](ADR-0121-ops-resilience-slos-and-recovery.md) 결정 4, [ADR-0113](ADR-0113-buyer-checkout-hold-limits.md), [운영 가이드](../../operations-guide.md)

## 문제

`application.yml`·`compose.yaml`·`.env.example` 은 운영자가 환경마다 바꾸는 환경 변수를 약속한다. 그런데 Spring 의 환경 변수 relaxed binding 은 **점만 밑줄로** 바꾼다. 설정 키에 하이픈이 있으면 환경 변수 이름이 그 키에 닿지 않는다.

- `atlas.llm.base-url` ← `ATLAS_LLM_BASE_URL` 은 닿지 않는다(점 변환 결과가 `atlas.llm.base.url`).
- Spring 은 이때 조용히 무시한다. 기동 오류도, 경고도 없다.

그래서 `application.yml` 의 `${KEY:기본값}` 매핑이 유일한 연결 지점이다. 매핑이 없으면 문서와 launch 파일이 약속한 키가 죽은 키가 된다. 2026-11-30 `8b7d47b7` 정적 대조에서 13개가 이 상태였고, 그중 `ATLAS_ACCOUNT_MFA_ENCRYPTION_KEY` 처럼 보안 기능을 끄는 키도 있었다.

## 확인한 근거와 수치

방법: 저장소 전체에서 `${ENV_KEY:...}` 형태의 사용처와 설정 키 사용처(`@Value`, `@ConditionalOnProperty`, `application*.yml` 키)를 모아 대조했다. 판정 기준은 "환경 변수 이름을 점만 밑줄로 바꾼 문자열이 실제 설정 키와 같은가, 또는 `${KEY:...}` 매핑이 있는가"이다.

| 죽은 키(문서/launch 약속) | 약속 위치 | 실제 설정 키 | 판정 |
|---|---|---|---|
| `ATLAS_LLM_BASE_URL` | `.env.example:44`, `README.md:80` | `atlas.llm.base-url` (`LlmConfiguration.java:24`) | yml 매핑 없음 → 무시 |
| `ATLAS_LLM_API_KEY` | `.env.example:46` | `atlas.llm.api-key` (`LlmConfiguration.java:25`) | yml 매핑 없음 → 무시 |
| `ATLAS_LLM_READ_TIMEOUT` | `.env.example:48`, `README.md:81` | `atlas.llm.read-timeout` (`LlmConfiguration.java:28`) | yml 매핑 없음 → 무시 |
| `ATLAS_ACCOUNT_MAIL_PUBLIC_BASE_URL` | `.env.example:34`, 운영 가이드 39행 | `atlas.account.mail.public-base-url` (`SmtpAccountEmailSender.java:18`) | yml 매핑 없음 → 무시 |
| `ATLAS_ACCOUNT_MFA_ENCRYPTION_KEY` | `.env.example:40`, 운영 가이드 39행 | `atlas.account.mfa.encryption-key` (`AccountMfaSecretProtector.java:21`) | yml 매핑 없음 → 무시(TOTP 등록 실패) |
| `ATLAS_ORDER_INVENTORY_RESERVATION_RECOVERY_POLL_INTERVAL` | `.env.example:18`, `load-tests/payment-failover/run.sh:217` | `atlas.order-inventory-reservation.recovery.poll-interval` (`LocationRestockWorker.java:42` 등 3곳) | yml 값이 리터럴 `PT1S` → 무시 |
| `ATLAS_ORDER_INVENTORY_RESERVATION_RECOVERY_BATCH_SIZE` | `.env.example:20` | `atlas.order-inventory-reservation.recovery.batch-size` | yml 값이 리터럴 `100` → 무시 |

한편 어떤 문서·launch 파일도 참조하지 않는 내부 스케줄·배치 env 15개가 yml 에 남아 있었다(예: `ATLAS_AUTH_THROTTLE_PURGE_INTERVAL`, `ATLAS_SETTLEMENT_BALANCE_CHECKPOINT_POLL_INTERVAL`). 이 값들은 환경마다 달라질 이유가 없고, 바꾸는 운영자도 없었다.

수치: 수정 전 `application.yml` 이 참조하는 환경 변수 이름 121개, `compose.yaml` 의 `application` 서비스 환경 변수 23개, `.env.example` 키 42개. 수정 후 각각 119 / 23 / 42. 제거 16(중복 1 포함), 배선 13.

## 결정

1. **환경 변수는 설정 키에 닿아야 한다.** 설정 키 경로에 하이픈이 있으면 `application.yml` 에 `${ENV_KEY:기본값}` 매핑을 반드시 둔다. 매핑 없는 하이픈 키는 추가하지 않는다.
2. **같은 키를 두 파일에 두지 않는다.** profile 파일은 base 와 다른 값만 선언한다.
3. **운영자가 환경마다 바꾸지 않는 값은 상수로 둔다.** 내부 worker 의 poll 간격·초기 지연·purge 배치 크기처럼 문서·launch·하네스 어디서도 바꾸지 않는 값은 yml 리터럴로 두고 환경 변수를 만들지 않는다. 값을 바꿀 때는 설정 파일을 고치는 PR 을 낸다.
4. **금전·보안·운영 결정은 유지한다.** 수수료·적립률, 운영자 자격 증명, MFA/JWT 키, 보존 기간, FX staleness, 커넥션 풀·Tomcat 용량, 검사 영업일/영업 시간대는 환경 변수로 남긴다.
5. **죽은 키는 고치거나 지운다.** 문서·launch 가 약속하면 배선해서 살리고, 아무도 약속하지 않으면 지운다.
6. **회귀 테스트로 고정한다.** `ConfigEnvVarReachabilityTest` 가 compose `application` 환경 변수와 `.env.example` 키가 설정 키에 닿는지 검사한다.

## 결과

### 제거한 키 (16개)

| 키 | 위치 | 근거 |
|---|---|---|
| `server.address`(중복) | `application-observability.yml`(삭제) | `application.yml:2` 와 같은 키·같은 값. profile 파일이 base 를 덮어쓰지 않고 같은 값을 한 번 더 선언했을 뿐이다. |
| `ATLAS_AUTH_THROTTLE_PURGE_BATCH_SIZE` | yml → `500` | 저장소 어디서도 참조 없음(정적 대조). 내부 purge 값. |
| `ATLAS_AUTH_THROTTLE_PURGE_INITIAL_DELAY` | yml → `PT5M` | 위와 같음 |
| `ATLAS_AUTH_THROTTLE_PURGE_INTERVAL` | yml → `PT10M` | 위와 같음 |
| `ATLAS_ACCOUNT_NOTIFICATION_INITIAL_DELAY` | yml → `PT1S` | 위와 같음 |
| `ATLAS_ACCOUNT_NOTIFICATION_POLL_INTERVAL` | yml → `PT1S` | 위와 같음 |
| `ATLAS_ACCOUNT_NOTIFICATION_BATCH_SIZE` | yml → `20` | 위와 같음 |
| `ATLAS_ADMISSION_TOMBSTONE_PURGE_BATCH_SIZE` | yml → `500` | 위와 같음(보존 기간 `..._RETENTION` 은 유지) |
| `ATLAS_ADMISSION_TOMBSTONE_PURGE_INITIAL_DELAY` | yml → `PT5M` | 위와 같음 |
| `ATLAS_ADMISSION_TOMBSTONE_PURGE_INTERVAL` | yml → `PT10M` | 위와 같음 |
| `ATLAS_PAYPAL_WEBHOOK_RETRY_POLL_INTERVAL` | yml → `PT1S` | 위와 같음 |
| `ATLAS_PAYPAL_WEBHOOK_RETRY_INITIAL_DELAY` | yml → `PT1S` | 위와 같음 |
| `ATLAS_SETTLEMENT_BALANCE_CHECKPOINT_INITIAL_DELAY` | yml → `PT30S` | 위와 같음(켜기/끄기와 `safety-lag` 는 유지) |
| `ATLAS_SETTLEMENT_BALANCE_CHECKPOINT_POLL_INTERVAL` | yml → `PT10S` | 위와 같음 |
| `ATLAS_SETTLEMENT_BALANCE_CHECKPOINT_BATCH_SIZE` | yml → `50000` | 위와 같음 |
| `ATLAS_SETTLEMENT_BALANCE_CHECKPOINT_MAX_BATCHES_PER_RUN` | yml → `20` | 위와 같음 |

### 배선한 키 (13개, 키는 유지)

| 키 | yml 매핑 | 이유 |
|---|---|---|
| `ATLAS_LLM_BASE_URL` | `atlas.llm.base-url: ${ATLAS_LLM_BASE_URL:}` | 쇼핑 비서·반품 검토 모델 endpoint 는 환경마다 다르다 |
| `ATLAS_LLM_API_KEY` | `atlas.llm.api-key: ${ATLAS_LLM_API_KEY:}` | 비밀 값 |
| `ATLAS_LLM_READ_TIMEOUT` | `atlas.llm.read-timeout: ${ATLAS_LLM_READ_TIMEOUT:PT30S}` | 로컬 모델 첫 호출은 30 s 를 넘는다 |
| `ATLAS_ACCOUNT_MAIL_PUBLIC_BASE_URL` | `atlas.account.mail.public-base-url: ${...:http://localhost:8080}` | 메일 링크 기준 URL 은 배포마다 다르다 |
| `ATLAS_ACCOUNT_MFA_ENCRYPTION_KEY` | `atlas.account.mfa.encryption-key: ${...:}` | 보안 키. 죽어 있으면 MFA 등록이 실패한다 |
| `ATLAS_ORDER_INVENTORY_RESERVATION_RECOVERY_POLL_INTERVAL` | `recovery.poll-interval: ${...:PT1S}` | `run.sh` 가 결제 failover 실험에서 0.5 s 로 낮춘다 |
| `ATLAS_ORDER_INVENTORY_RESERVATION_RECOVERY_BATCH_SIZE` | `recovery.batch-size: ${...:100}` | 위와 같은 worker 묶음 크기 |
| `ATLAS_CHECKOUT_BUYER_LIMIT_OPEN_CHECKOUTS` | `atlas.checkout-buyer-limit.open-checkouts: ${...:1}` | 운영 가이드·compose 가 약속하는 미결 checkout 상한(ADR-0113) |
| `ATLAS_CHECKOUT_BUYER_LIMIT_RESERVED_UNITS` | `reserved-units: ${...:50}` | 위와 같은 상한의 예약 수량 합 |
| `ATLAS_CHECKOUT_BUYER_LIMIT_EXPIRED_HOLD_COOLDOWN` | `expired-hold-cooldown: ${...:PT30M}` | 위와 같은 쿨다운(ADR-0113 결정 6) |
| `ATLAS_CHECKOUT_BUYER_LIMIT_CANCELLED_HOLD_BUDGET` | `cancelled-hold-budget: ${...:PT5M}` | 취소 hold 예산(ADR-0115) |
| `ATLAS_CHECKOUT_BUYER_LIMIT_SKU_HOLD_BUDGET` | `sku-hold-budget: ${...:PT15M}` | SKU별 미결제 보유 예산(ADR-0117) |
| `ATLAS_CHECKOUT_BUYER_LIMIT_SKU_HOLD_BUDGET_WINDOW` | `sku-hold-budget-window: ${...:PT2H}` | 위 예산의 구간 |

### 유지한 키와 이유

| 키 | 이유 |
|---|---|
| `ATLAS_SETTLEMENT_FEE_RATE_BPS`, `ATLAS_SETTLEMENT_RESERVE_RATE_BPS` | 금전 |
| `ATLAS_PAYMENT_RECOVERY_OPERATOR_USERNAME/PASSWORD`, `ATLAS_SETTLEMENT_REPORT_OPERATOR_*`, `ATLAS_SETTLEMENT_PAYOUT_OPERATOR_*`, `ATLAS_PAYPAL_PAYOUT_RECIPIENT_*` | 보안·지급 자격 증명 |
| `ATLAS_JWT_SIGNING_SECRET`, `ATLAS_JWT_ALLOW_EPHEMERAL_KEY`, `ATLAS_JWT_ISSUER/AUDIENCE` | 보안 |
| `ATLAS_AUTH_THROTTLE_RETENTION`, `ATLAS_ADMISSION_TOMBSTONE_RETENTION` | 데이터 보존 정책 |
| `ATLAS_TOMCAT_*`, `ATLAS_DB_VALIDATION_TIMEOUT_MS`, `ATLAS_HTTP_*`, `ATLAS_PAYMENT_FX_*` | 용량·타임아웃 운영 판단 |
| `ATLAS_ORDER_RETURN_INSPECTION_BUSINESS_DAYS`, `ATLAS_ORDER_RETURN_BUSINESS_ZONE` | 영업일·시간대 정책 |
| `ATLAS_SETTLEMENT_BALANCE_CHECKPOINT_ENABLED`, `..._SAFETY_LAG` | 끄고 켜는 운영 스위치와 지연 허용 |

## 대안 및 trade-off

- **하이픈 있는 설정 키를 전부 하이픈 없는 이름으로 개명**: 코드·테스트·문서를 넓게 건드리고 이번 목적(키 정리)보다 위험이 크다. yml 매핑은 저장소가 이미 쓰는 방식이다(`webhook-retry` 주석).
- **죽은 키를 문서에서만 지우기**: `run.sh` 와 compose 는 계속 값을 넘기고 아무 일도 일어나지 않는다. 테스트로 고정하지 않으면 다시 생긴다.
- **내부 스케줄 값도 env 로 유지**: 아무도 바꾸지 않는 값이 설정 표면을 넓히고, "바꿀 수 있다"는 잘못된 신호를 준다.

## 검토 조건

- 새 설정 키가 하이픈을 포함하면 `ConfigEnvVarReachabilityTest` 가 실패한다. 이때는 `${KEY:기본값}` 매핑을 함께 넣는다.
- 내부 상수를 운영에서 바꿔야 하는 근거(장애·측정)가 생기면 그때 env 키와 yml 매핑을 함께 추가하고 이 ADR 을 갱신한다.

## 참고 자료

- Spring Framework, `SystemEnvironmentPropertySource` (점→밑줄 변환만 수행)
- Spring Boot, [Externalized Configuration — relaxed binding](https://docs.spring.io/spring-boot/reference/features/external-config.html)
- 저장소 `application.yml` 의 `webhook-retry` 주석(같은 문제를 먼저 고친 사례)
