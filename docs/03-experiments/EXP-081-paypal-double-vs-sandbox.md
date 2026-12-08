# EXP-081: PayPal 대역과 실제 Sandbox 규칙 비교

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

**상태:** 탐색 실험과 수정

**관측 형태:** Sandbox API 직접 호출, 앱 전체 흐름 end-to-end 아님

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | 108 requests; 24 orders; 4 approved |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Sandbox probe; no load |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- 근거 대상: 결제 결과 불명 복구 테스트([EXP-068](EXP-068-stage-evidence-map.md) 5단계)의 `MockWebServer` 대역(`PayPalIntegrationTestSupport`)
- 비교 대상: 대역의 상태 코드, 필드 모양, 오류 본문, 재전송 규칙 대 실제 PayPal Sandbox
- 판단 대상: 차이 존재 시 위험한 쪽
- 실행 형태: 애플리케이션 미경유, Sandbox API 직접 호출
  - 운영 클라이언트 `PayPalRestClient`: 실제 Sandbox 1회 호출, 응답 기록 재생으로 별도 확인
- 범위 제외: 주문, 정산, worker, 실제 webhook 전달의 end-to-end 확인
- 날짜: 2026-11-25
- 관련 기록: [EXP-050](EXP-050-toxiproxy-postgres-fault-probe.md)(같은 Sandbox capture 응답 유실 3건), [EXP-073](EXP-073-paypal-sandbox-payouts-response-shapes.md)(지급 쪽 대조), [D-139](../00-governance/decision-log.md)

## 배경

- [EXP-068](EXP-068-stage-evidence-map.md) 기록: 대역 응답 규칙과 실제 Sandbox 비교 미실시
- `paypal-sandbox-contract.yml` 확인 범위: 주문 생성과 조회만 실제 Sandbox
- 대역 관대성 위험 1: "응답 유실 시 같은 Request-Id 재전송 안전" 주장이 대역에서만 참
- 대역 관대성 위험 2: "미지 ID는 오류" 주장이 대역에서만 참

## 환경과 방법

- 대상 host: `api-m.sandbox.paypal.com` 단일, 타 host 스크립트 중단, Live endpoint 0회
- 자격 증명: git 제외 `.env로컬 산출물`, 프로세스 내부 읽기 전용, 출력 0회
- 구매자 승인: Sandbox 구매자 계정, headless Chromium(Playwright) 클릭, EXP-050과 같은 화면 순서, 사람 개입 0회
- 기존 표본: HTTP requests n=108(스크립트 6회), 주문 생성 n=24(재전송 포함), 구매자 승인 주문 n=4
  - 승인 주문 4건 경로: authorize, capture, refund, void
  - 운영 Java 클라이언트 잘못된 자격 증명 토큰 요청 n=1
- 최초 비교: 조건별 n=1, 반복 관측은 아래 `EXP-105 종결 결과` 절에 별도 집계, 기존 수치는 최초 관측으로 보존
- 기록: 응답 본문 로컬 보관, 저장소에는 식별자/구매자/판매자 정보/`debug_id`/링크 치환 18건만
  - 경로: `atlas-payment/src/test/resources/paypal-sandbox/responses.json`
- 치환 검사: 원본 ID/이메일 문자열 잔존 0건, 스크립트 검사
- 하네스: Python 요청 스크립트/Node 승인 스크립트, 저장소 미포함(자격 증명/로컬 `.env로컬 산출물` 의존), 재현 방식 EXP-073과 동일
- 응답 지연: 지표 제외, 공유 호스트 부하와 Sandbox 처리 시간 분리 불가, 속도 결론 0건
  - 재측정 조건: 아래 종결 결과의 confounder 항목

## ATLAS 호출 PayPal endpoint

| 번호 | 호출 | 코드 |
| --- | --- | --- |
| 1 | `POST /v1/oauth2/token` | Spring OAuth2 client_credentials(`PayPalOAuth2ClientConfiguration`) |
| 2 | `POST /v2/checkout/orders` | `PayPalRestClient.createOrder` |
| 3 | `GET /v2/checkout/orders/{id}` | `getOrder` |
| 4 | `POST /v2/checkout/orders/{id}/authorize` | `authorizeOrder` |
| 5 | `POST /v2/payments/authorizations/{id}/capture` | `captureAuthorization` |
| 6 | `POST /v2/payments/authorizations/{id}/void` | `voidAuthorization` |
| 7 | `POST /v2/payments/captures/{id}/refund` | `refundCapture` |
| 8 | `GET /v2/payments/refunds/{id}` | `getRefund` |
| 9 | `POST /v1/notifications/verify-webhook-signature` | `verifyWebhook` |

- 지급 endpoint(`/v1/payments/payouts`): [EXP-073](EXP-073-paypal-sandbox-payouts-response-shapes.md) 범위
- 대역 제공 경로: 1~9번과 운영 미호출 `POST /v2/checkout/orders/{id}/capture`
- 대역 미지 경로 응답: `404 {"error":"unexpected local PayPal path"}`

## 결과: 실제 Sandbox와 대역 차이

- 위험: 대역이 실제와 달라 테스트가 거짓 확신을 주는 경로
- 무해: 운영 코드가 그 차이를 미독취

