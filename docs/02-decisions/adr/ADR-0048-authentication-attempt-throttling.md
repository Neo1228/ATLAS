# ADR-0048: 인증 시도 빈도 제한(고정 window)

- 상태: Accepted — 구현 추적: [#413](https://github.com/Neo1228/ATLAS/issues/413)
- 날짜: 2026-11-20
- 관련 결정: [ADR-0037](ADR-0037-refresh-family-bound-access-token-sessions.md)(session, token 경계), [ADR-0047](ADR-0047-abandoned-approval-deadline.md)(외부 신호 없이 남는 상태를 닫는 같은 원칙)

## 맥락

- 인증 엔드포인트 요청 빈도 제한 부재
- 애플리케이션, 리버스 프록시(`config/nginx`) `limit_req`/`limit_conn`/버킷 구현 부재
- 측정, 코드 확인 사실:
  - `AccountSecurityConfiguration` 인코더 `DelegatingPasswordEncoder("pbkdf2", Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8())`
  - 실제 구성 동일 인코더 `matches` 1회 10회씩 5라운드 측정
    - 결과 **47.7–58.3 ms, 중위 50.3 ms**(로컬 Apple Silicon, JDK 25, JIT warmup 3회 후)
  - 최초 기록 단일 라운드 55.8 ms, 반복 측정 편차로 범위/중위값 정정
  - 판단 근거는 절대값 아닌 **검증 1회의 수십 ms 규모**
  - `AccountService.login`의 존재 여부 은닉 비밀번호 **두 번** 검증, 로그인 1건당 CPU 최대 110 ms
  - `/api/auth/login`, `/api/auth/refresh`, `/api/auth/signup` 등 `permitAll()` 경로 시도 제한 부재
  - `requestPasswordReset`/`requestEmailVerification`: 인증 없는 호출, 호출마다 action token 생성, 메일 발송
  - `completeMfaLogin`: 챌린지 TTL 5분 내 6자리 코드 무제한 시도, 실패 시 챌린지 미소모
- 비밀번호 추측 방어의 PBKDF2 비용 단일 의존
- 그 비용의 공격자 동일 자원 소모, 소수 연결 로그인 지연 유발

## 결정

1. 두 축 분리
   - **주체(subject) 축**: 정규화 이메일, 한 계정 비밀번호/MFA 코드 추측 차단
   - **출처(origin) 축**: 클라이언트 주소, 한 출처 다계정 탐색/메일 대량 발송 차단
2. `auth_subject_bucket`(subject_key, scope), `auth_origin_bucket`(origin_key, scope) 고정 window 카운터
   - window 변경 시 같은 row 새 window 덮어쓰기, (주체 수 × window 수) 미증가, row 수 활성 사용자 수준 유지
3. 키의 SHA-256 축약값 저장, 카운터 이메일/주소 원문 미기록
4. 한도 확인 **비밀번호 검증 전** 시행
   - 검증 후 차단 시 CPU 고갈 허용
5. 거절 응답 기존 인증 실패(`INVALID_CREDENTIALS` → 401 `AUTHENTICATION_FAILED`) 동일 유지
   - 잠금 여부의 계정 존재 여부 노출 배제
6. 성공 인증 주체 카운터 삭제, 정상 사용자 window 끝 잠금 방지
7. 카운터 갱신, 실패 기록 `REQUIRES_NEW` transaction 분리
   - 인증 실패 호출 트랜잭션 rollback에도 시도 횟수 잔존, 한도 실효
8. MFA 주체 축 재사용, 한도 초과 시 챌린지 소모, 같은 챌린지 반복 시도 차단
9. 메일 발송형 엔드포인트 출처 축 공유
   - 한도 시 **메일 미발송**, 동일 성공 응답 반환
10. 오래된 카운터 별도 sweep 주기 삭제
    - 정확성 window 비교 담당, sweep 저장 공간 회수
11. 프록시 `limit_req` 보조용, 애플리케이션 제한 1차 방어선, 프록시 부재 환경 동작

## SSOT와 실패 처리

- 한도 판단 SSOT: DB 카운터(단일 인스턴스 메모리 카운터 replica 간 미합산 배제)
- 카운터 row 부재 시 한도 잔여 판정, sweep 직후 정상 동작
- **DB 오류 시 동작(명시적)**: `AuthAttemptLimiter`의 DB 예외 미삼킴, 전파
- `GlobalExceptionHandler.handleUnexpected`의 500 ProblemDetail 매핑, `requestId` ERROR 로그(코드 확인)
- 카운터 저장소 장애의 인증 거절(401) 아닌 **가시적 장애(500)** 표출
- 가용성보다 추측 방어 우선 방향 유지, 조용한 401 위장 배제
- 401 위장의 실제 장애 비밀번호 오류 오인, 운영자 원인 추적 방해, 사용자 재시도 반복
- 장애의 장애 표출 우위
- window 경계 정확한 sliding window 아님, 경계 최대 2배 허용
- 구현/저장 비용 단순, 요구 수준(추측 방어) 충분

## 동시성·확장·운영

- 카운터 갱신 `INSERT … ON CONFLICT DO UPDATE` 단일 statement, 동시 요청 같은 row 직렬화
- 다중 인스턴스 합산
- 주체 축 확인 인덱스 탐색 1회, 출처 축 소비 upsert 1회
- 인증 경로 `REQUIRES_NEW` transaction 2개(확인, 기록) 추가
- **실측(로컬, [EXP-040](../../03-experiments/EXP-040-auth-throttle-cost.md))**: 실제 스키마 동일 SQL 200회 반복 → **0.711–0.738 ms/시도**(중위 0.712 ms, 3라운드)
- 조건: PostgreSQL 18.6 컨테이너, `synchronous_commit=on`, `fsync=on`, 같은 호스트 클라이언트(2 transaction/시도)
- 서버 내부 SQL 비용 0.045 ms/시도(2000회, 3라운드), 대부분 transaction/round-trip 비용
- PBKDF2 검증 1회(47.7–58.3 ms)의 약 1.2–1.5%, 한도 확인의 검증 선행 이득 상회
- 측정 한계: 로컬 단일 호스트, 합성 반복
- 운영 변수: 네트워크 RTT, 풀 경쟁, 풀 포화 시 이 비용 증가
- 이 경우 `pool-budget-per-replica`, 인증 경로 대기 동시 관측
- 설정: `atlas.auth.throttle.window`(기본 `PT15M`), `subject-limit`(10), `origin-limit`(60), window/한도 배포 후 실패 분포 조정
- 관측: 거절 기존 인증 실패 metric 포함, 회수 `atlas.auth.throttle.purged` 기록

## 용량 가정

- 프로필: `P2` / `S1` — 결정 기준 프로필; 한도 확인은 비밀번호 검증 선행, 인증 경로 `REQUIRES_NEW` transaction 2개 추가
- 실측: PBKDF2 `matches` 47.7~58.3 ms(중위 50.3), 로그인 1건 2회 검증 최대 110 ms; 한도 SQL 0.711~0.738 ms/시도(중위 0.712, 3라운드)
- 산정: 로그인 1건 CPU 0.11초 → 코어당 `1 ÷ 0.11 ≈ 9.1/s`(100% 가정), 사용률 0.7이면 6.4/s, app 4 CPU에서 약 25/s(추정); 한도 비용은 검증 1회의 1.2~1.5%
- 신뢰도: 측정(로컬 컨테이너); 누락 가정: 네트워크 RTT, pool 경쟁 / 포화, 로그인 도착률, window 경계 2배 허용
- 상세: [capacity-claim-register](../capacity-claim-register.md#adr-0048)

## 검증

- `AuthAttemptLimiterIntegrationTest` 실제 PostgreSQL 다음 검증
- 잘못된 비밀번호 3회 후 올바른 비밀번호 거절, 응답 PBKDF2 2회(약 100 ms)보다 빠름(60 ms 상한)
- 한도 확인의 검증 선행 확인
- 성공 로그인 후 카운터 0, 재로그인 허용
- window 경과 시 운영자 개입 없는 자동 해제
- 저장 키 이메일, 주소 원문 미포함
- 출처 한도의 주체 간 공유(한 출처 다계정 시도 차단)
- 한도 소진 시 메일 요청 거절
- 오래된 카운터 sweep 삭제
- `counterStoreFailureIsVisibleAsAServerErrorNotAsAFakeCredentialRejection`: 카운터 테이블 일시 불가 실제 저장소 오류 주입 → 응답 401 아닌 **500 `INTERNAL_ERROR`**
- 장애의 인증 실패 위장 배제 SSOT 주장 코드 고정
- 측정 위생: 검증 비용 단일 측정값 아닌 5라운드 반복 범위(47.7–58.3 ms) 기록
- 최초 기록 단일 값 55.8 ms의 편차 은폐, 과대 확정

## 대안과 trade-off

| 대안 | 채택하지 않은 이유 |
| --- | --- |
| 인메모리 버킷(Bucket4j 등) | replica별 미합산, 다중 인스턴스 한도 replica 수 비례 증가 |
| Redis | 새 인프라, 운영 비용, 현재 규모 측정 필요 부재, DB 처리량 충분 |
| 프록시 `limit_req`만 사용 | 프록시 부재 환경 무방비, 계정 단위 추측 미차단 |
| Sliding window log | 정확성 대비 요청별 row 저장/쓰기 비용 과다, 고정 window 요구 충족 |
| 실패 시 계정 잠금(운영자 해제) | 정상 사용자 공격자 잠금 위험, 시간 기반 자동 해제 안전 |
