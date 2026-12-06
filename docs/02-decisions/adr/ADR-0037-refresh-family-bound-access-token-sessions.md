# ADR-0037: Refresh family 세션과 token 폐기

- 상태: 채택
- 날짜: 2026-11-17
- 관련 이슈: [#291](https://github.com/Neo1228/ATLAS/issues/291)
- 관련 결정: D-082, D-086, D-095, ADR-0027

## 맥락

- ADR-0027: refresh token family의 DB 회전, 폐기. access JWT는 서명과 iss/aud/sub/iat/exp를 검증하고, `sid` claim의 refresh family/account 상태를 요청마다 DB에서 확인
- Logout은 현재 refresh family, password reset은 모든 family 폐기. 이미 발급된 JWT는 exp까지 유효
- 10분: 사용자 로그아웃, 계정 탈취 대응에 남는 권한 window
- 세션 family의 account, created_at, expires_at, revoked_at 보유
- access token 검증, 구매자 session 관리의 이 상태 재사용

## 결정

- **Family-bound access JWT**: access token의 서명된 sid claim에 refresh family UUID 포함
  - Login/MFA login의 새 family 생성, refresh rotation의 동일 family ID 재사용
  - JWT validator의 sub/sid UUID 형식과 signature/issuer/audience/iat/exp, family/account 상태 검증
- **요청 시 authoritative DB check**: protected request별 family PK, account 상태 lookup
  - family 존재와 계정 소속, revoked_at null, expires_at 미래, ACTIVE/email verified 확인
  - DB 장애, malformed claim 판정은 fail-closed
  - Cache 기반 폐기 지연 미추가
- **구매자 session inventory**: `GET /api/auth/sessions`의 현재 계정 유효 family 반환
  - 정렬 created_at DESC와 family_id DESC, 기본 20/최대 100, offset 최대 10,000 페이지
  - 현재 sid 표시
  - Refresh secret/hash, user-agent/IP fingerprint 미반환, 미저장
- **계정 범위 targeted revoke**: `DELETE /api/auth/sessions/{familyId}`의 (account_id, family_id) 조건 family, refresh rows 폐기
  - 다른 계정, 없는 family도 동일 idempotent 204 반환, 존재 여부 비노출
  - 본인 current family 폐기 허용
- **기존 lifecycle semantics**
  - logout: 해당 refresh family만 폐기
  - 비밀번호 reset/관리상 all-family revoke: 모든 family 폐기
  - 다음 HTTP 요청부터 해당 family JWT 401, sibling family 계속 유효
  - Refresh token reuse: 기존 정책대로 family 전체 폐기, 해당 family access JWT 무효화
- **세션 목록 index**: `V1__baseline.sql`의 `ix_refresh_family_active_account_created` partial covering index `(account_id, created_at DESC, family_id DESC) INCLUDE (expires_at) WHERE revoked_at IS NULL`(구 V37 migration은 baseline에 squash)
  - bounded active session list의 순서, filter 지원 목적
  - Access validation의 family PK lookup 사용

## 절충과 장애 동작

- 완전 stateless JWT 대비 protected request별 DB read 추가
- 즉시 multi-instance revocation consistency의 latency, DB QPS 지불
- cache invalidation complexity 회피
- 인증 DB lookup 실패 시 access token 미승인. DB 장애 중 인증 요청 실패 가능, DB pool health, latency, validation error rate 관측 필수
- JWT validation 통과 후 시작된 in-flight request의 진행 허용. Revocation은 subsequent request 즉시 적용, 수행 중 handler 미취소
- Session response의 device label 부재, 사용자의 createdAt/expiry만으로 sessions 구별
- User-agent/IP 기록 시 privacy, spoofing, retention 정책 필요로 제외

## 용량 가정

- 프로필: `P2` / `S1` — 결정 기준 프로필; 보호 요청마다 family PK / account 상태 DB lookup 1회 추가
- 실측: 로컬 JDK 21/PostgreSQL 18.6 Testcontainers, warm-up 25회 후 200건, access validation p50 0.349 ms / p95 0.487 ms
- 산정: DB QPS = 보호 요청률 `λ`; `S1` 463 RPS에서 `C = 463 × 0.000487 ≈ 0.23` in-flight, 평균 점유 `463 × 0.000349 ≈ 0.16` 연결; 연결 예산 `앱 × Hikari ≤ 60 × 0.8 = 48`
- 신뢰도: 측정(로컬 컨테이너, 200건); 누락 가정: production hardware, pool 경쟁, traffic SLA, 캐시 부재의 fail-closed 지연
- 상세: [capacity-claim-register](../capacity-claim-register.md#5-문서별-등록)

## 검증 근거와 한계

- PostgreSQL integration test의 2,501 family/account seed check, session-list plan 확인
- Local JDK 21 / PostgreSQL 18.6 Testcontainers, warm-up 25회 후 access-validation 200건
- p50 0.349 ms, p95 0.487 ms
- Session listing EXPLAIN의 `ix_refresh_family_active_account_created` Index Only Scan, 21 heap fetches
- 수치는 local container 측정, production hardware/connection pool/traffic SLA 아님
- Protected-request DB QPS는 요청률 비례. production-like load test, pool capacity 측정은 후속 운영 검증
- Logout의 sid/refresh-family 불일치 거부, targeted sibling-session revoke의 동시 idempotency
- Foreign account isolation, password-reset all-family revoke
- Refresh replay, disabled/missing/malformed claims, paging의 HTTP/JWT/PostgreSQL 검증

## 데이터 흐름

```mermaid
sequenceDiagram
    participant C as Client
    participant G as JWT Resource Server
    participant A as AccountService
    participant D as PostgreSQL
    C->>G: Protected request with access JWT(sid)
    G->>G: Verify signature, issuer, audience, exp and UUID claims
    G->>A: Validate(accountId, familyId)
    A->>D: Indexed active-family + account-status lookup
    D-->>A: Active / revoked / expired / disabled
    A-->>G: Valid or fail closed
    G-->>C: Continue or 401
    C->>G: DELETE /api/auth/sessions/{familyId}
    G->>A: Revoke only caller-owned family
    A->>D: UPDATE with account_id + family_id predicate
```

## 후속 작업

- production-like load/connection pool capacity 측정
- 401 vs infrastructure 503 error contract/metrics의 별도 운영 이슈 확정
- Device name, notification, signing-key rotation, OIDC 미포함