| 번호 | 경우 | 실제 Sandbox(n=1) | 대역(변경 전) | 판정 | 조치 |
| --- | --- | --- | --- | --- | --- |
| 1 | 토큰 발급 성공 | 200, `access_token`, `app_id`, `expires_in`, `nonce`, `scope`, `token_type` | 200, 3개 필드 | 무해 | 미실시 |
| 2 | 토큰 발급 실패(잘못된 secret) | 401 `{error: invalid_client, error_description}` | 부재 | **위험(운영 결함)** | 어긋남 1 |
| 3 | 잘못된 Bearer 토큰 | 401 `{error: invalid_token, error_description}` | 부재 | 위험(2와 같은 경로) | 2와 동일 |
| 4 | 주문 생성(ATLAS 본문) | **200**, `status=PAYER_ACTION_REQUIRED`, `links=[self, payer-action]`, `payment_source` | 200, `CREATED`+`approve` | 위험(낮음) | 대역 기본값 정합 |
| 5 | 주문 생성(`payment_source` 없음) | 201, `status=CREATED`, `links=[self, approve, update, authorize]` | 해당 0건 | 무해 | 미실시 |
| 6 | 같은 `PayPal-Request-Id` 생성 재전송 | 200, 같은 주문 ID | 호출마다 새 ID | **위험** | Request-Id 재생 |
| 7 | Request-Id 60자 | 201 수락 | 해당 0건 | 무해 | 미실시 |
| 8 | 잘못된 금액/통화 | 422/400 계열, 201 2건, 415 | 부재 | 무해 | 미실시 |
| 9 | 주문 조회(승인 전후) | 200 `PAYER_ACTION_REQUIRED`→`APPROVED`(`payer`) | 200, 부분집합 | 무해 | 미실시 |
| 10 | 미지 주문 ID 조회 | **404** `{name: RESOURCE_NOT_FOUND, message, debug_id, details[{issue: INVALID_RESOURCE_ID, description}], links[]}` | 200 `APPROVED`, 0.00 USD | **위험** | 404/실제 본문 |
| 11 | 승인 전 authorize | 422 `ORDER_NOT_APPROVED` | 항상 성공 | 위험(낮음) | 미실시 |
| 12 | authorize 성공 | **201**, `status=COMPLETED`, `purchase_units[].payments.authorizations[]{id,status=CREATED,amount,expiration_time}` | 200, 같은 핵심 필드 | 무해 | 미실시 |
| 13 | 같은 Request-Id authorize 재전송 | 200, 같은 authorization ID | 새 ID | **위험** | Request-Id 재생 |
| 14 | 다른 Request-Id 두 번째 authorize | 422 `ORDER_ALREADY_AUTHORIZED` | 두 번째 성공 | **위험** | 422 |
| 15 | authorize 뒤 주문 조회 | 200, `COMPLETED`, `authorizations[0].status=CREATED` | 임의 ID `AUTH-<주문 ID>` | 위험(낮음) | 발급 ID 반환 |
| 16 | capture 성공(`Prefer: return=representation`) | 201, `id, status, amount, final_capture, seller_receivable_breakdown, ...` | 200, `id, status, amount` | 무해 | 미실시 |
| 17 | capture 성공(`Prefer` 없음) | 201, `id, status, links`만(금액 부재) | 같은 모양 | 일치 | 미실시 |
| 18 | 같은 Request-Id capture 재전송 | 200, 같은 capture ID | 같은 ID | 일치 | 미실시 |
| 19 | 다른 Request-Id 두 번째 capture(전액 뒤) | 422 `AUTHORIZATION_ALREADY_CAPTURED` | 두 번째 성공 | **위험** | 422 |
| 20 | capture 뒤 주문 조회 | 200, `authorizations[0].status=CAPTURED`, `captures[0]{id,status,amount}` | `captures[]`만 | 위험(낮음) | `authorizations[]` 추가 |
| 21 | 승인 금액 초과/통화 불일치 capture | 422 `MAX_CAPTURE_AMOUNT_EXCEEDED`, `AUTH_CAPTURE_CURRENCY_MISMATCH` | 항상 성공 | 무해 | 미실시 |
| 22 | void | **204** 본문 부재, 같은 Request-Id 재전송도 204 | 200 JSON | 무해 | 미실시 |
| 23 | void 재시도, 이후 capture | 422 `PREVIOUSLY_VOIDED`, `AUTHORIZATION_VOIDED`, `authorizations[0].status=VOIDED`, `COMPLETED` | 항상 성공 | 위험(낮음) | 미지 승인 404 |
| 24 | refund 성공 | 201, `id, status, amount, seller_payable_breakdown, ...` | 같은 핵심 필드 | 일치 | 미실시 |
| 25 | 같은 Request-Id refund 재전송 | 200, 같은 refund ID | 같은 ID | 일치 | 미실시 |
| 26 | 환불 누계/통화/전액 뒤 | 422 `REFUND_AMOUNT_EXCEEDED`, `REFUND_CAPTURE_CURRENCY_MISMATCH`, `CAPTURE_FULLY_REFUNDED` | 항상 성공 | **위험** | 누계 검사 |
| 27 | 미지 capture ID 환불 | 404 `RESOURCE_NOT_FOUND` | 200 `COMPLETED`, 0.00 | **위험** | 404 |
| 28 | refund 조회 | 200, `amount` 항상 포함 | 미지 ID도 `COMPLETED` | **위험** | 404 |
| 29 | 미지 승인/capture 조회/void/capture | 404 `RESOURCE_NOT_FOUND` | 200 | **위험** | 404(capture, void) |
| 30 | webhook 가짜 서명 계열 | 200 `{verification_status: FAILURE}` | 200 `SUCCESS` | 무해 | 미실시 |
| 31 | webhook 서명 빈 문자열/null | **400** `INVALID_REQUEST`·`VALIDATION_ERROR` | 부재 | **위험(운영 결함)** | 어긋남 2 |
| 32 | webhook `webhook_event` 누락/비 객체 | 400 `VALIDATION_ERROR`·`MALFORMED_REQUEST_JSON` | 부재 | 무해 | 미실시 |

### 행별 관측 상세

