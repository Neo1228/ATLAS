# ADR-0027: 계정 인증과 JWT session

- 상태: ✓ D-082 결정, D-084 구현, PostgreSQL 통합 검증 완료
- 외부 SMTP 전달, 운영 signing-key rotation: ADR-0093 별도 Live gate
- ADR-0093 문서 미작성, EXP-095에 번호 미사용 기록
- 날짜: 2026-11-10
- 결정 ID: [D-082](../../00-governance/decision-log.md), [D-084](../../00-governance/decision-log.md)
- 관련 요구사항: [FR-018/BR-018/INV-015/Q-007](../../01-requirements/requirements-index.md)
- 관련 Issue: [Issue #206](https://github.com/Neo1228/ATLAS/issues/206) (최초 구현, 닫힘), [Issue #672](https://github.com/Neo1228/ATLAS/issues/672) (약속별 증명과 잔여 결정)
- 선행 결정: [ADR-0026 PayPal](ADR-0026-paypal-sandbox-payments.md)

## 배경

ADR-0027 결정 전 baseline:

- API route는 `permitAll`; `buyerRef`와 `sellerId`는 Account, 인증 정보와 연결되지 않은 요청 값
- Seller: UUID만 보유
- Buyer account, password, login
- role, ownership relation: 미구현
- JWT 발급만 추가해도 요청 경로의 타인 ID 검증 부재 시 IDOR 잔존

## 결정

- Buyer, Seller를 하나의 Account에 연결하는 first-party identity model
- Account 소유: immutable UUID, normalized unique email, password hash, status
- Buyer registration: account와 Buyer identity의 atomic 생성
- Account당 Buyer identity 1개
- Authenticated account: Seller onboarding으로 Seller profile 추가
  - account-to-seller relation 명시 보유
  - Account당 Seller profile 여러 개 허용
- Existing synthetic `buyerRef`, Seller row account 자동 연결 미지원
- 신규 Buyer/Seller onboarding만 인증 접근 허용
- 기존 Cart/Order/Seller data: owner claim 경로 부재
  - 인증 사용자 미공개
  - local data cleanup: 별도 수동 작업
- Login: email/password
- Password hashing: Spring Security `DelegatingPasswordEncoder`, PBKDF2 v5.8 default
- 128자 입력 계약 지원 범위
- 저장 algorithm ID: 향후 encoder migration 지원 범위
- Unknown email: process-generated dummy hash로 account-enumeration timing 차이 감소
- Custom cryptography 금지
- Password/token: response, log, error 미노출
- Login failure: generic error
- Spring Security OAuth2 Resource Server/Nimbus JWT 사용
- Access token 검증 대상: 서명, 고정 algorithm allow-list
- Claims: `iss`/`aud`/`sub`/`iat`/`exp`
- Initial access lifetime 10분, 운영 SLA 아닌 보수적 초기 개발 선택
- Private signing key: 환경별 ignored local secret file/env 주입
- Git, docs, Actions 일반 log 기록 금지
- Refresh token: 고엔트로피 opaque random value
- DB 저장: token hash, family/session ID
- account ID, expiry, consumed/revoked state
- Refresh token 7일, family absolute expiry 30일
- Refresh 성공 시 매번 rotate
- 이전 token 재사용 시 family revoke
- Logout: 현재 family revoke
- 모든 protected controller operation
  - authenticated account와 Buyer/Seller resource owner 일치 검증
- Client `buyerRef`, `sellerId`: principal 증거 제외
- Ownership interceptor Seller/Campaign route 분류 기준: Spring MVC route pattern (`HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE`)
- 원시 request URI 문자열 비교: servlet context path와 percent-encoded literal segment 우회 가능, 제외
  - 예: `/api/%73ellers/...`
- Default deny
- 공개 route: login/register/refresh와 명시 검토 catalog browse만
- PayPal return/cancel callback, 서명 검증 webhook: 필요한 경로만 anonymous 허용
- Provider callback: 내부 persisted state와 signature/provider token 검증 계속 요구
- Checkout PayPal cancel URL: PaymentAttempt create-order 요청 ID를 `state` query 포함
- Anonymous cancel callback: `state` 저장값 일치 시만 checkout 취소 실행
- 누락/불일치: 400 `INVALID_REQUEST`
- 상태 변경 0건: checkout, order, reservation, payment
- `state`: attempt ID 기반 결정적 값
  - checkoutId+attemptId 아는 주체의 재계산 가능성
  - 무작위 nonce, HMAC 전환: 후속 범위
- 배포 전 생성 checkout attempt cancel URL: `state` 부재
- 해당 PayPal 취소 redirect: 400
- reservation 유지 시점: 인증된 `POST /api/checkouts/{checkoutId}/cancel`, reconcile, 승인 완료, 서명 검증 webhook 등 확정 결과 반영
- API refresh token 전달: refresh/logout request body, token response body
- URL, query, log 금지
- Client secure storage 사용
- Browser storage integration: V1 범위 밖
- browser client 추가 시 HttpOnly/Secure/SameSite cookie와 CSRF 방어 수용 필수
- Core auth/authz: access JWT + stateful refresh session. protected request마다 `sid`의 refresh family와 account 상태를 DB에서 검증하므로 access JWT 단독 무상태가 아님([ADR-0037](ADR-0037-refresh-family-bound-access-token-sessions.md))
- Social login, 외부 IdP: 범위 밖
- First-party 계정 선택형 TOTP MFA: D-084 포함

## 근거와 대안

- `permitAll` 유지: 다른 사용자 데이터 임의 ID 접근 가능, 제외
- Access JWT만: logout/강제 revoke `exp`까지 지연, 계정 정지·token 탈취 대응 부적합
- Long-lived JWT / refresh token rotation 없음: 탈취 bearer credential replay window 장기화, 제외
- Cookie session만: 단일 monolith 간결, 즉시 revoke
  - 현재 요구: JWT 명시
  - access API JWT, refresh session DB 저장으로 revoke·replay detection 확보
  - JWT 완전 무상태성: 비선택
- Home-grown JWT, password hashing, Spring Security filter: 검증 불완전 가능, 제외
  - Spring Security Resource Server, Nimbus, `PasswordEncoder`, JDK `SecureRandom` 사용
- BCrypt 기본 72-byte input 한계: 128자 입력 계약 충돌
  - 추가 runtime dependency 없이 Spring Security PBKDF2 encoder 사용
  - 입력 잘림, 요청 실패 방지
  - Cost 증가: 실제 local workload 측정 후 검토
- Buyer persona account당 1개, Seller profile account당 여러 개
- 범용 staff/admin role matrix: V1 범위 밖
- payout operator: [ADR-0092](ADR-0092-payout-operator-person-identity-and-maker-checker.md) per-account 권한
- 나머지 내부 작업: 전용 operator chain
- 두 번째 비-payout staff 작업: resource별 최소 권한 matrix와 HTTP 통합 테스트를 Live gate 수용

## 흐름

```mermaid
sequenceDiagram
    participant U as Buyer/Seller
    participant A as ATLAS API
    participant DB as PostgreSQL
    U->>A: Register/Login (email, password)
    A->>DB: Verify account and password hash
    A-->>U: Short-lived access JWT + opaque refresh token
    U->>A: Protected request (Bearer JWT)
    A->>A: Validate token and principal/resource ownership
    U->>A: Refresh with current refresh token
    A->>DB: Consume old hash and persist replacement hash
    A-->>U: New access JWT + rotated refresh token
    U->>A: Replay consumed refresh token
    A->>DB: Revoke refresh token family
```

## 검증

- Registration/login cases
  - duplicate normalized email, invalid password
  - generic unknown-account response, disabled account
- JWT 검증: wrong signature/algorithm/issuer/audience, expired token, missing claims
- lifetime 10-minute (`AccountJwtConfigurationTest`)
- HMAC algorithm allow-list, 60-second timestamp-skew 경계: 같은 테스트 고정
- 운영 signing-key rotation: V1 미수행, ADR-0093 Live gate
- ADR-0093 문서 미작성, EXP-095 번호 미사용 기록
- Refresh 검증
  - single-use rotation, concurrent refresh race
  - replay-family revoke, 7-day token, 30-day family boundary
  - expired/revoked session, logout (`AccountAuthenticationIntegrationTest`, `AccountCredentialLifecycleIntegrationTest`)
- Ownership 거절
  - Buyer A→Buyer B: cart/order/checkout/return/shipment
  - Seller A→Seller B: product/inventory/coupon/order/settlement
- 매핑된 계정 API route 전수 분류, cross-account 거절: `AccountOwnershipIntegrationTest` 확인
- Security boundary
  - anonymous protected endpoint: 거절
  - explicitly public catalog/login/callback/webhook route: route-specific validation 유지
  - authenticated principal: ownership 우회 불가
- Operator 계정 정지 controller: feature flag off 시 미등록, on 시 별도 HTTP Basic chain
- Testcontainers PostgreSQL 검증
  - account/session uniqueness, transaction rollback
  - rotation race, password/action-token expiry
  - MFA single-use, migration
- Application/security dependency boundary: ArchUnit 확인
- Email verification, password reset, optional TOTP MFA: D-084 구현, 검증 완료
- [EXP-101](../../03-experiments/EXP-101-account-authentication-promise-matrix.md) sentence-to-assertion matrix 참조
- Account workflow: [AccountService](../../../atlas-account/src/main/java/com/atlas/account/service/AccountService.java), [AccountController](../../../atlas-application/src/main/java/com/atlas/application/controller/account/AccountController.java)
- Ownership/schema: [AccountOwnershipInterceptor](../../../atlas-application/src/main/java/com/atlas/application/security/AccountOwnershipInterceptor.java), [V25 account migration](https://github.com/Neo1228/ATLAS/blob/8bfc366bb23647993518591b06c3b9c8f6034adf/ATLAS-application/src/main/resources/db/migration/V25__account_identity.sql) (#529에서 기준 스키마로 통합되기 전 커밋)
- Unit tests: [AccountServiceTest](../../../atlas-account/src/test/java/com/atlas/account/service/AccountServiceTest.java), [AccountSecurityConfigurationTest](../../../atlas-account/src/test/java/com/atlas/account/config/AccountSecurityConfigurationTest.java)
- Security tests: [AccountJwtConfigurationTest](../../../atlas-application/src/test/java/com/atlas/application/config/AccountJwtConfigurationTest.java), [AccountOwnershipInterceptorTest](../../../atlas-application/src/test/java/com/atlas/application/security/AccountOwnershipInterceptorTest.java)

## 참고 자료

- [Spring Security OAuth2 Resource Server JWT](https://docs.spring.io/spring-security/reference/servlet/oauth2/resource-server/jwt.html)
- [OWASP JSON Web Token Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/JSON_Web_Token_Cheat_Sheet.html)
- [Auth0 Token Best Practices](https://auth0.com/docs/secure/tokens/token-best-practices)
- [OpenReplay — Choosing an Authentication Strategy for a New Web App](https://blog.openreplay.com/authentication-strategy-web-app)

## D-084 — Email verification·MFA

- 신규 account: 24시간 email-verification token 소비 전 login 불가
- Verification, password-reset token 원문 DB 미저장, SHA-256 hash와 단회 소비 시각만 기록
- SMTP 전송: transaction commit 뒤 실행
- Delivery 실패: 인증 비밀 미노출, 일반 응답 유지
- 사용자: verification/reset 요청 재시도 허용
- Password reset token 유효 기간 30분
- 성공 reset 절차
  - password hash 갱신
  - 전체 refresh family revoke
  - 미소비 MFA login challenge revoke
  - 같은 transaction
- Login: 초기 password 검증 뒤 `user_account` 현재 hash `FOR UPDATE` 재조회·검증, access/refresh token 또는 MFA challenge 발급
- Concurrent password reset과 로그인 발급: account row lock 직렬화
- 목적: stale password 신규 credential 발급 방지
- Buyer, Seller 모든 account: TOTP MFA 선택 허용
- Enrollment secret: DB AES-GCM ciphertext 저장
- 32-byte Base64 encryption key: `ATLAS_ACCOUNT_MFA_ENCRYPTION_KEY` 환경 설정 제공
- MFA login challenge 유효 기간 5분
- TOTP time step: account별 단회 소비, drift 허용 ±1 step
- 복구 코드: 10개 발급, hash 저장, 단회 소비
- SMTP host, credential, MFA encryption key: local environment/deployment secret 관리 대상
- Repository, documentation sample, CI log: 비밀값 미포함
- Password encoder, access JWT, refresh token rotation/family expiry 유지
- resource ownership, PayPal recovery, FX snapshot 유지
- KRW ledger, payment idempotency 계약 유지
- Signup, verification request, password-reset request
- account 존재 여부 무관, 동일 HTTP status/body 반환
- SMTP action delivery response timing 평준화 미제공, constant-time 비노출 주장 금지
- Unit tests
  - token replay, expiry
  - refresh-family/MFA challenge revoke, stale-password login
  - MFA challenge, recovery-code 소비
- PostgreSQL migration, 실제 transaction 경합 검증: Testcontainers 통합 테스트 대상

## 검증 상태

- `측정`: Unit tests(token replay, expiry, refresh-family/MFA revoke), PostgreSQL 통합 검증
- `계산`: 동일 HTTP status/body 반환, action delivery timing 평준화 미제공
- `설계상 제외`: 상수 시간 비노출 주장(측정 근거 0건)
- `운영 게이트`: 외부 SMTP 전달, 운영 signing-key rotation(ADR-0093 Live gate)
- `가정`: 타인 ID 검증 부재 시 IDOR 잔존
