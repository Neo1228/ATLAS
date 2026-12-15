# ADR-0127: 설정 키 도달 보장과 상수화

- 상태: Accepted
- 날짜: 2026-11-30
- 관련:
  - [#821](https://github.com/Neo1228/ATLAS/issues/821)
  - [ADR-0121](ADR-0121-ops-resilience-slos-and-recovery.md) 결정 4
  - [ADR-0113](ADR-0113-buyer-checkout-hold-limits.md)
  - [운영 가이드](../../operations-guide.md), D-217

## 결정

**결론: 설정 키 도달 보장, 내부 값 상수화. 수정 전 환경 변수 121/23/42 → 119/23/42, 제거 16(중복 1 포함), 배선 13.**

1. **환경 변수의 설정 키 도달**
   - 하이픈 설정 키 경로: `application.yml`의 `${ENV_KEY:기본값}` 매핑 필수
   - 매핑 없는 하이픈 키 추가 금지
2. **같은 키의 단일 파일 선언.** profile 파일은 base 와 다른 값만 선언
3. **운영자가 환경마다 바꾸지 않는 값의 상수화**
   - 대상: 내부 worker의 poll 간격, 초기 지연, purge 배치 크기
   - 문서, launch, 하네스 어디서도 바꾸지 않는 값은 yml 리터럴로 두고 환경 변수 미생성
   - 값 변경 시 설정 파일 수정 PR 제출
4. **금전, 보안, 운영 결정 유지.** 아래 항목은 환경 변수로 유지
   - 수수료, 적립률
   - 운영자 자격 증명, MFA/JWT 키
   - 보존 기간, FX staleness
   - 커넥션 풀, Tomcat 용량
   - 검사 영업일/영업 시간대
5. **죽은 키의 수정 또는 삭제.** 문서, launch 가 약속하면 배선해 유지, 아무도 약속하지 않으면 삭제
6. **회귀 테스트 고정.** `ConfigEnvVarReachabilityTest` 가 compose `application` 환경 변수와 `.env.example` 키의 설정 키 도달 여부 검사

## 근거

`application.yml`, `compose.yaml`, `.env.example` 은 운영자가 환경마다 바꾸는 환경 변수의 약속. 그런데 Spring 의 환경 변수 relaxed binding 은 **점만 밑줄로** 변환. 설정 키에 하이픈이 있으면 환경 변수 이름이 그 키에 미도달

- `atlas.llm.base-url` ← `ATLAS_LLM_BASE_URL` 은 미도달(점 변환 결과가 `atlas.llm.base.url`)
- Spring 은 이때 조용히 무시. 기동 오류, 경고 0건

그래서 `application.yml` 의 `${KEY:기본값}` 매핑이 유일한 연결 지점. 매핑이 없으면 문서와 launch 파일이 약속한 키가 죽은 키로 전락. 2026-11-30 `8b7d47b7` 정적 대조에서 13개가 이 상태였고, 그중 `ATLAS_ACCOUNT_MFA_ENCRYPTION_KEY` 처럼 보안 기능을 끄는 키도 포함

### 확인한 근거와 수치

방법: 저장소 전체에서 `${ENV_KEY:...}` 형태의 사용처와 설정 키 사용처(`@Value`, `@ConditionalOnProperty`, `application*.yml` 키)를 모아 대조. 판정 기준은 "환경 변수 이름을 점만 밑줄로 바꾼 문자열과 실제 설정 키의 일치 여부, 또는 `${KEY:...}` 매핑 존재 여부"

| 죽은 키(문서/launch 약속) | 약속 위치 | 실제 설정 키 | 판정 |
|---|---|---|---|
| `ATLAS_LLM_BASE_URL` | `.env.example:44`, `README.md:80` | `atlas.llm.base-url` (`LlmConfiguration.java:24`) | yml 매핑 없음 → 무시 |
| `ATLAS_LLM_API_KEY` | `.env.example:46` | `atlas.llm.api-key` (`LlmConfiguration.java:25`) | yml 매핑 없음 → 무시 |
| `ATLAS_LLM_READ_TIMEOUT` | `.env.example:48`, `README.md:81` | `atlas.llm.read-timeout` (`LlmConfiguration.java:28`) | yml 매핑 없음 → 무시 |
| `ATLAS_ACCOUNT_MAIL_PUBLIC_BASE_URL` | `.env.example:34`, 운영 가이드 39행 | `atlas.account.mail.public-base-url` | yml 매핑 없음 → 무시 |
| `ATLAS_ACCOUNT_MFA_ENCRYPTION_KEY` | `.env.example:40`, 운영 가이드 39행 | `atlas.account.mfa.encryption-key` | yml 매핑 없음 → 무시(TOTP 등록 실패) |
| `ATLAS_ORDER_INVENTORY_RESERVATION_RECOVERY_POLL_INTERVAL` | `.env.example:18`, `load-tests/payment-failover/run.sh:217` | `atlas.order-inventory-reservation.recovery.poll-interval` | yml 값이 리터럴 `PT1S` → 무시 |
| `ATLAS_ORDER_INVENTORY_RESERVATION_RECOVERY_BATCH_SIZE` | `.env.example:20` | `atlas.order-inventory-reservation.recovery.batch-size` | yml 값이 리터럴 `100` → 무시 |

- `atlas.account.mail.public-base-url` 근거: `SmtpAccountEmailSender.java:18`
- `atlas.account.mfa.encryption-key` 근거: `AccountMfaSecretProtector.java:21`
- `atlas.order-inventory-reservation.recovery.poll-interval` 근거: `LocationRestockScheduler.java:42` 등 3곳

한편 어떤 문서와 launch 파일도 참조하지 않는 내부 스케줄과 배치 env 15개가 yml 에 잔존(예: `ATLAS_AUTH_THROTTLE_PURGE_INTERVAL`, `ATLAS_SETTLEMENT_BALANCE_CHECKPOINT_POLL_INTERVAL`). 이 값들은 환경마다 달라질 이유가 없고, 바꾸는 운영자도 부재

수치: 수정 전 `application.yml` 이 참조하는 환경 변수 이름 121개, `compose.yaml` 의 `application` 서비스 환경 변수 23개, `.env.example` 키 42개이고 수정 후 각각 119 / 23 / 42. 제거 16(중복 1 포함), 배선 13

## 결과

### 제거한 키 (16개)

| 키 | 위치 | 근거 |
|---|---|---|
| `server.address`(중복) | `application-observability.yml`(삭제) | `application.yml:2`와 같은 키, 같은 값 |
| `ATLAS_AUTH_THROTTLE_PURGE_BATCH_SIZE` | yml → `500` | 저장소 어디서도 참조 0건(정적 대조). 내부 purge 값 |
| `ATLAS_AUTH_THROTTLE_PURGE_INITIAL_DELAY` | yml → `PT5M` | 동일 |
| `ATLAS_AUTH_THROTTLE_PURGE_INTERVAL` | yml → `PT10M` | 동일 |
| `ATLAS_ACCOUNT_NOTIFICATION_INITIAL_DELAY` | yml → `PT1S` | 동일 |
| `ATLAS_ACCOUNT_NOTIFICATION_POLL_INTERVAL` | yml → `PT1S` | 동일 |
| `ATLAS_ACCOUNT_NOTIFICATION_BATCH_SIZE` | yml → `20` | 동일 |
| `ATLAS_ADMISSION_TOMBSTONE_PURGE_BATCH_SIZE` | yml → `500` | 동일(보존 기간 `..._RETENTION` 은 유지) |
| `ATLAS_ADMISSION_TOMBSTONE_PURGE_INITIAL_DELAY` | yml → `PT5M` | 동일 |
| `ATLAS_ADMISSION_TOMBSTONE_PURGE_INTERVAL` | yml → `PT10M` | 동일 |
| `ATLAS_PAYPAL_WEBHOOK_RETRY_POLL_INTERVAL` | yml → `PT1S` | 동일 |
| `ATLAS_PAYPAL_WEBHOOK_RETRY_INITIAL_DELAY` | yml → `PT1S` | 동일 |
| `ATLAS_SETTLEMENT_BALANCE_CHECKPOINT_INITIAL_DELAY` | yml → `PT30S` | 동일(켜기/끄기와 `safety-lag` 는 유지) |
| `ATLAS_SETTLEMENT_BALANCE_CHECKPOINT_POLL_INTERVAL` | yml → `PT10S` | 동일 |
| `ATLAS_SETTLEMENT_BALANCE_CHECKPOINT_BATCH_SIZE` | yml → `50000` | 동일 |
| `ATLAS_SETTLEMENT_BALANCE_CHECKPOINT_MAX_BATCHES_PER_RUN` | yml → `20` | 동일 |

- `server.address`: profile 파일이 base를 덮어쓰지 않고 같은 값을 한 번 더 동일 값 재선언

### 배선한 키 (13개, 키는 유지)

| 키 | yml 매핑 | 이유 |
|---|---|---|
| `ATLAS_LLM_BASE_URL` | `atlas.llm.base-url: ${ATLAS_LLM_BASE_URL:}` | 쇼핑 비서, 반품 검토 모델 endpoint 는 환경마다 상이 |
| `ATLAS_LLM_API_KEY` | `atlas.llm.api-key: ${ATLAS_LLM_API_KEY:}` | 비밀 값 |
| `ATLAS_LLM_READ_TIMEOUT` | `atlas.llm.read-timeout: ${ATLAS_LLM_READ_TIMEOUT:PT30S}` | 로컬 모델 첫 호출은 30 s 초과 |
| `ATLAS_ACCOUNT_MAIL_PUBLIC_BASE_URL` | `atlas.account.mail.public-base-url` | 메일 링크 기준 URL 은 배포마다 상이 |
| `ATLAS_ACCOUNT_MFA_ENCRYPTION_KEY` | `atlas.account.mfa.encryption-key: ${...:}` | 보안 키. 죽어 있으면 MFA 등록 실패 |
| `ATLAS_ORDER_INVENTORY_RESERVATION_RECOVERY_POLL_INTERVAL` | `recovery.poll-interval: ${...:PT1S}` | `load-tests/payment-failover/run.sh` 가 결제 failover 실험에서 0.5 s 로 하향 |
| `ATLAS_ORDER_INVENTORY_RESERVATION_RECOVERY_BATCH_SIZE` | `recovery.batch-size: ${...:100}` | 위와 같은 worker 묶음 크기 |
| `ATLAS_CHECKOUT_BUYER_LIMIT_OPEN_CHECKOUTS` | `atlas.checkout-buyer-limit.open-checkouts: ${...:1}` | 운영 가이드, compose 가 약속하는 미결 checkout 상한(ADR-0113) |
| `ATLAS_CHECKOUT_BUYER_LIMIT_RESERVED_UNITS` | `reserved-units: ${...:50}` | 위와 같은 상한의 예약 수량 합 |
| `ATLAS_CHECKOUT_BUYER_LIMIT_EXPIRED_HOLD_COOLDOWN` | `expired-hold-cooldown: ${...:PT30M}` | 위와 같은 쿨다운(ADR-0113 결정 6) |
| `ATLAS_CHECKOUT_BUYER_LIMIT_CANCELLED_HOLD_BUDGET` | `cancelled-hold-budget: ${...:PT5M}` | 취소 hold 예산(ADR-0115) |
| `ATLAS_CHECKOUT_BUYER_LIMIT_SKU_HOLD_BUDGET` | `sku-hold-budget: ${...:PT15M}` | SKU별 미결제 보유 예산(ADR-0117) |
| `ATLAS_CHECKOUT_BUYER_LIMIT_SKU_HOLD_BUDGET_WINDOW` | `sku-hold-budget-window: ${...:PT2H}` | 위 예산의 구간 |

- `ATLAS_ACCOUNT_MAIL_PUBLIC_BASE_URL` 매핑: `atlas.account.mail.public-base-url: ${...:http://localhost:8080}`

### 유지한 키와 이유

| 키 | 이유 |
|---|---|
| 정산 요율 상수 | 금전 |
| 운영자 자격 증명 4종 | 보안, 지급 자격 증명 |
| JWT 서명, 발급자 | 보안 |
| 보존 정책 상수 | 데이터 보존 정책 |
| Tomcat, DB, HTTP, FX | 용량, 타임아웃 운영 판단 |
| 반품 영업일, 시간대 | 영업일, 시간대 정책 |
| 잔액 체크포인트 스위치 | 끄고 켜는 운영 스위치와 지연 허용 |

- 정산 요율 상수: `ATLAS_SETTLEMENT_FEE_RATE_BPS`, `ATLAS_SETTLEMENT_RESERVE_RATE_BPS`
- 운영자 자격 증명:
  - `ATLAS_PAYMENT_RECOVERY_OPERATOR_USERNAME/PASSWORD`
  - `ATLAS_SETTLEMENT_REPORT_OPERATOR_*`, `ATLAS_SETTLEMENT_PAYOUT_OPERATOR_*`
  - `ATLAS_PAYPAL_PAYOUT_RECIPIENT_*`
- JWT 서명, 발급자: `ATLAS_JWT_SIGNING_SECRET`, `ATLAS_JWT_ALLOW_EPHEMERAL_KEY`, `ATLAS_JWT_ISSUER/AUDIENCE`
- 보존 정책 상수: `ATLAS_AUTH_THROTTLE_RETENTION`, `ATLAS_ADMISSION_TOMBSTONE_RETENTION`
- Tomcat / DB / HTTP / FX: `ATLAS_TOMCAT_*`, `ATLAS_DB_VALIDATION_TIMEOUT_MS`, `ATLAS_HTTP_*`, `ATLAS_PAYMENT_FX_*`
- 반품 영업일, 시간대: `ATLAS_ORDER_RETURN_INSPECTION_BUSINESS_DAYS`, `ATLAS_ORDER_RETURN_BUSINESS_ZONE`
- 잔액 체크포인트 스위치: `ATLAS_SETTLEMENT_BALANCE_CHECKPOINT_ENABLED`, `..._SAFETY_LAG`

## 대안

| 대안 | 판단 |
|---|---|
| **하이픈 있는 설정 키를 전부 하이픈 없는 이름으로 개명** | 코드, 테스트, 문서를 넓게 건드려 위험 우위 |
| **죽은 키를 문서에서만 지우기** | `load-tests/payment-failover/run.sh` 와 compose 는 계속 값을 넘기고 효과 0건. 테스트로 고정하지 않으면 재발 |
| **내부 스케줄 값도 env 로 유지** | 아무도 바꾸지 않는 값이 설정 표면을 넓히고, "바꿀 수 있다"는 잘못된 신호 제공 |

- 개명 대안: yml 매핑은 저장소가 이미 쓰는 방식(`webhook-retry` 주석)

## 재검토 조건

- 새 설정 키가 하이픈을 포함하면 `ConfigEnvVarReachabilityTest` 가 실패. 이때는 `${KEY:기본값}` 매핑 병행 추가
- 내부 상수를 운영에서 바꿔야 하는 근거(장애, 측정)가 생기면 그때 env 키와 yml 매핑 병행 추가와 이 ADR 갱신

## 참고 자료

- Spring Framework, `SystemEnvironmentPropertySource` (점→밑줄 변환만 수행)
- Spring Boot, [Externalized Configuration — relaxed binding](https://docs.spring.io/spring-boot/reference/features/external-config.html)
- 저장소 `application.yml` 의 `webhook-retry` 주석(같은 문제를 먼저 고친 사례)

## 정정

- 정정: `run.sh` 중 poll interval을 `PT0.5S`로 낮추는 파일은 `load-tests/payment-failover/run.sh` 하나