- 1번 필드 1: `access_token`, `app_id`, `expires_in`
- 1번 필드 2: `nonce`, `scope`, `token_type`
- 4번: links `[self, payer-action]`, `payment_source` 포함. 운영은 두 형태 모두 처리, 기본값이 실제 경로 아님
- 5번: links `[self, approve, update, authorize]`, ATLAS는 항상 `payment_source` 전송
- 6번: 본문 금액 1.00 대 2.00 차이에도 최초 주문 반환, 오류 0건
- 7번: 운영 검증이 38자 초과 선거절, 실제보다 엄격
- 8번 관측 상세:
  - 422: `DECIMALS_NOT_SUPPORTED`(XXX, JPY 소수), `CURRENCY_NOT_SUPPORTED`(KRW)
  - 422: `CANNOT_BE_ZERO_OR_NEGATIVE`, `DECIMAL_PRECISION`
  - 400: `INVALID_PARAMETER_SYNTAX`(`abc`), `MISSING_REQUIRED_PARAMETER`
  - 소문자 `usd`/숫자형 value: **201 수락**
  - 본문 없는 POST: 415
  - ATLAS: USD 최소 단위 정수에서 금액 문자열 생성
- 10번: 본문 `{name, message, debug_id, details[{issue: INVALID_RESOURCE_ID, description}], links[]}`
  - ID 형식 무관: 17자, `ORDER-<uuid>`, 1자
- 11번: 구매자 승인 상태기계 미구현, 아래 "대역이 모르는 것"
- 12번: `purchase_units[].payments.authorizations[]{id,status=CREATED,amount,expiration_time}`
- 15번: authorize가 준 ID와 다른 임의 ID 반환
- 16번: `id, status, amount, final_capture, seller_receivable_breakdown, ...`
- 17번: `id, status, links`만, 운영 코드 `Prefer` 전송 이유와 동일
- 20번: `captures[0]{id,status,amount}`, 부분 환불 뒤 `captures[0].status=PARTIALLY_REFUNDED`, `refunds[]` 추가
- 21번: `MAX_CAPTURE_AMOUNT_EXCEEDED`, `AUTH_CAPTURE_CURRENCY_MISMATCH`, 운영은 승인 금액만 capture
- 22번: 같은 Request-Id 재전송도 204
  - 운영은 본문 미독취
- 23번: `PREVIOUSLY_VOIDED`, `AUTHORIZATION_VOIDED`, capture 뒤 void 422 `PREVIOUSLY_CAPTURED`
  - void 뒤 주문: `authorizations[0].status=VOIDED`, 주문 `COMPLETED`
- 24번: 표현 본문 `id, status, amount, seller_payable_breakdown, ...`, `Prefer` 없으면 `id, status, links`
- 25번: 금액 변경에도 같은 refund
- 26번: `REFUND_AMOUNT_EXCEEDED`, `REFUND_CAPTURE_CURRENCY_MISMATCH`, `CAPTURE_FULLY_REFUNDED`
  - 초과 환불 버그가 있어도 테스트 통과
- 30번: 형식 맞는 가짜 서명, 잘못된 `webhook_id`, 이상한 `auth_algo`, 비 PayPal `cert_url`
  - 큐로 `FAILURE` 생성 경로
- 31번: 공백만 있는 서명 값은 설계상 제외(입력 경계를 빈 문자열·null 두 가지로 한정, 공백 변형은 미포함)
- 31번 상세: 빈 문자열 400 `INVALID_REQUEST`, null 400 `VALIDATION_ERROR`
- 32번: 운영은 원문을 JSON으로 먼저 파싱, `webhook_event` 누락 400 `VALIDATION_ERROR`, 비 객체 400 `MALFORMED_REQUEST_JSON`

## 운영 코드의 어긋남 1: 토큰 실패 래핑 부재

- `PayPalRestClient.api()`: `RestClientException`만 `PayPalUnavailableException`으로 래핑
- Spring Security 토큰 발급 실패 예외: `ClientAuthorizationException`, `RestClientException` 아님
- 실측: 잘못된 client 자격 증명 + 실제 Sandbox token endpoint n=1, 미래핑 예외 노출
- 로컬 서버 401, 500, 200(`access_token` 없음): n=3, 같은 결과
- 코드 경로: 결제 서비스는 `PAYMENT_PROVIDER_UNAVAILABLE`만 UNKNOWN으로 흡수, 이 예외는 UNKNOWN 처리 우회
- `PayPalRestClientFailureTest` 기록: 미래핑 예외의 HTTP 500 누출 위험
- **결정:** API/token 예외 경계까지만 다루고 전체 checkout end-to-end는 범위 밖
- 대안: `PayPalRestClientFailureTest` n=5 wrapper 검증, 기존 recovery 통합 테스트
- 재검토 조건: OAuth 토큰 발급 경로 변경 또는 앱 레벨 동일 실패 재현

## 운영 코드의 어긋남 2: 빈 서명 헤더와 503

- 현재 동작: webhook 컨트롤러는 서명 헤더 5개 존재만 확인(빈 값 포함), 클라이언트는 그대로 PayPal 전송
- 실제 PayPal: 빈 값 400(위 31번)
- 결과: 모든 `RestClientException`이 장애 예외, 위조 요청이 "서명 무효" 대신 503
  - 요청마다 PayPal 호출
- 수정: 서명 필드 빈 값이면 PayPal 미호출, 검증 실패로 종료
- 기존 처리: 호출 후 검증 실패(`FAILURE`)는 이미 서명 무효 처리 완료

## 당시 바꾸지 않은 것: 4xx도 UNKNOWN

- 시점: EXP-081 초기 구현 상태 기록
- 당시 동작: 실제 404/422를 장애 예외로 래핑, 결제 시도 UNKNOWN, 복구 worker 최대 8회 재시도
  - 재시도 상한 설정: `atlas.payment.recovery.max-attempts` 기본값
  - 8회 후 운영자 검토 이관
