# ADR-0140: JWT signing key rotation

- 상태: 채택
- 날짜: 2026-12-07
- 관련: [ADR-0027](ADR-0027-account-jwt-authentication.md), [#1105](https://github.com/Neo1228/ATLAS/issues/1105)

## 문제

access JWT는 HS256 단일 key와 고정 `kid`로 서명한다. key를 교체하면 이전 key로 발급한 10분 access token이 즉시 무효가 된다. 금융·커머스 운영에서는 key 교체와 rolling 배포 중에도 로그인 session을 유지해야 한다.

## 결정

- current key와 previous key를 함께 검증하는 key ring
- 새 token은 current key와 `atlas.security.jwt.signing-key-id`로 서명
- previous key는 `kid:Base64` 목록으로 받고, 만료 전 token 검증에만 사용
- key id는 `[A-Za-z0-9._-]{1,64}`, key는 HmacSHA256 32바이트 이상
- current id와 previous id 중복, 잘못된 Base64, 32바이트 미만 key는 기동 실패
- issuer와 audience 검증 유지
- subject, sid, iat, exp claim 검증 유지
- refresh family 활성 검증과 60초 clock skew 유지

## 대안

- 단일 key 유지: 교체 시 전원 재로그인. access token 10분과 refresh family가 있어 영향은 짧지만, 배포 중 401과 session 재인증 비용 발생
- 외부 JWKS/OIDC 전환: key 배포와 cache invalidation의 외부 위임 이 저장소의 인증 경계와 운영 의존이 커짐. 현재 규모에서 별도 서비스 도입 비용이 이득보다 큼
- previous key를 decoder에만 두고 encoder는 current만 사용: 선택. 서명 key 선택이 단순하고, previous key의 새 token 사용 0건

## 운영 순서

rolling 중 old 인스턴스가 새 kid를 모르면 새 token을 401로 거절한다. 그래서 두 단계로 나눈다.

1. 준비 단계: current key/id 유지, 새 key/id의 `ATLAS_JWT_PREVIOUS_SIGNING_KEYS` 추가
2. rolling 재시작: 모든 인스턴스의 새 key 검증, 새 token은 아직 old key 서명
3. 전환 단계: 새 key/id를 current, old key/id를 previous로
4. rolling 재시작: 새 token은 새 kid, 이전 token은 previous key 검증
5. access token 수명 10분·clock skew 60초 경과 뒤 previous key 제거. 제거 전 모든 인스턴스의 같은 key ring 수신 확인

## 실패 경로

- 준비 단계 생략: rolling 중 old 인스턴스가 새 kid token을 401로 거절
- previous key 누락: 교체 직후 이전 token 401. access token 만료 대기 또는 이전 key 복구
- current id 변경과 previous 미설정: 이전 token 전부 401
- 잘못된 Base64, 짧은 key, 중복 id: 기동 실패. 잘못된 key의 요청 수용 0건
- key id 불일치: `kid`로 key를 찾지 못해 401
- ephemeral key: 단일 인스턴스 로컬 전용. rotation 대상 아님

## 검증

- current kid token과 previous kid token을 같은 decoder가 수용
- 미등록 kid와 다른 key 서명 거절
- 중복 id, 구분자 없는 previous 항목, 32바이트 미만 key 기동 실패
- 기존 issuer, audience, 만료 skew, refresh family validator 회귀 테스트 유지
