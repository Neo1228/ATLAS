# EXP-101: FR-018 계정 인증 약속 증명

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 질문: FR-018(`◐ 구현·통합 검증 필요`)의 약속
  - 이메일 인증, 로그인, 10분 JWT, 7일 refresh와 30일 family
  - 회전/재사용 폐기/30분 재설정/선택형 TOTP/보호 경로 소유 검증
  - 약속별 증명 테스트·단정의 대응 여부
  - 증명 부재 약속의 코드 보호 여부
- 상태: 사전 등록(측정 전)
  - 결과 절: 측정 뒤 같은 파일에 추가
  - 가설·판정 규칙: 이 커밋 이후 변경 금지
- 날짜: 2026-11-26
- 관련: [Issue #672](https://github.com/Neo1228/ATLAS/issues/672), [Issue #206](https://github.com/Neo1228/ATLAS/issues/206)(최초 구현, 닫힘)
- 관련 문서: [ADR-0027](../02-decisions/adr/ADR-0027-account-jwt-authentication.md), [ADR-0085](../02-decisions/adr/ADR-0085-v1-scope-channel-operator-and-payout-decisions.md), [ADR-0092](../02-decisions/adr/ADR-0092-payout-operator-person-identity-and-maker-checker.md)
- 관련 식별자: FR-018, BR-018, INV-015, Q-007

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | - |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | No load, rate, VU, or duration; promise matrix |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 문제 한 문장

- FR-018, BR-018, INV-015, ADR-0027: 약 25개 약속 문장
- 문장-테스트 대응표 부재
- 확인 수준: 모의 객체 단위 테스트 또는 프로브 컨트롤러 1개
- 측정 전 경계: 30일/7일/30분/5분/24시간
- 측정 전 항목
  - 동시 refresh 경합, 복구 코드, TOTP step 단회 소비
  - 자원 종류별 타 계정 접근 거부, 실제 라우트 전체 기본 거부
- 결과: "구현됨"과 "증명됨" 미구분

## 측정 전 대응 현황

- 기준: 코드·단정 읽기, 실행 전
- `단위` = 모의 저장소 단위 테스트, `통합` = 실제 PostgreSQL
- 확신도 열: 측정 전 평가, 결과 절에서 갱신

| 번호 | 약속 | 측정 전 증명 | 판정 |
| --- | --- | --- | --- |
| P01 | 가입 뒤 24시간 verification token 소비 전 login 불가 | 소비/만료/재사용 단위, `BuyerFlowIntegrationTest.createBuyerAccount` | 미인증 login 거부 통합 0, 24시간 경계 통합 0 |
| P02 | 비밀번호 로그인, 일반 오류, 없는 이메일 더미 hash | `AccountServiceTest` 단위 | 통합은 정상 경로만 |
| P03 | 10분 JWT access | `AccountJwtConfigurationTest`의 `exp-iat == 600` 검사 | 강함, 허용 오차 60초 경계 단정 0 |
| P04 | 7일 opaque refresh | `refreshRotatesTokenAndPersistsOnlyItsReplacementHash` 단위(모의) | 7일 경계 통합 0 |
| P05 | 30일 family 만료, refresh 만료의 family 상한 | access 쪽 `expiredRefreshFamilyRejectsStillUnexpiredAccessToken`(DB 직접 수정) | refresh 쪽 30일 경계, `minimum()` 상한 0 |
| P06 | refresh 매번 회전(family 유지) | `AccountAuthenticationIntegrationTest.refreshRotationKeepsFamily...` | 상 |
| P07 | 소비된 token 재사용 시 family 폐기 | 위 테스트의 access token 2개 401 확인 | 최신 refresh token 차단 0, 동시 재사용 경합 0(ADR-0027 검증 목록 존재) |
| P08 | logout의 현재 family 한정 폐기 | `logoutRevokesOnlyItsAccessTokenFamily...` | 상 |
| P09 | password reset token 30분 | 만료 거절 `AccountServiceTest` 단위(모의) | 30분 경계 통합 0 |
| P10 | reset 성공 시 전 refresh family·미소비 MFA challenge 폐기 | family: `sessionInventory...`, `BuyerFlow.passwordResetRevokesExistingRefreshSession`; challenge: 저장소 직접 호출만 | 서비스 경로 MFA challenge 폐기 0 |
| P11 | 인증·재설정 token hash 저장, 단회 소비 | 재사용 거절 단위(모의) | DB 실제 단회 소비, 원문 비저장 0 |
| P12 | login의 row lock 아래 현재 hash 재검증 | `loginCredentialRowLockBlocksConcurrentPasswordReset`, `rejectsPasswordThatChangedBeforeTheLoginCouldLockTheAccount` | 상 |
| P13 | TOTP secret 외부 key AES-GCM 암호화 저장 | `AccountMfaSecretProtectorTest` 단위 | DB 행 암호문 0 |
| P14 | MFA login challenge 5분 | `createMfaChallenge(..., +5분)` 호출 확인 단위 | 5분 경계 통합 0 |
| P15 | recovery code 10개, hash 저장, 단회 소비 | 개수 `BuyerFlow`, 소비 단위(모의) | 실제 DB 단회 소비 0 |
| P16 | TOTP time step account별 단회 소비, 허용 오차 ±1 | 단위(모의 `markMfaStepUsed`) | 실제 DB 재사용 거절 0 |
| P17 | signup/verification/reset 요청의 존재 무관 동일 status/body | 단위 | HTTP 통합 0 |
| P18 | 처리 시간 constant-time 비보장(Q-007) | 문장뿐, 측정 0 | 측정 0 |
| P19 | JWT의 서명, algorithm, iss, aud, exp, 필수 claim 검증 | `AccountJwtConfigurationTest` | 서명/iss/aud/exp/claim 강함, algorithm(HS512, none) 단정 0 |
| P20 | refresh token hash만 저장 | 단위(모의) | DB 0 |
| P21 | 전 protected operation의 Buyer/Seller 소유 검증 | `AccountOwnershipInterceptorTest`(모의 서비스), `BuyerFlow`의 주문 목록·percent-encoded 경로 | 자원 종류별 타 계정 거절 통합 대부분 0, 라우트 목록 대응 0 |
| P22 | 명시 route 외 default deny | `ApiSecurityConfigurationTest`의 프로브 컨트롤러 1개 | 실제 라우트 전체 0 |
| P23 | client `buyerRef`, `sellerId`의 principal 증거 무효 | P21과 동일 | P21과 동일 |

## 가설

- 시간 경계: 주입 `Clock`으로 정확한 순간 생성, 실제 시계 미의존
- "통과": 코드 무변경 현재 `origin/main` 결과

| 번호 | 가설 | 반증 조건(falsifier) | 지표, 기대값 | 이 결과가 정하는 결정 |
| --- | --- | --- | --- | --- |
| H1 | refresh·family 만료(30일) 정각 거절, 새 token 만료의 family 상한 | T0+30일 정각 성공 또는 새 token `expires_at` > family `expires_at` 또는 7일 정각 성공 | 경계 직전 성공 1, 정각 거절 1(HTTP 401, `INVALID_REFRESH_TOKEN`), `expires_at` 비교 | 반증 시 `AccountServiceImpl.refresh` 수정 + 회귀 테스트 |
| H2 | 같은 refresh token 동시 사용 2건의 성공 1건, family 전체(최신 포함) 폐기 | 성공 2건 또는 성공 0건·family 미폐기 또는 성공 token 생존 | 반복 N회 성공 1, `REFRESH_TOKEN_REUSED` 1, 이후 둘 거절, 0건 위반 시 95% 상한 3/N | 반증 시 `findRefreshSessionForUpdate`, `consumeRefreshSession` 수정. 통과는 `FOR UPDATE` 직렬화 결과 집합 확인 |
| H3 | 30분 정각 거절, 거절 시 비밀번호/세션 불변, 성공 시 전 family/MFA challenge 폐기 | 정각 성공, 거절 뒤 로그인/refresh, 성공 뒤 challenge 발급, 재사용 성공 | 상태 코드, DB 행(`consumed_at`, `revoked_at`) | 반증 시 코드 수정 |
| H4 | 이메일 인증 token 24시간 정각 거절, 미인증 계정의 올바른 비밀번호 login 불가 | 정각 성공 또는 미인증 login 성공 | HTTP 401, DB 행 | 반증 시 코드 수정 |
| H5 | 5분 정각 거절, TOTP step/recovery 재사용 불가, 미소비 challenge 무효화 | 정각 성공, 재사용 성공 | 상태 코드 | 반증 시 코드 수정 |
| H6 | 보호 라우트(비공개, `/api/internal` 제외) 소유 검증 대응, 종류별 타 계정 거절·자원 불변 | 미분류 보호 라우트, 타 계정 요청 2xx, 자원 변경 | 라우트 수/분류 수(전수), 종류별 (소유자 2xx / 타 계정 403, 404) 쌍 | 반증 시 실제 IDOR 결함, 수정 + 회귀 테스트 |
| H7 | 공개 명시 라우트 외 모든 실제 라우트의 무토큰 401(default deny) | 공개 목록 밖 401 외 응답 | 전수 라우트 N개의 401 외 수, 기대 0 | 반증 시 보안 설정 수정 |
| H8 | 요청 status/body 바이트 동일, 로그인 실패 시간 차 ≤ 잡음 한계 | status/body 상이 또는 로그인 실패 중앙값 차이 > 3배 잡음 한계 | 응답 동일성(바이트), 조건별 n≥400 중앙값, 분위수, Mann-Whitney 효과 크기 | 차이 큼: Q-007 문구 수정 + 더미 경로 수정. 작음: constant-time 무주장, 측정값 문서화 |
| H9 | `SmtpAccountEmailSender`의 실제 SMTP(로컬 Mailpit) verification/reset 메일 발송, token 원문 비노출 | 메일 미수신, token 불일치, 로그·응답 원문 노출 | 수신 2건, token 일치, 로그 0건 | 반증 시 코드 수정. 통과해도 실제 메일 제공자 도달성은 Live gate 분리(ADR-0093) |

## 설계

### 조건

- 시험 계층: Spring Boot 전체 컨텍스트 + Testcontainers `postgres:18.6` + MockMvc(보안 필터 체인 포함) + 주입 `Clock`
- 배경 스케줄러 차단 속성: `atlas.admission.expiry-poll-interval`, `atlas.orders.expiry-poll-interval` 24시간
- 신규 통합 테스트: 코드 무변경 `origin/main` 위 선행 실행 → 가설별 현재 결과(수정 전)
- 결함 발견 시 수정 뒤 같은 테스트 재실행

### 대조군

- 무변경 대조군: 기존 `AccountAuthenticationIntegrationTest`, `AccountServiceTest`, `AccountJwtConfigurationTest`, `AccountOwnershipInterceptorTest`의 테스트 수 전후 동일 통과
- 음성 대조군: 신규 테스트별 변이의 실패 확인
  - 경계 비교 `isBefore`→`!isAfter`, `minimum()` 제거
  - `FOR UPDATE` 제거, 소유 검사 1줄 제거, 라우트 분류 항목 제거
- H8: 더미 hash 계산 제거 변이 빌드의 차이 확대 확인
- 환경: 같은 호스트, 같은 컨테이너 이미지

### 표본 크기

- 경계 시험: 결정적, 표본 아닌 시각 쌍(직전, 정각)
- 경합 시험(H2): N=30회, 0건 위반 시 95% 상한 = rule of three 3/30 = 10%
  - 결과 집합 = `FOR UPDATE` 결정 불변식, N은 안전 확인
- H8: 조건당 n=400, 교차 순서, 공유 호스트
  - 판정 = 잡음 한계 대비 효과 크기, 절대값은 맥락용

### 교란 요인 기록

- 공유 Docker(Colima)/CPU 경합: 시간 값 맥락용, 결론 = 개수/불변식
- `AuthAttemptLimiter`(origin, email 단위 한도)의 로그인 횟수 제한: 시험마다 다른 origin·email
- Spring `JwtTimestampValidator`의 실제 시계, 서비스 주입 `Clock`: access `exp` 단정은 두 시계 차이 감안, `AccountJwtConfigurationTest` 별도 단정

### 대안

| 대안 | 평가 |
| --- | --- |
| 미결 표기 유지 | 사용자 요구(세모 금지)와 충돌, 기각 |
| 모의 단위 테스트 보강 | 경계/경합/소유는 SQL 조건(`expires_at > ?`, `FOR UPDATE`)의 실제 보증, 모의 증명 불가, 기각 |
| 라우트별 소유 테스트 | 비공개 79개 전수 작성은 과도. 전수 분류 + 종류 대표 + default deny |
| 전체 단일 테스트 클래스 | 컨테이너·컨텍스트 비용 증가, 실패 원인 혼합. 약속 묶음별 3개 클래스 |

### 사전 사망 분석

- 간헐 실패(타이밍/한도)의 CI 영향 → 대기 조건(래치/`Future.get`), 주입 시계, 시험별 고유 origin/email
- 소유 테스트의 라우트 변경 취약 → 라우트 수 미단정, "분류되지 않은 라우트 0" 단정
- 컨텍스트 3개의 CI 시간 증가 → 컨테이너 클래스당 1개, 기존 테스트와 같은 속성으로 Spring 컨텍스트 캐시 공유, 추가 시간은 결과 절 기록
- 되돌리기: 테스트·문서 추가(운영 코드는 결함 시만). 롤백 = 브랜치 되돌리기 + `git revert` 실연습

## 결과 (2026-11-26)

- 상태: 완료(로컬 PostgreSQL, MockMvc; production mail delivery/key rotation은 별도 terminal gate)
- 가설: `7adf7635`에 측정 전 커밋
- 사전 등록 뒤 판정 규칙 변경 0
- 실제 코드 결함: `AccountSuspensionOperatorController`의 operator feature flag 미적용 등록 + 기본 API chain의 일반 인증 JWT 요구
  - 신규 회귀 테스트: 수정 전 `204 No Content`(일반 Buyer C의 Buyer A 정지 요청)
  - 수정: `@ConditionalOnProperty(atlas.account.suspension.operator.enabled=true)`를 controller에도 적용
  - 수정 뒤 같은 요청 `404`, 대상 계정 상태 `ACTIVE`
  - flag-on 경로: 기존 `AccountSuspensionOperatorIntegrationTest.suspensionCutsSessionsImmediatelyAndIsAudited`의 Buyer JWT `401`, operator Basic 승인 흐름 검증

### 약속 → 실제 assertion 대응표

- `P`: 측정 전 표의 약속 ID
- `AccountCredentialLifecycleIntegrationTest`: Testcontainers PostgreSQL + application service + MockMvc + injectable Clock
- `AccountOwnershipIntegrationTest`: 실제 access JWT, MockMvc, PostgreSQL
- 단위 test 단독 항목: 아래 `NONE → 새 증명`으로 보강

| 약속, 근거 | 증거 테스트 | 읽은 assertion / 판정 |
| --- | --- | --- |
| P01 email verification, 이메일 인증 전 login 거부, 24h 단회 | `AccountCredentialLifecycleIntegrationTest.emailVerificationTokenExpiresAtTwentyFourHoursAndLoginStaysBlockedUntilItIsConsumed`; `AccountServiceTest.rejectsExpiredEmailVerificationTokenWithoutChangingAccountState` | 미인증 401; 24h 정각 거절, `email_verified_at IS NULL`; 1초 전 consume; replay 401; raw 0 |
| P02 password login, dummy hash, generic failure | `AccountServiceTest.loginIssuesTokensForMatchingAccountCredentials`, `.unknownEmailUsesDummyHashBeforeGenericLoginFailure`, `.wrongPasswordUsesSameGenericCredentialError`; `BuyerFlowIntegrationTest.createBuyerAccount` | 정상 login access/refresh; 없는 email/틀린 password 동일 코드; 가입 성공 |
| P03 access 10m, JWT 계약 | `AccountJwtConfigurationTest.signedAccessTokenCarriesExpectedIdentityAndClaims`, `.decoderAcceptsOnlyTheConfiguredHmacAlgorithm`, `.accessTokenIsAcceptedUntilItsExpiryPlusTheDefaultSixtySecondClockSkew` | `exp-iat == 600`; HS512, unsigned reject, HS256 positive; +30s/+90s 경계 |
| P04 opaque refresh 7d, family 30d, child 상한 | `AccountCredentialLifecycleIntegrationTest.refreshTokenAndFamilyExpireExactlyAtTheirBoundaries` | 7일 직전 성공; child expiry == family; 30일 정각 refresh/access 거부 |
| P05 FR-018, ADR-0027: rotation의 family 유지 | `AccountAuthenticationIntegrationTest.refreshRotationKeepsFamilyAndReplayRevokesAllFamilyAccessTokens`; `AccountCredentialLifecycleIntegrationTest.reusedRefreshTokenRevokesTheLatestTokenAndLeavesSiblingSessionsAlone` | rotation 후 `sid` 동일; 지난 token consumed, 새 token hash만 DB 저장 |
| P06 reuse의 family 폐기, 동시 쌍 | `AccountAuthenticationIntegrationTest.refreshRotationKeepsFamilyAndReplayRevokesAllFamilyAccessTokens`; `AccountCredentialLifecycleIntegrationTest.concurrentRefreshOfOneTokenSucceedsOnceAndRevokesTheWholeFamily` | reuse `REFRESH_TOKEN_REUSED`; 최신 refresh/access 401; 30 rounds 1 success/1 reuse |
| P07 reset token 30m, hash, 단회 | `AccountCredentialLifecycleIntegrationTest.passwordResetTokenExpiresAtThirtyMinutesAndSuccessRevokesEverySession`; `AccountServiceTest.rejectsExpiredPasswordResetTokenWithoutChangingPasswordOrSessions` | 30m 정각 거절, old password/session 유지; 1초 전 성공, replay 거절 |
| P08 reset의 전 family/미소비 challenge 폐기 | `.passwordResetTokenExpiresAtThirtyMinutesAndSuccessRevokesEverySession`, `.passwordResetMakesAnOutstandingMfaChallengeUnusable`; `AccountAuthenticationIntegrationTest.sessionInventoryTargetedRevocationAndPasswordResetAreImmediateAcrossFamilies` | 전 family/access 401; reset 전 challenge 실패; 새 password 성공 |
| P09 선택형 TOTP, challenge 전 access 불가, AES-GCM | `BuyerFlowIntegrationTest.totpEnrollmentRequiresASecondFactorBeforeIssuingAccessTokens`; `AccountCredentialLifecycleIntegrationTest.totpStepAndRecoveryCodeCanBeUsedOnlyOnce`; `AccountMfaSecretProtectorTest` | enroll 후 `mfaRequired=true`, tokens null, challenge token; DB ciphertext 상이 |
| P10 FR-018, INV-015, ADR-0027 D-084: challenge 5m | `AccountCredentialLifecycleIntegrationTest.mfaChallengeExpiresAtFiveMinutes` | 5m 정각 거절; 새 challenge의 정각 1초 전 유효 |
| P11 hashed 10개 recovery code, 단회 | `.totpStepAndRecoveryCodeCanBeUsedOnlyOnce`; `AccountServiceTest.mfaEnrollmentCreatesSingleUseRecoveryCodes`, `.mfaRecoveryCodeCompletesChallengeAndIssuesTokens` | 10개 발급; DB hashed only; #1 1회 성공, replay 실패; #2 성공 |
| P12 전 Buyer/Seller 보호 operation 소유 검증, body ID 무증명 | `AccountOwnershipIntegrationTest.anotherAccountIsRefusedOnEveryOwnershipRoute`, `.foreignIdentifiersInRequestBodiesAreRefusedWithoutSideEffects`, `.childResourcesOfAnotherSellerCannotBeReachedThroughOwnSellerPath`; `BuyerFlowIntegrationTest.buyerOrderHistoryPagesCampaignAndMultiSellerOrdersAndEnforcesOwnership`, `.percentEncodedRouteLiteralsStillRequireSellerOwnership`; `AccountOwnershipInterceptorTest` | 69 route C JWT 403; body/nested mutation 0; encoded path 403 |
| P13 미매핑 보호 라우트 default deny | `AccountOwnershipIntegrationTest.everyMappedRouteIsPublicPrincipalScopedOrCoveredByAnOwnershipRule`, `.routesThatAreNotExplicitlyPublicRejectAnonymousRequests` | 96 = 69+10+17; 미분류 0; 비공개 79 익명 401 |
| P14 password/action token 원문 비저장, 응답/로그 경계 | `.emailVerificationTokenExpiresAtTwentyFourHoursAndLoginStaysBlockedUntilItIsConsumed`, `.passwordResetTokenExpiresAtThirtyMinutesAndSuccessRevokesEverySession`, `.reusedRefreshTokenRevokesTheLatestTokenAndLeavesSiblingSessionsAlone` | clear token 0, SHA-256 row 존재; error response generic code |
| P15 normalized email unique, hash-only password | `AccountAuthenticationIntegrationTest.normalizedEmailConflictDoesNotCreateAnotherAccount`; `AccountServiceTest.signupNormalizesEmailHashesPasswordAndCreatesBuyerIdentity` | duplicate account 1; signup encoded hash, Buyer identity 1개 |
| P16 signup/verification/reset status/body 동일 | `AccountCredentialLifecycleIntegrationTest.signupVerificationAndResetRequestsAnswerTheSameForKnownAndUnknownEmails`; `AccountServiceTest.signupReturnsTheSameAcceptedResponseForFreshAndExistingEmails`, `.passwordResetRequestDoesNotRevealUnknownAccounts` | known/unknown response 동일; MockMvc 3 request |
| P17 constant-time 비약속 | H8 timing probe(아래) | 작은 구별 가능 분포; **no constant-time claim**, equal time 아님 |
| P18 row-locked password 재검증, stale login 차단 | `AccountAuthenticationIntegrationTest.loginCredentialRowLockBlocksConcurrentPasswordReset`; `AccountServiceTest.rejectsPasswordThatChangedBeforeTheLoginCouldLockTheAccount` | row lock의 동시 reset 차단; stale password 신규 token 불가 |
| P19 D-082: 계정/Buyer 1개, Seller 복수, client 증거 무효 | `AccountServiceTest.signupNormalizesEmailHashesPasswordAndCreatesBuyerIdentity`; `AccountOwnershipIntegrationTest`의 B/C seller fixture·별도 account JWT; `AccountOwnershipInterceptorTest.rejectsBuyerReferenceThatDoesNotBelongToAuthenticatedAccount` | account UUID와 Buyer/Seller link 결속; attacker identifier 거절 |
| P20 route-pattern 분류의 encoded-path 차단 | `AccountOwnershipInterceptorTest.rejectsSellerResourceOwnedByAnotherAccountWithServletContextPath`, `.rejectsCampaignManagementForCampaignOwnedByAnotherAccountWithServletContextPath`; `BuyerFlowIntegrationTest.percentEncodedRouteLiteralsStillRequireSellerOwnership` | matched route pattern; context-path/percent-encoded 거절 |
| P21 public callback의 일반 auth 우회 부재 | `BuyerFlowIntegrationTest.anonymousPayPalCancellationRequiresMatchingPersistedState`; `LocationRoutedCheckoutIntegrationTest.paymentAndCancelHttpRoutesKeepTheReservationLocation`, `.passedReturnRestocksTheOriginalLocationAfterRoutingPriorityChanges`; `ApiSecurityConfigurationTest.explicitlyPublicCatalogRouteAllowsAnonymousRequests` | cancel = persisted state; return = persisted; catalog 공개 |
| P22 core auth = first-party JWT + stateful refresh, V1 범위 | ADR-0093 DECIDED-OUT row | browser flow 0; HttpOnly/Secure/SameSite + CSRF test |
| P23 commit 뒤 email 발송, 실패 시 비노출/재요청 | `AccountServiceTest.failedAfterCommitVerificationEmailCanBeRetriedByUserRequest`; `BuyerFlowIntegrationTest.createBuyerAccount`(HTTP signup 뒤 token capture) | after-commit callback/retry mock; 외부 SMTP **not** tested |
| P24 미인증 internal operator는 Buyer/Seller operation 아님 | `AccountOwnershipIntegrationTest.disabledAccountOperatorRouteCannotBeReachedWithABuyerToken`; `AccountSuspensionOperatorIntegrationTest.suspensionCutsSessionsImmediatelyAndIsAudited` | flag off: 전 `204`, 후 404·ACTIVE; flag on: 401, operator 성공 |

### 가설 결과·대조군

| H | 관측 | 판정 |
| --- | --- | --- |
| H1 | `refreshTokenAndFamilyExpireExactlyAtTheirBoundaries`: 7d/30d 정각 거절, child expiry ≤ family expiry | 지지, test assertion·DB row 확인 |
| H2 | 30 동시쌍 1건 성공, reuse loser, family revocation; mutation 검출 | 지지, PostgreSQL `FOR UPDATE`의 serializable outcome |
| H3 | 30m 정각 reset 거절, password/session 유지, 전 family/MFA 폐기 | 지지 |
| H4 | 24h 정각 verification 거절, verified 전 login 401 | 지지 |
| H5 | 5m 정각 challenge 거절, TOTP step/recovery 단회, reset 후 폐기 | 지지 |
| H6 | 정적 98/40/138, runtime 96 = 69+10+17, flag 98 = 71+10+17 | 지지. Internal 41 mapping은 전용 operator chain; 69 route·body 거절 |
| H7 | 공개 17 route 401 아님, 나머지 79 route 익명 401 | 지지, `anyRequest().permitAll()` mutation test 실패 |
| H8 | U/K/KC 126.125/136.077/136.687ms, U−K −8.876ms, p=0.000643 | dummy hash 제거 대조군 detector 울림; **constant-time 보장 0건** |
| H9 | `JavaMailSender` mock subject/body만; SMTP env 0; `127.0.0.1:25` `ConnectionRefusedError [Errno 61]` | **EXTERNAL-BLOCKED proof**: SMTP 부재; V1 비밀 무기록 |

- H8 조건: 3 조건 매 round 순서 혼합, `n=400`/조건
- H6 flag 상세: `atlas.payment.paypal.payouts.enabled=true` 시 `SellerPayoutProfileController` 2 route(GET, PUT) 추가
- H6 라우트 범위: `/api` non-internal, internal `/api/internal/**`
- H8 원자료: raw 지연 CSV(조건 3 × 400행, round/조건/지연 ms)와 negative-control, 미커밋, 측정 호스트 작업 폴더 보관
- H8 분석: 중앙값, 분위수, paired median, control MAD
  - 검정: Mann–Whitney tie-corrected normal approximation, AUC
- H8 상세값: K−KC −2.041ms, MAD 32.137ms, 3×MAD 96.411ms
- H8 음성 대조군: U 16.831ms/K 84.381ms, U−K −64.011ms
  - K−KC MAD 11.360ms, 3×MAD 34.081ms, p≈1.42e−125, AUC 0.013
- H8 호스트 부하: `uptime` load 27.89/32.41/32.33, 절대 지연 맥락용, 원인 판정은 대조군 대비 효과
- H8 원칙: 알려진 경로·없는 이메일의 동일 시간 무주장
- H9: live SMTP host/port/인증/inbox 부재
  - V1: post-commit failure 비밀 무기록/재요청 허용
  - Live acceptance: 실제 verification/reset 수신 후 action token 소비

### 변이·롤백 검증

> 검증 범위 안내(2026-11-26): 아래 변이 18건과 H8 타이밍은 이 PR 최초 수행 에이전트의 결과를 옮긴 것

- 직접 재실행 확인 3건
  - 신규·수정 테스트 28건(lifecycle 9, ownership 7, JWT 12) 통과
  - 운영자 컨트롤러 `@ConditionalOnProperty` 제거 시 `disabledAccountOperatorRouteCannotBeReachedWithABuyerToken` 포함 3건 실패, 복원 시 통과
  - 라우트 분류 96/69/10/17, 비공개 79의 실제 handler mapping·정적 어노테이션 재집계
- 수치 정정: 에이전트의 98/71/81 = `atlas.payment.paypal.payouts.enabled=true` 구성 값, 기본 구성 수치로 정정
- 변이 18건/H8 n=400: 2026-11-26 같은 스크립트/설계로 재실행, 결과는 `재실행 결과` 절
- 이전 "재실행하지 않은" 서술 = 그 이전 상태 기록
- 18개 신규 테스트 method: targeted mutation 실패(재실행 17/18, 도달 불가 `consumeRefreshSession` `false` 분기 1건 통과)
- mutation 뒤 원본 bytes `cmp` 동일 복원
- 실패 대상: 7d/24h/30m/5m boundary, replay/reuse family revoke, reset, challenge revoke
- 실패 대상 추가: TOTP step, recovery consume, enumeration response, JWT algorithm/timestamp
- 실패 대상 추가 1: route classification/default-deny, buyer ownership/owner positive control
- 실패 대상 추가 2: body seller ID, nested product scope
- `consumeRefreshSession` `false` 분기: `findRefreshSessionForUpdate`의 `FOR UPDATE` 선행 직렬화로 race 미도달
  - consumed-token branch 도달, reachable branch revoke 제거 mutant의 concurrent test 실패
- Operator endpoint: rollback drill flag guard 제거 → Buyer JWT `204`·regression failure
  - 복구 → pass, `cmp` identical
- H8 negative control: dummy PBKDF2 skip → noise threshold 초과 검출
  - 원본 복구 후 SHA-256 `9f01dbc8f78a79f299e397468b2801263f9d296143f5a5e861efbab2abdb683d` byte-identical

| 주장 | 증거 | 확신도 |
| --- | --- | --- |
| FR-018 local PostgreSQL의 token/expiry/reset/MFA/ownership 충족 | P01–P24 route/DB assertions, `clean check`; 재실행 28건/80개, 변이 17/18 | confirmed |
| 없는 email login 전체 시간의 constant-time | 무주장, H8 결과·mutant detector | decided |
| General staff/admin role matrix | V1 범위 밖, Q-007의 이유/대안/revisit trigger/acceptance | decided |
| Live SMTP delivery | env 0, localhost:25 connect refused, mock sender test만 | external-blocked(with proof) |
| Production signing-key rotation | Single HMAC key, rotation promise 0, production acceptance | decided |

### 결정하지 않고 남긴 사항

- 0건. FR-018 구현 검증 완료
- H8: constant-time 성질의 외부 약속 미실시 결정
- H9: 실제 provider delivery = 증거·필요 입력 특정 external-blocked Live gate
- Browser storage, social login, generic staff role matrix, production key rotation
  - 이유/대안/trigger/acceptance 존재 V1 out-of-scope 결정

## 재실행 결과 (2026-11-26)

- 추적: [Issue #707](https://github.com/Neo1228/ATLAS/issues/707)

- 대상: 위 "검증 범위 안내"의 `local-only(에이전트 보고)` 변이 18건·H8 타이밍, 같은 날 직접 재실행
- 기준: `origin/main` 커밋 시험
- 변이 확인: 통과·실패만 판정, 호스트 부하 무관(잠금 없이 `nice` 직렬)
- Gradle: `--no-build-cache cleanTest`, 캐시 재생 결과 미집계
- H8: 시간 민감, 호스트 잠금 내부 실행

### 변이 18건 다시 실행

- 원래 에이전트 스크립트 `t1_mutations.py`(18건의 파일/원문/대체문/대상 시험) 잔존, 같은 문자열 치환 적용
- 절차: 변이당 1개, 대상 시험 1개, 복원 뒤 파일 바이트·`git status` 깨끗 확인

| 번호 | 변이(원래 18건 중) | 대상 시험 | 실패 | `cmp` |
| --- | --- | --- | --- | --- |
| M01 | refresh 7일: `Duration.ofDays(7)`→`ofDays(8)` | `refreshTokenAndFamilyExpireExactlyAtTheirBoundaries` | 실패(시험 검출) | 일치 |
| M02 | 재사용 분기의 family 폐기 제거 | `reusedRefreshTokenRevokesTheLatestTokenAndLeavesSiblingSessionsAlone` | 실패(시험 검출) | 일치 |
| M03 | `consumeRefreshSession` false 시 family 폐기만 제거 | `concurrentRefreshOfOneTokenSucceedsOnceAndRevokesTheWholeFamily` | 통과(생존), 실패 시험 0건 | 일치 |
| M04 | 이메일 인증 24시간: `ofHours(24)`→`ofHours(25)` | `emailVerificationTokenExpiresAtTwentyFourHoursAndLoginStaysBlockedUntilItIsConsumed` | 실패(시험 검출) | 일치 |
| M05 | 재설정 30분: `ofMinutes(30)`→`ofMinutes(31)` | `passwordResetTokenExpiresAtThirtyMinutesAndSuccessRevokesEverySession` | 실패(시험 검출) | 일치 |
| M06 | 재설정의 MFA challenge 폐기 생략 | `passwordResetMakesAnOutstandingMfaChallengeUnusable` | 실패(시험 검출) | 일치 |
| M07 | MFA challenge 5분: `ofMinutes(5)`→`ofMinutes(6)` | `mfaChallengeExpiresAtFiveMinutes` | 실패(시험 검출) | 일치 |
| M08 | TOTP step 단회 소비 조건(`last_accepted_step < ?`) 제거 | `totpStepAndRecoveryCodeCanBeUsedOnlyOnce` | 실패(시험 검출) | 일치 |
| M09 | recovery code 단회 소비 조건(`consumed_at IS NULL`) 제거 | `totpStepAndRecoveryCodeCanBeUsedOnlyOnce` | 실패(시험 검출) | 일치 |
| M10 | 가입 열거 응답: 기존 계정이면 `Action(false)` | `signupVerificationAndResetRequestsAnswerTheSameForKnownAndUnknownEmails` | 실패(시험 검출) | 일치 |
| M11 | JWT 알고리즘 허용 목록 `HS256`→`HS512` | `decoderAcceptsOnlyTheConfiguredHmacAlgorithm` | 실패(시험 검출) | 일치 |
| M12 | JWT 만료·발급 시각 검증 제거(issuer 검증 항상 성공) | `accessTokenIsAcceptedUntilItsExpiryPlusTheDefaultSixtySecondClockSkew` | 실패(시험 검출) | 일치 |
| M13 | 라우트 분류 시험: 분류 조건에 `false &&` 추가 | `everyMappedRouteIsPublicPrincipalScopedOrCoveredByAnOwnershipRule` | 실패(시험 검출) | 일치 |
| M14 | 기본 거부: `anyRequest().authenticated()`→`permitAll()` | `routesThatAreNotExplicitlyPublicRejectAnonymousRequests` | 실패(시험 검출) | 일치 |
| M15 | Buyer 소유 검사 생략 | `anotherAccountIsRefusedOnEveryOwnershipRoute` | 실패(시험 검출) | 일치 |
| M16 | Buyer 소유 양성 대조군: 소유 무관 거절 | `theOwnerPassesTheOwnershipRulesOnReadRoutesAndTheWrongRoleDoesNot` | 실패(시험 검출) | 일치 |
| M17 | 요청 본문 sellerId 소유 검사 제거 | `foreignIdentifiersInRequestBodiesAreRefusedWithoutSideEffects` | 실패(시험 검출) | 일치 |
| M18 | 중첩 상품 범위: `findByProductIdAndSellerIdForUpdate`→`findById` | `childResourcesOfAnotherSellerCannotBeReachedThroughOwnSellerPath` | 실패(시험 검출) | 일치 |

- 결과: 18건 중 17건 대상 시험 실패(재현), M03 1건 통과
- M03 근거: `findRefreshSessionForUpdate`의 `FOR UPDATE` 직렬화, 해당 분기 미도달, 도달 가능 분기(M02) 제거 변이의 실패
- 본문 문장 정정: "18개 모두 실패" → "17건 실패, 도달 불가 분기 1건 통과"
- 전 변이 복원 뒤 `cmp`·`git status` 깨끗

### 경계 변이의 이중 방어

- 24시간·30분 경계 변이(M04, M05) = `Duration` 상수 변이, 시험 검출
- 비교 연산자만 변이: Java 비교(`!now.isBefore(token.expiresAt())`)와 SQL 조건(`consumed_at IS NULL AND expires_at > ?`)의 상호 차단
- 단일 변이: 통과(동등 변이), 동시 변이: 실패

| 번호 | 변이 | 실패한 시험 수 | 실패한 시험 | `cmp` |
| --- | --- | --- | --- | --- |
| M02 | refresh: `familyExpiresAt` 비교만 `!isBefore`→`isAfter` | 0 | 0건(시험 통과) | 일치 |
| M05 | 이메일 인증 24시간: Java 비교만 `!isBefore`→`isAfter` | 0 | 0건(시험 통과) | 일치 |
| M06 | 재설정 30분: Java 비교만 `!isBefore`→`isAfter` | 0 | 0건(시험 통과) | 일치 |
| M04 | `consumeRefreshSession` false 시 family 폐기 제거(문서 기재) | 0 | 0건(시험 통과) | 일치 |
| M02b | refresh: `expiresAt`, `familyExpiresAt` 비교 둘 다 `isAfter` | 1 | `refreshTokenAndFamilyExpireExactlyAtTheirBoundaries` | 일치 |
| M05b | 이메일 인증 24시간: Java 비교·SQL 조건 둘 다 포함 비교 | 1 | `emailVerificationTokenExpiresAtTwentyFourHoursAndLoginStaysBlockedUntilItIsConsumed` | 일치 |
| M06b | 재설정 30분: Java 비교·SQL 조건 둘 다 포함 비교 | 1 | `passwordResetTokenExpiresAtThirtyMinutesAndSuccessRevokesEverySession` | 일치 |

- 해석: "경계 정확 거절" = 두 방어 중 하나의 존속 불변식, 시험은 둘 다 붕괴 시 검출
- 시험 헐거움 아님, 방어 2개
- refresh 7일 경계: SQL 조건 부재, Java 비교 단일 변이도 검출(M01)

### 새로 만든 추가 변이

- 원래 18건 외 변이, 같은 방식(1회 1개, 해당 시험 클래스, 복원 `cmp`)

| 번호 | 변이 | 실패한 시험 수 | 실패한 시험 | `cmp` |
| --- | --- | --- | --- | --- |
| M01 | refresh 7일 경계: `!isBefore(expiresAt)`→`isAfter` | 1 | `refreshTokenAndFamilyExpireExactlyAtTheirBoundaries` | 일치 |
| M03 | 재사용 분기의 family 폐기 제거 | 2 | `concurrentRefreshOfOneTokenSucceedsOnceAndRevokesTheWholeFamily`, `reusedRefreshTokenRevokesTheLatestTokenAndLeavesSiblingSessionsAlone` | 일치 |
| M07 | 재설정의 `revokeAllRefreshFamilies` 생략 | 1 | `passwordResetTokenExpiresAtThirtyMinutesAndSuccessRevokesEverySession` | 일치 |
| M08 | 재설정의 `revokeMfaChallenges` 생략 | 1 | `passwordResetMakesAnOutstandingMfaChallengeUnusable` | 일치 |
| M09 | MFA challenge 5분: SQL 조건 `expires_at > ?`→`>=`(세 곳) | 1 | `mfaChallengeExpiresAtFiveMinutes` | 일치 |
| M10 | TOTP step 단회 소비: `last_accepted_step < ?`→`<=` | 1 | `totpStepAndRecoveryCodeCanBeUsedOnlyOnce` | 일치 |
| M11 | recovery code 단회 소비: `consumed_at IS NULL` 제거 | 1 | `totpStepAndRecoveryCodeCanBeUsedOnlyOnce` | 일치 |
| M12 | 가입 열거: 재설정 요청의 없는 이메일 예외 | 1 | `signupVerificationAndResetRequestsAnswerTheSameForKnownAndUnknownEmails` | 일치 |
| M13 | 운영자 정지 컨트롤러의 `@ConditionalOnProperty` 제거(PR #677 결함) | 1 | `disabledAccountOperatorRouteCannotBeReachedWithABuyerToken` | 일치 |
| M14 | 기본 거부 `anyRequest().authenticated()`→`permitAll()` | 1 | `routesThatAreNotExplicitlyPublicRejectAnonymousRequests` | 일치 |
| M15 | 인터셉터의 `buyerRef` 소유 검사 생략 | 1 | `anotherAccountIsRefusedOnEveryOwnershipRoute` | 일치 |
| M16 | 인터셉터의 주문 seller 범위 검사 생략 | 2 | `anotherAccountIsRefusedOnEveryOwnershipRoute`, `theOwnerPassesTheOwnershipRulesOnReadRoutesAndTheWrongRoleDoesNot` | 일치 |
| M17 | `ownsBuyer` 항상 거짓(소유자 양성 대조군) | 7 | `anotherAccountIsRefusedOnEveryOwnershipRoute`, `childResourcesOfAnotherSellerCannotBeReachedThroughOwnSellerPath`, `disabledAccountOperatorRouteCannotBeReachedWithABuyerToken`, `everyMappedRouteIsPublicPrincipalScopedOrCoveredByAnOwnershipRule`, `foreignIdentifiersInRequestBodiesAreRefusedWithoutSideEffects`, `routesThatAreNotExplicitlyPublicRejectAnonymousRequests`, `theOwnerPassesTheOwnershipRulesOnReadRoutesAndTheWrongRoleDoesNot` | 일치 |
| M18 | `CampaignController`의 본문 `sellerId` 소유 검사 생략 | 1 | `foreignIdentifiersInRequestBodiesAreRefusedWithoutSideEffects` | 일치 |
| M19 | 중첩 상품 범위: `findByProductIdAndSellerIdForUpdate`→`findById` | 1 | `childResourcesOfAnotherSellerCannotBeReachedThroughOwnSellerPath` | 일치 |
| M20 | 분류 안 된 새 라우트의 `CampaignController` 추가 | 2 | `everyMappedRouteIsPublicPrincipalScopedOrCoveredByAnOwnershipRule`, `routesThatAreNotExplicitlyPublicRejectAnonymousRequests` | 일치 |
| M21 | JWT 디코더 허용 알고리즘 HS256→HS512 | 4 | `accessTokenIsAcceptedUntilItsExpiryPlusTheDefaultSixtySecondClockSkew`, `decoderAcceptsOnlyTheConfiguredHmacAlgorithm`, `decoderRejectsMalformedFamilyAndFailsClosedWhenFamilyLookupIsUnavailable`, `signedAccessTokenCarriesExpectedIdentityAndClaims` | 일치 |
| M22 | JWT 디코더의 만료·발급 시각 검증 제거(issuer만) | 1 | `accessTokenIsAcceptedUntilItsExpiryPlusTheDefaultSixtySecondClockSkew` | 일치 |

- 모든 추가 변이를 해당 클래스 검출(재현)
- owner 양성 대조군(M17): 클래스 시험 7건 실패, 조회 경로 붕괴

### H8 로그인 실패 경로 타이밍

- 탐침 `LoginTimingProbe`: 알려진 계정 40개, 워밍업 50회
  - 조건: U(없는 이메일), K(알려진 이메일 틀린 비밀번호), KC(같은 K 대조), 매 라운드 순서 혼합
- 호출: `AccountService.login` 직접, 조건당 400회
- 호스트 잠금: 시작 `load1` 6.08(≤12), 종료 4.37
- 다른 라벨 스택: `pool110` 1개, 활동량 미기록

| 구성 | U 중앙값 | K 중앙값 | KC 중앙값 | 짝 U−K 중앙값 | U/K | K−KC 중앙값 | MAD | 3×MAD | Mann–Whitney p | AUC |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 이번 재실행, 현재 코드 | 37.486ms | 38.087ms | 38.093ms | −0.670ms | 0.984 | 0.023ms | 0.773ms | 2.318ms | 1.28e−13 | 0.349 |
| 문서 원본(load1 27.89~32.41) | 126.125ms | 136.077ms | 136.687ms | −8.876ms | 0.927 | −2.041ms | 32.137ms | 96.411ms | 0.000643 | 0.430 |
| 이번 재실행, 더미 hash skip 변이 | 2.909ms | 37.976ms | 37.894ms | −35.114ms | 0.077 | −0.001ms | 0.820ms | 2.459ms | 2.44e−132 | 0.000 |
| 문서 원본, 같은 변이 | 16.831ms | 84.381ms | 84.954ms | −64.011ms | 0.199 | −0.820ms | 11.360ms | 34.081ms | 1.42e−125 | 0.013 |

- CSV 잔존: 조건 3 × n=400 행, 열 round/조건/지연 ms, 같은 분석 재현, 원본 값 소수점 일치(분석 계산 재현 ✓)
- 판정: 절대 지연의 호스트 부하 의존 3배 이상 차이(37ms vs 126ms)
- 이번 U−K −0.670ms(U 1.6% 빠름), 원본 −8.876ms(7.3%), 방향 동일
- 사전 규칙 기준 |효과| < control 3×MAD, 이번 |−0.670| < 2.318 충족, 원본 충족
- 통계 구별 p=1.28e−13, AUC 0.349
- dummy hash skip 시 −35.114ms ≫ 2.459ms, detector 울림
- 결정 유지: constant-time 무주장(ADR-0085), status/body 동일만 계약
- 미재현: 원본 절대값 126ms, 원본 고부하 호스트, 같은 코드 1/3 시간

### 신규·수정 테스트 28건과 `com.atlas.account.*`

| 범위 | 클래스(시험 수) | 결과 |
| --- | --- | --- |
| 신규·수정 28건 | `AccountCredentialLifecycleIntegrationTest`(9), `AccountOwnershipIntegrationTest`(7), `AccountJwtConfigurationTest`(12) | 28/28 통과, 실패 0, skipped 0 |
| `atlas-application`의 `com.atlas.account.*`·JWT | 위 3개 + `AccountAuthenticationIntegrationTest`(12), `AuthAttemptLimiterIntegrationTest`(8), `AccountSuspensionOperatorIntegrationTest`(1), `LoginConnectionPoolIntegrationTest`(2) | 51/51 통과 |
| `atlas-account` 모듈 | `AccountServiceTest`(23), `AccountSecurityConfigurationTest`(1), `AccountMfaSecretProtectorTest`(3), `SmtpAccountEmailSenderTest`(2) | 29/29 통과 |

- 합계 80/80 통과, 실패 0, skipped 0(`--no-build-cache cleanTest`, 캐시 재생 0건)

### 그 밖의 주장

| 주장 | 다시 실행한 것 | 판정 |
| --- | --- | --- |
| H9: `127.0.0.1:25` 연결 `Connection refused`, SMTP 환경 이름 부재 | 소켓 연결 | `127.0.0.1:25`·`localhost:25` 모두 `ConnectionRefusedError [Errno 61]`, 프로세스 환경 SMTP 이름 0. 재현 ✓(live SMTP external-blocked) |
| H6: 정적 어노테이션 집계 non-internal 98, internal 40, 합 138 | 컨트롤러 소스 `@Get/Post/Put/Delete/PatchMapping` 개수의 클래스 `@RequestMapping` 접두 집계 스크립트 | 98/40/138 동일. 런타임 96 = 69 + 10 + 17, `AccountOwnershipIntegrationTest` 단정(통과). 재현 ✓ |
| 전체 `clean check`(주장 표 "confirmed", 일회성 스크립트) | 설계상 제외: 전체 빌드 대신 해당 시험 80건·추가 변이 실행 | 재현 불가 아님, 운영 코드 무변경으로 전체 빌드 제외. 80개/추가 변이 실행, 확신도 유지 |

## 검증 상태

- `측정`: 2026-11-26 전체 재실행 80건 통과(실패 0, skipped 0, `--no-build-cache cleanTest`), 변이 18건 / 추가 변이 재현
- `측정`: H8 타이밍 조건당 400회, 워밍업 50회, 호스트 `load1` 6.08 이하
- `계산`: H8 짝 U−K 중앙값 −0.670 ms 대 3×MAD 2.318 ms, AUC 0.349로 차이 신호 미검출 폭
- `설계상 제외`: 전체 `clean check` 재실행(운영 코드 무변경, 해당 시험 80건 / 추가 변이로 대체), live SMTP 외부 차단
- `가정`: 공유 호스트 맥락, `load1` ≤12 잠금 내 실행