- 즉시 replay 응답: 13, 18, 25번 모두 같음, 보존 기간은 별개
- 후속 변경: [EXP-088](EXP-088-paypal-definitive-rejection-and-authorization-expiry.md), [ADR-0079](../02-decisions/adr/ADR-0079-paypal-definitive-rejection-and-authorization-expiry.md)
  - 증거 있는 일부 issue만 확정 분류, 나머지 4xx는 UNKNOWN 유지(아래 종결 claims 표)

## 고친 것

- 대상 코드: `PayPalRestClient` 운영 클라이언트, 작은 수정 2건, 둘 다 위 실측 근거
  - `PayPalRestClient.api()`: `OAuth2AuthorizationException`도 `PayPalUnavailableException`으로 래핑
  - `PayPalRestClient.verifyWebhook`: 서명 필드 빈 값이면 PayPal 미호출, `verified=false`
- 테스트/대역:
  - `PayPalSandboxResponseReplayTest`(atlas-payment, 10건): 실제 응답을 로컬 HTTP 서버로 재생
  - 재생 대상 클라이언트: `PayPalRestClient`, 읽기 필드/상태 고정
    - 포함 1: 승인 전후, authorize 뒤, capture 뒤, 부분 환불 뒤 조회
    - 포함 2: 표현형/최소형 응답, 가짜 서명 `FAILURE`, 404/422/400 예외 처리 6건
    - 4xx 후속 변경: EXP-088/ADR-0079 기록
  - `PayPalRestClientFailureTest`(2건 추가): 토큰 실패 래핑, 빈 서명 헤더가 닫힌 포트에서도 호출 없이 검증 실패
  - `PayPalIntegrationTestSupport`: Request-Id 재생, 미지 ID 404, 중복 authorize/capture 422, 환불 누계 검사
    - 생성 재생/authorize 재생, 초과/전액 환불 뒤 검사 포함
    - 기본 생성 응답 `PAYER_ACTION_REQUIRED`/`payer-action`, capture 뒤 `authorizations[]` CAPTURED 추가
  - `PayPalDoubleContractTest`(atlas-application, n=3): Spring context 없이 대역 규칙 고정
  - `.github/workflows/paypal-sandbox-contract.yml`: 6번 단계 "미지 주문 ID 조회 → 404 `RESOURCE_NOT_FOUND`" 추가
    - 비용: GET 1회, 결정적, 대역 의존 가정 1건 실측 확인
    - 트리거: `workflow_dispatch`(수동)만, PR 이벤트 0건, 포크 PR secret 수신 0건
    - secret 부재 시 전체 skip, 필수 검사 3개(`Markdown lint`, `PR checklist`, `Java 25 and PostgreSQL integration checks`)와 무관
    - `run` 스크립트째 실제 Sandbox 1회 실행, 1~6번 통과, GitHub Actions 실행 0회

## 성공 기준별 확인 정도

| 확인 | 방법 | 결과 |
| --- | --- | --- |
| 운영 수정 2건, 변경 전 실패 | 수정만 되돌리고 `PayPalRestClientFailureTest` | n=5 중 새 n=2건 실패 |
| 변경 후 통과 | `./gradlew :atlas-payment:test --tests '*PayPalSandboxResponseReplayTest' --tests '*PayPalRestClientFailureTest'` | n=15 tests(10건+5건) 통과 |
| 대역 변경, 기존 통합 테스트 무손상 | `./gradlew :atlas-application:test --tests ...`(상속 35개 클래스) | n=238 tests, 실패 0, skip 0(1회) |
| 대역의 실제 규칙 준수 | 대역만 되돌리고 `PayPalDoubleContractTest` | 변경 전 3건 실패, 변경 후 3건 통과 |
| Checkstyle, `-Xlint:all -Werror` | `compileJava compileTestJava checkstyleMain checkstyleTest` | 통과 |
| 워크플로 6번 단계 | `.github/workflows/paypal-sandbox-contract.yml` `run` 스크립트 실제 Sandbox 1회 | 1~6번 통과 |

- 실패한 새 테스트: `oauthTokenFailureIsProviderUnavailable`, `blankWebhookSignatureIsRejectedWithoutCallingPayPal`
- 대역 변경 전 3건 실패 내용: 생성 재전송 새 주문 ID, 미지 ID 200, 두 번째 authorize 200
- 워크플로 6번: `GITHUB_STEP_SUMMARY`는 Actions 밖이라 0건

## 대역 변경의 영향

- 대역 변경 뒤 기존 통합 테스트 n=238(35개 클래스) 통과
- 상속 대역: `PayPalIntegrationTestSupport` 35개 클래스
- 당시 238건 범위: 미지 ID, 중복 authorize/capture, 초과 환불 경로는 설계상 제외(이후 `PayPalDoubleContractTest` 3건이 고정)
- 이후 `PayPalDoubleContractTest` 3건이 해당 경로 명시 고정
- 경로별 테스트 매핑: 아래 `EXP-105 종결 결과` claims 표
- 전체 `clean check`: PR 본문 별도 기록

## 롤백 재현 결과

- 문서 변경 전부의 diff를 별도 scratch worktree에 1회 적용, reverse-apply(n=1 round-trip)
- 적용 단계: `git apply --check "$PATCH"`, `git apply "$PATCH"` 통과, `cmp "$SRC" "$DST"` 수정본 2개 일치
- 복구 단계: `git apply -R "$PATCH"`, `git diff --exit-code -- "$REL"` exit 0, `cmp <(git show "HEAD:$REL") "$DST"` exit 0
- 종료 상태: scratch worktree clean, stage/commit 0건
- 한계: 문서 적용/복구만 확인, 애플리케이션 동작 검증 아님

## EXP-105 종결 결과

- 재실행 표기: Sandbox 호출 결과(구매자 흐름 probe, mock 오류 코드 n=3, 429 후보 이름)는 이전 에이전트 같은 날 실행/보고 값
- 이어받은 에이전트: Sandbox 호출 재실행 0회, local-only(이전 에이전트 보고)
- 직접 확인 항목: 외부 차단 문장의 "입력/V1 동작" 기재 여부, 금지 낱말 잔존 여부

### 실행 범위와 재현 명령

- 실행일: 2026-11-26
- 호출 host: `https://api-m.sandbox.paypal.com` 단일
- 자격 증명: 저장소 밖 `.env로컬 산출물`, 프로세스 내부 읽기, 출력 0회
- 집계 항목 1: `status`, `name`, `details[0].issue`
- 집계 항목 2: `details[].issue`, JSON 최상위 키
- 문서 미기재: 응답 본문, credentials, account/order/authorization/capture/refund IDs
- 도구: Node.js `v26.13.1`, 기존 Playwright `1.64.0`, 신규 설치 0건, harness/workflow 수정 0건
- 재사용 제외: `load-tests/paypal-real-fault/real-flow.mjs`(앱/DB/Toxiproxy 통합 장애 runner)
- 호출 모양: ATLAS식 `POST /v2/checkout/orders` 본문, 실제 buyer approval, Payments v2 authorize/capture/refund
- 실행 위치: 저장소 밖 임시 디렉터리, `node <script>` 명령
- 스크립트: 일회성 raw probe, 저장소 커밋 0건
- 명령 인자/환경변수 override: 0건, 자격 증명/buyer 입력은 `.env로컬 산출물`

| 범위 | 실행 명령 | 실행 수 |
| --- | --- | ---: |
| 비브라우저 반복, 검증 오류, webhook 형식 | `node probeA.mjs` | 각 조건 n=5 |
| mock 오류, 실제 승인 후 authorize/capture/refund | `node probeB2.mjs` | mock 코드별 n=3 |
| PENDING/DENIED 이름 mock, 60자 Request-Id | `node probeStatus.mjs` | 이름/endpoint n=3, Request-Id n=5 |
| 구매자 취소 | `node probeCcancel.mjs` | n=3 |
| 호스트 교란 요인 | `uptime` | probe batch 전후 |

### 반복 셀과 상태 코드

| 조건 | 반복과 결과 | 안정성 |
| --- | --- | --- |
| ATLAS 형식 주문 생성 | n=5, 200 `PAYER_ACTION_REQUIRED` | 변이 0 |
| 같은 Request-Id 생성 재생, 1.00→2.00 | n=5, 200, 최초 주문 ID 동일 | 변이 0 |
| `payment_source` 없는 생성 | n=5, 201 `CREATED` | 변이 0 |
| 미지 주문 ID GET(17자, `ORDER-UUID`, 1자) | 각 n=5(총 15), 404 `RESOURCE_NOT_FOUND` | 변이 0 |
| 미지 authorization GET/capture/void, capture 환불, refund GET | 각 n=5, 404 `RESOURCE_NOT_FOUND`/`INVALID_RESOURCE_ID` | 변이 0 |
| 미승인 authorize/주문 capture | 각각 n=5, 422 `ORDER_NOT_APPROVED`/`ACTION_DOES_NOT_MATCH_INTENT` | 변이 0 |
| 금액 검증 | 각 n=5, 422 4종/400 2종/415, `usd` 201 | 변이 0 |
| 정확히 60자 Request-Id | n=5, 201 `CREATED` | 변이 0 |
| webhook fake/빈/null 서명, event 누락 | 각 n=5: 200 `FAILURE`, 400 3종 | 변이 0 |
| 승인 뒤 authorize/Request-Id 재생 | 각각 n=3: 201 `COMPLETED`, 200 `COMPLETED` | 변이 0 |
| capture/Request-Id 재생 | 각각 n=3: 201 `COMPLETED`, 200 `COMPLETED` | 변이 0 |
| 환불/Request-Id 재생 | 각각 n=3: 201 `COMPLETED`, 200 `COMPLETED` | 변이 0 |
| 환불 한도 초과 | n=3, 422 `REFUND_AMOUNT_EXCEEDED` | 변이 0 |

- 생성 응답 키: `id,links,payment_source,status`, 재생 응답에는 금액 필드 0건
- `payment_source` 없는 생성: 201 `CREATED`, 키 `id,links,status`
- 생성 재생 키: `id,links,status`, 금액 필드 0건
- 미지 주문 GET: `details[0].issue=INVALID_RESOURCE_ID`, keys `debug_id,details,links,message,name`, 최초 EXP-081 셀 재현 no-change control
- 금액 검증 상세:
  - KRW 422 `CURRENCY_NOT_SUPPORTED`, JPY 소수 422 `DECIMALS_NOT_SUPPORTED`
  - 0/음수 422 `CANNOT_BE_ZERO_OR_NEGATIVE`, 소수 3자리 422 `DECIMAL_PRECISION`
  - `abc` 400 `INVALID_PARAMETER_SYNTAX`, amount 누락 400 `MISSING_REQUIRED_PARAMETER`
  - 본문 없는 POST 415 `UNSUPPORTED_MEDIA_TYPE`
  - 오류 keys `debug_id,details,links,message,name`, 수락 keys `id,links,status`
- webhook keyset 순서: `{verification_status}`, `{debug_id,details,links,message,name}`, `{debug_id,details,information_link,links,message,name}`
- authorize 응답 키: `id,links,payer,payment_source,purchase_units,status`
- capture 응답 키: `amount,create_time,custom_id,final_capture,id,links,seller_protection,seller_receivable_breakdown,status,update_time`
- 환불 응답 키: `amount,create_time,custom_id,id,links,seller_payable_breakdown,status,update_time`
- 환불 한도 초과 키: `debug_id,details,links,message,name`
- 반복 조건: 같은 날 같은 Sandbox 앱, 순차 실행
- `n=5` 변이 0: 독립 반복 5회뿐, rule-of-three 95% 상한 약 60%, `n=3` 상한 100%, 일반 안정성 보증 아님
- 기존 수치/새 반복 수치 합산: 0건

### 구매자 경로와 negative-testing 헤더

| 조건 | n과 결과 | ATLAS에 미치는 사실 |
| --- | --- | --- |
| PayPal 구매자 로그인, 승인 positive control | 서로 다른 주문 n=3, 승인 뒤 GET 200 `APPROVED` | 승인 화면/buyer 자격 증명 작동 |
| 구매자 취소 링크 클릭 후 복귀 | n=3, `cancel-link` 클릭 → cancel URL 요청 3/3 | 취소 뒤 order는 `PAYER_ACTION_REQUIRED` 유지 |
| authorize mock 3종 | 각 n=3, 422 `UNPROCESSABLE_ENTITY` | mock 뒤 GET 3/3 `APPROVED` |
| capture mock 2종(403) | 각 n=3, 403, 본문 부재 | error keyset 0건, authorization 3/3 `CREATED` |
| capture mock `TRANSACTION_REFUSED`/`AUTHORIZATION_EXPIRED` | 각 n=3, 422 `UNPROCESSABLE_ENTITY` | 실제 만료 아님, authorization 3/3 `CREATED` |
| `INTERNAL_SERVER_ERROR` mock | 생성/authorize/capture/refund 각 n=3, 500 | endpoint별 keyset 변이 0, 5xx mock 작동 |
| PENDING/DENIED 상태 이름 mock | 이름/endpoint n=3, 403, 본문 부재 | 상태 생성 실패, mock 뒤 authorize 201 `CREATED` |
| 429 대용 mock 이름 4종 | 각 n=3, 403, 본문 없음, 429 0/12 | rate-limit/5xx mock 아님 |
| no-mock positive control | authorize/capture/환불 각 n=3 201 `COMPLETED`, replay 각 n=3 200 | mock 외 정상 경로 완료 |

- 취소 probe: 외부 callback을 앱에 미전달, 브라우저에서 204로 가로채기
  - 취소 뒤 GET 키: `create_time,id,intent,links,payment_source,purchase_units,status`, 이후 authorize 422 `ORDER_NOT_APPROVED`
  - ATLAS 취소 시 provider order 자동 `CANCELLED` 가정 배제
- authorize mock 이름: `INSTRUMENT_DECLINED`, `PAYER_ACTION_REQUIRED`, `TRANSACTION_REFUSED`, no-mock authorize 3/3 201 `COMPLETED`
- capture mock 이름: `INSTRUMENT_DECLINED`, `PAYER_ACTION_REQUIRED`
- authorize mock 상세: `INSTRUMENT_DECLINED` 422 n=3, capture 403 n=3
- capture 만료 이름: `TRANSACTION_REFUSED`, `AUTHORIZATION_EXPIRED`, 실제 만료 관측 0건
- 상태 이름 mock: `PENDING`, `DENIED`를 authorize/capture에 각 n=3 전달
- 5xx 통제: `INTERNAL_SERVER_ERROR` 생성/authorize/capture/refund 각 n=3
- authorize mock keyset: `debug_id,details,links,message,name`
- capture mock keyset: `debug_id,details,links,message,name`
- 미승인 authorize: 422 `ORDER_NOT_APPROVED`, 주문 전체 배송 게이트 확인
- 5xx 키: 생성/authorize `{message,name}`, capture/refund `{links,message,name}`, 문서화된 5xx error mock이며 negative control 아님
- 429 후보 이름: `RATE_LIMIT_REACHED`, `TOO_MANY_REQUESTS`, `SERVICE_UNAVAILABLE`, `GATEWAY_TIMEOUT`
- 429 대용 재확인: `RATE_LIMIT_REACHED`, `TOO_MANY_REQUESTS`, `SERVICE_UNAVAILABLE`, `GATEWAY_TIMEOUT` 각 n=3 403
- 공식 negative-testing 문서: `mock_application_codes`는 시험할 오류 코드와 일치 필수([PayPal 문서](https://developer.paypal.com/negative-testing/request-headers.md))
- Orders 오류 페이지 확인: `INTERNAL_SERVER_ERROR`만 존재, `RATE_LIMIT_REACHED`/`TOO_MANY_REQUESTS`/`429` 문자열 검색 0건
- 미등록 이름 403 응답을 429/5xx로 해석하는 판단: 배제

### 기존 관측과 남은 경계 종결 분류

| 주장 | 증거와 terminal 결과 | confidence |
| --- | --- | --- |
| 실제 webhook `SUCCESS` 모양 | EXP-094 H7: 실제 webhook 이벤트 11건 모두 서명 검증 `SUCCESS` 11/11, 변조 본문 `FAILURE` 11/11 | confirmed |
| 실제 응답 유실/지연 | EXP-050: response-loss n=3, 12초 지연 n=3 | local-only |
| 5xx 생성 | 이 문서 `INTERNAL_SERVER_ERROR` mock 4 endpoint 각 n=3, 500 | confirmed |
| 429 생성 | 후보 4개 이름 각 n=3, 403 빈 본문 | external-blocked (with proof) |
| 구매자 취소 | cancel link n=3, GET 3/3 `PAYER_ACTION_REQUIRED` | confirmed |
| 실제 구매자 결제수단 거절 | authorize mock 422 n=3, capture mock 403 n=3 | external-blocked (with proof) |
| 실제 buyer-side `PENDING`/`DENIED` | 상태 이름 mock n=3, 전부 403 빈 본문 | external-blocked (with proof) |
| 실제 authorization 만료 | EXP-094 H6 mock n=2, 직후 `CREATED`, expiry 29일 | external-blocked (with proof) |
| 여러 번의 partial capture | EXP-094 H4: partial→void→replay n=1, 동시 n=3 | decided |
| PayPal 통화 환산 | `PayPalRestClient.createOrder` 65–72행, `purchase_units.amount`에 `amount`/`currency` 그대로 전달 | decided |
| Request-Id replay 보존 기간 | 즉시 replay 200, 생성 n=5, authorize/capture/refund 각 n=3 | decided |
| 200/201 | create 최초/재생 200/200, `payment_source` 없는 create 201 | confirmed |
| 238개 기존 테스트 gap | n=238/35개 클래스, 미지 ID/중복 write/초과 환불 경로는 설계상 제외(EXP-105 종결에서 3건 고정) | local-only |
| 4xx의 UNKNOWN 분류 | EXP-081 당시 4xx 전부 UNKNOWN, 이후 일부 issue 확정 분류 | local-only |
| 짧은 expiry 외 규칙/Payouts | KRW 422 반복 확인, Payouts는 EXP-073 범위 | decided |
| Live 동등성 | Sandbox host만 호출, Live 응답 비교 0건 | external-blocked (with proof) |
| browser buyer flow CI 안정성 | 승인/취소 flow 성공, runner별 재현성 범위 밖 | decided |
| 응답 지연 시간 | latency 목표 변수 아님, 공유 호스트 시간 비교 0회 | decided |

- webhook 근거 문서: [EXP-094 H7](EXP-094-paypal-sandbox-rejection-rules-and-authorization-webhooks.md), 이 문서 재측정 0회
- 응답 유실/지연: [EXP-050](EXP-050-toxiproxy-postgres-fault-probe.md), local Toxiproxy/App 경계 측정, PayPal 429/5xx 생성 증거 아님
- 429 외부 차단 근거: 공식 mock 설명은 오류 코드만 허용, 해당 429 코드는 오류 목록 0건
  - 필요 입력: PayPal 지원 429 mock code 또는 Sandbox rate-limit 유발 조건
  - V1 동작: 실제 provider 429 주장 0건, 앱 429 처리 필요 시 결정적 local HTTP 429 control 별도 등록
- 결제수단 거절 외부 차단 근거: 실제 승인 flow n=3 모두 `APPROVED`
  - 필요 입력: 재현 가능한 거절 전용 buyer/funding instrument 또는 PayPal decline 시나리오
  - V1 동작: 실제 funding 거절을 계약 사실로 미사용, 대역 queue로만 표현
- PENDING/DENIED 외부 차단 근거: 문서화된 header는 오류 코드만 시뮬레이션, 성공 상태 주입 0건
  - 필요 입력: PENDING/DENIED 유발 buyer/payment source 또는 성공 상태 주입 수단
- authorization 만료 근거: `AUTHORIZATION_EXPIRED` mock n=2, 실제 만료 0건
- authorization 만료: [EXP-086 Q-004](EXP-086-admission-k-ttl-and-authorize-window.md#q-004-paypal-authorize-사실과-repo-window)의 [P1] 문구
  - 문구: “An authorization places a hold on the funds and is valid for 29 days.”
  - [EXP-094 H6](EXP-094-paypal-sandbox-rejection-rules-and-authorization-webhooks.md) mock n=2, 만료 유발 0건, expiry 29일 뒤, 정상 capture 2/2
  - 이 문서 mock capture n=3 추가, 실제 만료 관측 아님
  - 필요 입력: 29일 지난 Sandbox authorization 또는 만료 시계/상태 주입
  - V1 동작: actual-expiry 응답 모양 assert 0건
- partial capture: [EXP-094 H4](EXP-094-paypal-sandbox-rejection-rules-and-authorization-webhooks.md), 새 Request-Id 재시도 422 `AUTHORIZATION_VOIDED`, captures 1
  - **결정:** ATLAS 실제 호출은 전체 금액 단일 capture, 여러 번의 성공 partial capture 범위 밖
  - 대안: EXP-094 경계 재현, 부분 금액/`final_capture=false` 변경 시 n≥3 matrix 재검토
- 통화 환산: `KRW` 422 반복 확인, PayPal-side 환산 요청 0건
  - **결정:** 범위 밖, 최종 USD 금액 전송 계약으로 충분, 대안은 앱 측 FX 경계 테스트, 설정/통화 추가 시 재검토
- replay 보존 기간: 측정 경계는 즉시 replay, 시간 경과 horizon은 [EXP-086 Q-004](EXP-086-admission-k-ttl-and-authorize-window.md#q-004-paypal-authorize-사실과-repo-window) 담당
  - **결정:** 중복 측정 0건, 즉시 재시도만 현재 대안, Q-004 horizon 확정 시점 직전/직후 비교
- 200/201: create 최초/재생 200/200, `payment_source` 없는 create 201
- 200/201 계속: authorize/capture/refund 최초 201, 즉시 재생 200(각 n=3)
- 승인 전 상태: `PAYER_ACTION_REQUIRED`, 승인 뒤 `APPROVED`
  - 운영 파서는 2xx 본문 읽기, 200/201 분기 로직 0건
- 238건 gap: `PayPalDoubleContractTest` 검증 대상
  - GET unknown order, POST unknown-order authorize
  - unknown authorization capture/void, unknown capture refund, unknown refund GET
  - `unknownIdsAreAnsweredWithTheRealNotFoundBody`: GET unknown order, POST unknown-order authorize
- 같은 시험 계속: unknown authorization capture/void, unknown capture refund, unknown refund GET
- `repeatingARequestIdReplaysTheFirstResultEvenWithAnotherBody`: 4종 replay 검사
  - `secondWritesUnderANewRequestIdAreRejectedLikeSandbox`: duplicate authorize/capture, `REFUND_AMOUNT_EXCEEDED`, `CAPTURE_FULLY_REFUNDED` 검사
  - 성격: double contract, real Sandbox 호출 아님
- 4xx 분류 후속: [EXP-088](EXP-088-paypal-definitive-rejection-and-authorization-expiry.md), [ADR-0079](../02-decisions/adr/ADR-0079-paypal-definitive-rejection-and-authorization-expiry.md), 미분류 4xx/본문 불량은 UNKNOWN 유지
- Payouts: [EXP-073](EXP-073-paypal-sandbox-payouts-response-shapes.md) 범위, 지급 token failure는 이 문서에서 수정/재현 0건
  - **결정:** 결제 API/지급 API 분리 유지, 결제 클라이언트의 payout 호출 변경 시 재검토
- Live: 승인된 Live merchant/test-buyer, 안전한 실제 결제, 환불 절차, 명시적 Live test permission 필수
  - V1은 Sandbox 결과를 Live 계약으로 일반화 0건
- browser flow: secret/외부 UI 의존, PR 필수 CI 아닌 수동 계약 실행 유지, 대안은 double contract test
  - 재검토 조건: Sandbox buyer secret CI 제공, 서로 다른 runner 3회 연속 승인/취소 n=3/3 통과
- 응답 지연: 전용 runner에서 실행 내내 `uptime` 1분 load average <2.0 조건의 별도 latency 실험 등록 시 재검토

### Confounder와 음성 통제

- `uptime` 기록: probe 전후 1분 load average 23.12–45.82, 5분 19.34–37.60, 15분 11.48–34.43
  - 공유 호스트 부하 높음, 응답 시간 비교 0건, status/body shape만 사용
- no-change control: 기존 17자/`ORDER-UUID`/1자 unknown-order GET 셀 반복
  - 각 n=5, 404 동일
- 음성/정상 통제: mock 없는 승인 주문 authorize/capture/refund 각 n=3 201 `COMPLETED`, replay n=3 200
  - 거절 mock 뒤 GET `APPROVED`/authorization `CREATED`, 자원 변경 0건
- `INTERNAL_SERVER_ERROR`: 의도한 500 양성 통제
- 임의 이름 status/rate mock: 403 빈 본문, 429/PENDING/DENIED 응답으로 미집계
- Sandbox 부수 효과: PENDING/DENIED mock 뒤 no-mock authorize 6개 control 주문(n=6, 각 USD 1.00)
  - authorization `CREATED` 유지
  - capture 대기 authorization 3/3 `CREATED` 유지
- PENDING/DENIED mock 뒤 실제 authorize 201, authorization `CREATED`
- capture/refund 0건, IDs 저장/출력 0건, void cleanup 0건
  - 실제 결제/Live 호출 0건

## 후속 제안 결정

- 특정 4xx 확정 분류: EXP-088/ADR-0079에서 범위 확정, 추가 분류 제안 0건
- 지급 클라이언트 token 실패 래핑: 결제 범위 밖, 대안은 EXP-073 지급 실패/응답 실험
  - 재검토 조건: 결제 클라이언트 payout endpoint 호출 코드 변경
- 구매자 계약 검사: PR 필수 CI 아닌 수동 실행
  - 재검토 조건: 서로 다른 runner 3회 연속 승인/취소 성공

## 재실행 결과 (2026-11-26, #707)

- 이슈: [Issue #707](https://github.com/Neo1228/ATLAS/issues/707)

- 재실행 범위: 위 "재실행 표기"의 mock 오류 코드 행 중 주문 생성 쪽
- 호출: `POST /v2/checkout/orders`, `PayPal-Mock-Response: {"mock_application_codes": "<이름>"}`, 이름마다 n=3, 금액 USD 0.50
- 호출 수: 토큰 1번, 주문 생성 21번

| 조건 | 관측(n) | 판정 |
| --- | --- | --- |
| 429 대용 mock 이름 4종 주문 생성 전달 | 각 n=3, 403, JSON 아님, 429 0/12 | 재현 ✓ |
| `PENDING`/`DENIED` 이름 주문 생성 전달 | 각 n=3, 403 | 재현 ✓(생성 endpoint만) |
| `INTERNAL_SERVER_ERROR` mock(양성 통제) | 생성 n=3, 500, 키 `{message, name}` | 재현 ✓ |

- 재실행 제외: authorize/capture/refund endpoint mock 행, 구매자 승인, 취소 링크 probe, no-mock 양성 통제
- 제외 행 근거: 이전 에이전트 보고

## 검증 상태

- 실제 Sandbox 응답 대역: `측정` — 행별 probe 응답, 빈 문자열 / null 경계 포함
- 기존 통합 테스트: `측정` — n=238(35개 클래스), 실패 0, 1회
- 2026-11-26 재실행: `측정` — 주문 생성 21회, 429 mock 0/12, 5xx mock n=3
- Live, 실제 구매자 결제수단, 429 mock: `운영 게이트` — PayPal 지원 429 mock code 또는 Sandbox rate-limit 조건, 실제 거절 buyer/funding instrument 요건, V1 실제 429 주장 0건
- 238건 표본 밖 경로: `설계상 제외` — 미지 ID, 중복 write, 초과 환불은 EXP-105 종결의 `PayPalDoubleContractTest` 3건이 고정
