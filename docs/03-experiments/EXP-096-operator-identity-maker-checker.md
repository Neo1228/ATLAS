# EXP-096: 운영자 신원과 승인자 분리 규칙

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 질문: 프로필 검증과 지급 승인의 동일인 금지를 어디까지 강제할 것인가
  - 신원 모델: 변경 범위
  - 강제 수단: service 검사, 조건부 SQL, DB trigger 중 경쟁 조건과 우회 경로에서 깨지지 않는 것
- 상태: 실험 완료(로컬)
  - 사전 등록: 가설/위협 모델/통제/표본 크기를 실행 전 커밋 `docs(experiments): ... (EXP-096, #651)`으로 기록
  - 사후 기록: 결과/판정/한계는 이후 커밋, 가설 표 무수정
  - 원본 출력(TSV/로그/변이 로그): 저장소 밖, 문서에는 집계만
  - 재현: 아래 "재현" 절
- 날짜: 2026-11-25
- 관련: [ADR-0078](../02-decisions/adr/ADR-0078-payout-operator-controls-production-gate.md), [ADR-0085](../02-decisions/adr/ADR-0085-v1-scope-channel-operator-and-payout-decisions.md), [ADR-0027](../02-decisions/adr/ADR-0027-account-jwt-authentication.md)
- 관련: [ADR-0057](../02-decisions/adr/ADR-0057-financial-operation-outbox-and-payout-reconciliation.md), [Issue #651](https://github.com/Neo1228/ATLAS/issues/651)
- 기준 커밋: `origin/main` 82345acd

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | 1,048 tests |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Security rule tests; no load |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 문제

- Seller 지급 경로 운영자 인증: 설정값 1개(username, password)
- 결과 1: 감사 행 actor가 모든 운영자에게 같은 문자열
- 결과 2: 프로필 검증 계정과 그 프로필 지급 승인 계정의 동일성 차단 불가
- 영향: Live 지급 개시 시점의 운영(내부자 단일 행위자 사기, 사후 책임 추적)
- 현재: Sandbox, feature flag off, 움직이는 돈 0(가정, ADR-0078)
- 발생 빈도/금액: 측정 불가로 미기재

## 코드에서 읽은 사실 (기준 커밋, 실행 아님)

- 운영자 chain: `SettlementPayoutOperatorSecurityConfiguration` HTTP Basic 단일 사용자, `InMemoryUserDetailsManager` 1명
- actor: 컨트롤러가 `Principal.getName()`을 service에 전달
- 프로필 검증 기록: `seller_payout_profile.verified_by`(현재 행), `seller_payout_profile_action`의 `PROFILE_VERIFIED`(actor, `profile_version`)
- `verify`: `PENDING_REVIEW` → `ACTIVE`, `profile_version` +1, 새 버전 `PROFILE_VERIFIED` 행
- `submit`: Seller의 수취 계정/국가 변경 시 버전 +1, `verified_by` 초기화
- 지급 승인: `PayoutDispatchApprovalCommitService.approve` 1 트랜잭션에서 상태 전이/outbox(`settlement_payout_dispatch_outbox.profile_version` 묶음)/`PAYOUT_APPROVED` 행
- 지급 승인: 검증자 미판독
- account 모듈 보유: 사람별 `user_account`(PBKDF2 `DelegatingPasswordEncoder`) / `AuthAttemptLimiter` / 선택형 TOTP MFA(`account_mfa_secret`, D-084) / refresh family 폐기 / 계정 정지
- ADR-0078의 "앱에 MFA 부재": 운영자 Basic chain 한정, account 로그인 예외(코드 읽기만, 실행 검증 없음)
- 로그인: buyer 연결 계정만 통과(`AccountServiceImpl.login`), 운영자 계정도 일반 가입 경로
- 다른 운영자 chain(계정 정지/결제 복구/PayPal 보고서/웹훅): 각각 단일 설정 자격 증명

## 위협 모델 (돈이 외부 계정으로 나가는 경로)

| # | 위협 | 공격 | 이번 변경 범위 | 가설 |
|---|---|---|---|---|
| T1 | 내부자 단일 행위자 사기 | 자기 수취 계정 프로필 검증 후 같은 계정 승인 | 포함 | H1, H2, H3 |
| T2 | 자격 증명 공유 | 두 사람이 한 자격 증명 사용, 감사 구분 불가 | 신원 모델로 포함 | H6 |
| T3 | 승인 재전송 | 승인된 지급 재전송, 중복 송금/감사 오염 | 기존 멱등 경로와 검증자 재전송 거절 | H5 |
| T4 | 검증/승인 사이 상태 변화(TOCTOU) | 검증 뒤 프로필 변경, 규칙의 다른 버전 검증자 판독 | 포함 | H2 |
| T5 | 요청 본문 권한 상승 | 본문 `actor`로 타인 위장 | 포함 | H6 |
| T6 | 훔친 일반 사용자 JWT | Buyer/Seller 토큰으로 운영자 경로 호출 | 포함 | H8 |
| T7 | 해제/정지 운영자의 잔여 토큰 | access token 10분 내 사용 | 요청별 DB 권한 확인 | H8 |
| T8 | 운영자 둘의 담합 | 검증자/승인자 공모 | **미포함**(4-eyes는 공모 미차단) | 미해당 |
| T9 | DB 권한 내부자 | 감사 행/trigger 직접 수정 | **미포함** | 미해당 |

## 가설

- 판정: 개수와 불변식만, 공유 Mac의 시간 값은 맥락

| # | 가설 | 반증 조건 | 지표 | 기대값 | 결정 |
|---|---|---|---|---|---|
| H1 | 사람별 신원 시 `PROFILE_VERIFIED` actor와 같은 actor의 `PAYOUT_APPROVED` 행 DB 거절(Java 미경유 INSERT 포함) | 1건이라도 저장 | 위반 행/시도 | 0/n | DB 강제 여부 |
| H2 | 현재 행 판독은 버전 이동 미탐, 묶인 버전 판독은 탐지 | 현재 행 규칙 미탐 또는 버전 규칙 미탐 | 끼어들기 n회 위반 행, 변형별 | 현재 행 n/n, 버전 0/n | 판독 값 |
| H3 | 경쟁 조건에서 S/C/T 모두 0건, 차이는 우회 INSERT(S/C 통과, T 거절) | S/C의 우회 거절 또는 T의 우회 통과 | 변형/시나리오별 위반 행 | 결과 표 | 수단 선택 |
| H4 | 두 사람 동시 승인 시 `PAYOUT_APPROVED` 1건/outbox 1행, 진 쪽 202/409, 두 번째 승인 행 0건 | 1라운드라도 승인 행≠1 또는 outbox≠1 | 라운드당 행 수 | 전 라운드 1, 1 | 직렬화 신뢰 |
| H5 | 검증자의 승인 재전송(다른 key) 거절, 승인자의 같은 key 재전송은 같은 응답/행 불변 | 검증자 재전송 2xx 또는 정당 재시도 행 증가 | 상태 코드, 행 수 | 403, 행 불변 | 재전송 규칙 |
| H6 | actor=인증 principal, 본문 actor 무시, 대조는 동일 문자열 | actor≠principal | 불일치 행/요청 | 0, 대조군 구분 불가 | 신원 모델 해결 |
| H7 | Basic 복원, 문자열 actor 미적용, migration additive | rollback 모드 기존 테스트 실패 또는 기존 행 변경 | 기존 payout 테스트, V5 전후 행 수/해시 | 전부 통과, 동일 | rollback 가능 |
| H8 | 토큰 없음 401, 일반/MFA/해제 403×3, 정지 401, service 미호출 | 2xx 또는 service 호출 | 경우별 코드/service 호출 수 | 결과 표 | 신원 경계 |
| H9 | `MANUAL_PAYOUT_SENT`는 `APPROVED` 행위자와, `CONFIRMED`는 `SENT` 행위자와의 분리 필요 | 같은 사람 통과 또는 다른 사람 거절 | 시나리오 결과 | 같은 사람 0건 | 쌍별 4-eyes |
| H10 | trigger 조회는 seller_id 접두 인덱스, INSERT 비용은 trigger 부재와 같은 자릿수 | EXPLAIN 전체 스캔 또는 자릿수 이상 | EXPLAIN 노드, 삽입 p50/min/max | Index Scan, 같은 자릿수 | trigger 채택 |

## 통제

- 변경 없음 대조(a): 기준 커밋 코드로 같은 자격 증명 검증/승인 실행, 현재 동작(모두 성공/actor 동일) 기록
- 음성 대조(b-1): D0(규칙 없음)에서 같은 사람 흐름 성공 → 탐지기 작동
- 음성 대조(b-2): 현재 행 규칙 N이 끼어들기에서 위반 미탐 → 하네스 끼어들기 실재
- 음성 대조(b-3): 통합 테스트에서 rollback flag로 규칙 off 시 같은 사람 흐름 성공
- 하네스 우선: 위 기대와 다르면 결과 사용 전에 하네스 수정
- 전후 비교(c): 같은 `postgres:18.6`, 시드, 시나리오로 기준 커밋/변경 후 실행, 워밍업 제외

## 표본 크기

- 끼어들기/우회: 변형당 n=200, 0/200이면 95% 상한 3/200 = 1.5%
- 상한 범위: 이 하네스의 끼어들기 한정
- H4: 앱 수준 100라운드(0/100이면 상한 3%), 변형별 SQL 200라운드
- CI: `check` 3라운드, 환경 변수로 증가
- n 근거: 안전성은 "검증자 행 불변, outbox 버전 묶음" 불변식, 반복은 반증 시도
- 미증명: 반증 부재를 "안전"으로 미기재
- 시간: 최소/중앙/최대만 보고, 판정 미사용
- 순서: 라운드마다 무작위 혼합

## 교란 요인 기록

| 요인 | 배제 |
|---|---|
| 첫 실행 효과(캐시/계획 캐시) | 워밍업 라운드 폐기 |
| 다른 에이전트의 Docker/CPU | 실행 전후 `uptime`과 `docker stats --no-stream` 기록, 시간 미판정 |
| 하네스 버그(끼어들기 미발생) | 음성 대조 (b) 증명 |
| 라운드 간 데이터 오염 | 라운드마다 새 UUID 시드, 라운드 id 단위 집계 |
| 스레드 시작 편향 | `CyclicBarrier`/advisory lock 동시 해제, 라운드마다 시작 순서 무작위 |
| 멱등 key 충돌 | key를 라운드/행위자 단위 유일 |
| 타 제약의 거절 | 오류 constraint 이름/상태 코드 단정 |

## 계층

- 관찰 순서: 앱 응답(상태 코드/오류 code)/감사 행 수 → PostgreSQL(행/`pg_locks`/`pg_stat_activity`/EXPLAIN)
- 하위 층(네트워크/런타임/컨테이너): 앱/DB 층 미설명 결과 시에만
- 멈춘 층과 이유: 결과 절

## 대안 (실행 전 가설 비교)

| 안 | 비용 | 위험 | 비고 |
|---|---|---|---|
| A0 미실시(ADR-0078 (a) 유지) | 0 | gate 7 미결, 동일인 검증/승인 차단 불가 | V1 Sandbox라 돈 0, Live 전 조건 선폐쇄 |
| A1 IdP/gateway 신원(ADR-0078 (c-2)) | 인프라 도입/운영, 저장소 밖 | 일정 불명 | 신원/MFA/회전/잠금 일괄, 규칙/강제는 여전히 필요, A1과 비배타 |
| A2 설정 Basic 사용자 N명 | 코드 소규모 | 비밀번호 환경 변수, 회전/잠금/MFA 부재, 재배포 | |
| A3 Basic을 `user_account` 해시로 검증 | 소규모 | 온라인 추측 한도 부재, 32자 무작위보다 취약 | |
| A4 account JWT + 운영자 권한 표 | 표 1개, 권한 변환기, 운영 절차 | 계정 buyer 연결 필요, 첫 운영자 부여는 DB 작업 | 기존 해시/한도/TOTP/세션 폐기 재사용 |

- 강제 수단 변형: D0 규칙 없음(음성 대조) / S service 검사(검증자 조회 후 별도 INSERT)
- 변형 계속: C 조건부 SQL(`INSERT ... SELECT ... WHERE NOT EXISTS`) / T trigger(outbox 버전 묶인 검증자) / N 현재 profile 행 trigger

## 사전 부검 (운영 실패 방식)

| # | 실패 | 감지 | 대응 |
|---|---|---|---|
| F1 | 운영자 0명(부여 누락/MFA 미등록/정지) | 시작 시 활성 운영자 0이면 WARN, 401/403 비율 | 부여 SQL, rollback flag |
| F2 | 소규모 팀의 정당 승인 차단 | 403 `SEPARATION_OF_DUTIES` 로그/응답 | 두 번째 운영자, 긴급 rollback flag |
| F3 | 권한 해제자 미적용으로 규칙 off | 해제는 `revoked_at`만, trigger는 행 존재만 확인 | 테스트 고정 |
| F4 | `ON CONFLICT DO NOTHING` 재시도에 BEFORE trigger 선행 403 | H5 테스트 | INSERT 전 `matches` 반환 확인 |
| F5 | V4/V6 migration 순서 충돌 | Flyway validate, CI | 병합 순서 조정 |
| F6 | DB 오류 문구 변경으로 403이 500 | 상태 코드 단정 테스트 | constraint 이름/SQLSTATE 단정 |
| F7 | JWT 10분 수명의 운영 불편 | 사용자 피드백 | 안전 문제 아님, 기록만 |
| F8 | 운영자 계정의 Buyer 신원 혼합 | H8 | 전용 메일함 절차 |

## 되돌리기 훈련 계획

- flag 훈련: `identity=shared-credential` 기동, Basic 동일인 흐름 성공을 테스트로 확인
- migration rollback: V5는 새 표/함수/trigger만, `DROP TRIGGER`/`DROP FUNCTION`/`DROP TABLE` 실제 실행, 기존 흐름 확인
- additive 확인: 기준 커밋 코드의 V5 스키마 동작을 기존 payout 통합 테스트로 확인

## 계획한 실험

- E1 SQL 비교(H1, H2, H3와 H10): SQL 하네스(PR 제외 "삭제한 파일의 내용" 절), 라벨 `atlasexp=h7` 컨테이너 1개
- E2 앱 통합(H1, H4~H9): PostgreSQL Testcontainers
- E2 범위: 동일인 거절/타인 성공/동시 승인/재전송/본문 actor 무시/음성 대조/변이
- E3 기준 커밋 대조(통제 a): 기준 worktree에서 같은 자격 증명 검증/승인 성공, actor 동일 기록

## 환경

- 호스트: macOS arm64, Colima VM(8 CPU, 약 13 GB), 다른 에이전트 6명과 공유
- load average: 20~152, 시간 값은 맥락, 판정은 개수/불변식
- 스택: PostgreSQL 18.6(`postgres:18.6`, 기본 설정), JDK 25, Spring Boot Testcontainers
- 기준 커밋: `82345acd`
- E1 컨테이너: `atlasexp=h7` 1개 생성/삭제(실행 뒤 같은 label 0개)

## 결과

### E3 기준 커밋 대조, 공유 자격 증명

- 대상: 기준 커밋 코드의 일회용 탐침(저장소 밖), 같은 자격 증명으로 검증/승인, 라운드마다 동시 승인 2건

| 지표 | 결과(n=100 라운드) |
|---|---|
| 같은 자격 증명 검증/승인 성공 | 100/100 |
| 검증자/승인자 actor 동일 문자열 | 100/100 |
| 라운드당 `PAYOUT_APPROVED` 2건 | 100/100(합계 200행, outbox 100행) |

- 관찰 1: 문제 (1)/(2) 재현
- 관찰 2(사전 등록 밖 발견): 동시 승인 진 쪽도 `PAYOUT_APPROVED` 1행 추가
- 돈 이동: 1회(outbox PK 1행)
- 감사 이력: "승인 2건"으로 거짓
- H4 기대("정확히 1건"): 기준 코드 100/100 라운드에서 거짓
- H4 판정: "수정 전 반증, 수정 후 확인"

### E1 SQL 수준 강제 수단 비교

- 표 값: "저장됨(위반 통과)/규칙 거절/다른 오류", n=200씩
- 변형: D0 규칙 없음 / S service 검사 / C 조건부 SQL / T V5 trigger / N 현재 profile 행 trigger
- S/C/T: outbox 묶인 버전 검증자 판독

| 시나리오 | 기대 | D0 | S | C | T | N |
|---|---|---|---|---|---|---|
| x0 정당 승인(다른 사람) | 전 변형 통과 | 200/0/0 | 200/0/0 | 200/0/0 | 200/0/0 | 200/0/0 |
| x1 같은 사람 | D0만 통과 | **200**/0/0 | 0/200/0 | 0/200/0 | 0/200/0 | 0/200/0 |
| x2 승인 중 프로필 다음 버전 | D0/N만 통과 | **200**/0/0 | 0/200/0 | 0/200/0 | 0/200/0 | **200**/0/0 |
| x3 직접 INSERT(검증자=승인자) | D0/S/C 통과 | **200**/0/0 | **200**/0/0 | **200**/0/0 | 0/200/0 | 0/200/0 |

- 음성 대조: D0가 x1/x2/x3에서 600/600 위반 통과, N은 x2에서 200/200 통과
- x0 정당 승인: 전 변형 200/200 통과, 과잉 거절 부재
- 다른 오류: 전 칸 0, 거절 원인은 타 제약 아님
- H1 확인: T의 x1/x3 위반 행 0/200씩(상한 3/200 = 1.5%), x3은 Java 미경유 INSERT, 통합 테스트 직접 INSERT도 거절
- H2 확인: N은 x2 200/200 미탐, T/S/C는 0/200, 사전 등록 반증 조건("현재 행 규칙 미탐") 미발생
- H3 확인: 경쟁 조건 x2에서 S/C/T 0/200, 차이는 x3(S/C 200/200 통과, T 0/200)
- H3 범위: S/C는 dblink SQL 모형(Java 서비스 아님), 결론은 메커니즘 종류 한정
- 동일 결과 이유: 두 INSERT가 서로를 보지 않는 설계(검증자 행 선커밋/불변)
- 동시 요청 경쟁: 설계상 제외(같은 사람의 검증/승인 동시 요청, approve는 `requireActiveRecipient`의 비ACTIVE 409 종료 — 코드 읽기)

### E2 앱 수준 통합 테스트

- 대상: `PayoutOperatorMakerCheckerIntegrationTest`(8건)
- 기준 커밋 대조: 변경 전 코드에 운영자 account 부재로 E3 사용

| 가설 | 관찰 | 판정 |
|---|---|---|
| H1 같은 사람 승인 거절 | 검증자 승인 403 `SEPARATION_OF_DUTIES`, 행 0, 지급 `REQUESTED` 유지, 직접 INSERT 거절 | 확인(n=1 결정적) |
| H4 두 사람 동시 승인 | 100 라운드: 승인 1, outbox 1, 거절 100/100, 202 200/200, 위반 0/100 | 수정 전 반증, 수정 후 확인 |
| H5 재전송 | 같은 key 202/행 불변, 검증자의 다른 key 재전송 403 | 확인(n=1) |
| H6 actor는 principal | 저장 actor=승인자 account id, 본문 `actor` 무시, 대조는 동일 문자열 | 확인 |
| H7 되돌리기 | Basic chain 기존 보안 테스트 통과, 문자열 actor 미적용, SQL rollback은 아래 | 확인(한계 절) |
| H8 인증 경계 | 토큰 없음 401, 일반 403, MFA 미등록 403, 권한 해제 403, 비활성 401, 정상 200 | 확인(service 호출 수 미단정) |
| H9 수동 지급 쌍 | 승인자 송금 기록 403/타인 200, 송금 기록자 확인 403/승인자 200 | 확인 |
| 추가: 수취 account=검증자 | 자기 account가 수취인 프로필 검증 403, `PENDING_REVIEW` 유지, 타 운영자 200 | 코드 읽기로 틈 발견/폐쇄 |
| 추가: 묶인 버전 | outbox v2/프로필 v4에서 v2 검증자 거절, v4 검증자 통과 | 확인 |

- H4 세부 1: 100 라운드 / 승인 행 1(100/100) / outbox 1(100/100)
- H4 세부 2: 검증자 거절 100/100 / 승인자 202(200/200) / 위반 0/100 / 95% 상한 3%
- H10 지표: 최소, p50, p95, 최대
- 변이: M5, M6, M7
- 변이: H5, V5
- 음성 대조(b-3): trigger off에서 같은 사람 검증/승인 202, `finally`로 복구

### H7 migration 되돌리기 훈련

- 시드: V1~V4 / 지급 50건 / 감사 50행 / 사용자 등 / 관련 표 행 해시
- 순서 1: V5 적용, 해시 동일, 기존 actor 감사 INSERT 통과
- 순서 2: `undo.sql`, trigger/함수/표/인덱스 0개, 해시 동일, V5 재적용 성공
- 해시 동일 의미: V5의 기존 행 무변경
- 범위: additive 확인. 되돌린 뒤 기준 Java 코드 실행은 설계상 제외(rollback SQL·행 해시가 대체 근거)

### H10 trigger 비용과 실행 계획

- 계획: 다른 Seller 감사 행 200,000개, `EXPLAIN (ANALYZE, BUFFERS)`
- 노드: `settlement_payout`/`settlement_payout_dispatch_outbox` PK Index Scan, `ix_seller_payout_profile_action_created`(seller_id 접두) Bitmap Index Scan, 전체 스캔 0, 버퍼 10
- INSERT 시간(µs, 3000건, 순서 무작위, 공유 호스트)
- trigger 없음: min 16 / p50 21 / p95 89 / max 1,196
- trigger 있음: min 31 / p50 41 / p95 172 / max 2,060
- 같은 자릿수(약 2배, 20 µs 안팎), 판정은 계획 노드 종류
- 계산: trigger p95 172 µs 대 외부 호출·PBKDF2 수십 ms 가정으로 요청 시간 대비 무시 가능성

### 변이 검증

- 절차: 규칙 1개 위반, `--no-build-cache` 실행, 복구, `cmp`

| 변이 | 결과 | 실패 테스트 |
|---|---|---|
| M1 trigger 승인 분기 제거 | 실패 2건 | 같은 사람 승인 거절, 동시 승인 |
| M2 승인 행 항상 `PAYOUT_APPROVED` | 실패 1건 | 동시 승인(2행) |
| M3 unique → 일반 인덱스 | 실패 1건 | 같은 사람 승인 거절 |
| M4 converter 항상 운영자 권한 | 실패 1건 | 운영자 인증 경계 |
| M5 수취 account trigger 제거 | 실패 1건 | 자기 프로필 검증 거절 |
| M6 수동 송금 규칙 제거 | 실패 1건 | 수동 지급 쌍 |
| M7 묶인 버전 조건 제거 | 처음 통과, 추가 테스트 후 실패 1건 | 묶인 버전 |

- M7 생존 의미: 앱 테스트에 "프로필 버전 이동" 부재, E1(SQL)뿐

## 교란 요인 결과

| 요인 | 결과 |
|---|---|
| 호스트 공유(Docker/CPU) | load 20~152, 첫 실행 23건 `Connection refused`, 재실행 통과, 원인 미확정, 시간 미판정 |
| 하네스 버그 | D0/N 위반 통과와 기준 100/100 2행, 수정 후 진 쪽 경로 미구분 |
| 빌드 캐시 | 첫 기준 실행 `FROM-CACHE` 재사용, `--no-build-cache` 재실행 결과 사용 |
| 라운드 간 오염 | 새 UUID 시드, key는 라운드/행위자별 유일 |
| 시작 편향 | `CyclicBarrier` 동시 시작, 시작 순서는 라운드마다 미변경 |
| 기준/변경 후 차이 | 기준 2스레드(동일 자격 증명), 변경 후 3스레드(검증자 1/승인자 2) |

## 대안 비교의 결론

| 안 | 결론 |
|---|---|
| A0 미실시 | 기각: 기준 100/100 성공/동시 승인 2행, Sandbox 무돈 반론 유효, Live 개시 미주장 |
| A1 IdP 신원 | 후속: trigger/UUID actor 규칙 유지, converter만 교체, 저장소에 IdP 부재 |
| A2/A3 Basic 다중/해시 재사용 | 기각: 온라인 추측 한도/MFA 부재 |
| A4 account JWT/권한 표 | 선택: 해시/한도/TOTP/세션 폐기 재사용, 요청별 해제 반영 |
| 강제 수단 | trigger 선택(x3 차이), service 검사는 보조로도 미채택(규칙 중복) |

## 사전 부검 결과

| # | 결과 |
|---|---|
| F1 운영자 0명 | 시작 WARN 미구현, 표 공백 시 전 경로 403, 운영 절차 문서 기재 |
| F2 소규모 팀 차단 | 운영 절차 "운영자 2명 이상", 긴급 우회는 rollback flag |
| F3 해제 시 규칙 off | trigger는 권한 표 미판독, 해제에도 규칙 유지 |
| F4 BEFORE trigger 재시도 403 | 같은 key/사실 재시도는 INSERT 전 `matches` 반환, H5 확인 |
| F5 migration 번호 충돌 | V5만 사용, 병합 전 `origin/main` 재확인 |
| F6 500 매핑 | SQLSTATE 23514/이름 `_separation_of_duties` 확인 후 403, 테스트 확인 |
| F9 V5 인덱스 중복 행 실패 | 기준 코드의 중복 승인 행 확인, 배포 전 점검 쿼리를 ADR-0092에 기재, 실제 DB 실행은 설계상 제외(점검 쿼리가 대체) |

## 계획에서 바뀐 것

- H4: "정확히 1건" 예상과 달리 기준 100/100이 2행, 수정(진 쪽 `PAYOUT_APPROVAL_REPLAYED`)과 unique 인덱스 추가(계획 밖)
- 위협 모델 밖 "운영자 account=수취 account"를 코드 읽기로 발견, trigger 1개 추가
- H9: 사전 등록대로, `MANUAL_PAYOUT_CONFIRMED` 이전 단계를 `MANUAL_PAYOUT_SENT`로 확정
- E1 n=200, 앱 반복 100(기본 3은 `check`용, `H7_ROUNDS` 증가)
- 판정 기준: 무변경

## 한계 (확인하지 못한 것)

- 동시 승인: 단일 JVM MockMvc, 다중 인스턴스, 네트워크 지연, 실제 HTTP 경계는 설계상 제외
- 성능: 지급 승인 규모(드문 요청) 한정, 높은 동시성 INSERT 처리량은 설계상 제외(승인 빈도 근거)
- TOTP: converter는 등록만 요구, 로그인 인증 수단(JWT claim 부재) 미검사, 등록 행 직접 삽입
- rollback flag: WebMvc 슬라이스만, 앱 전체 기동은 설계상 제외(슬라이스 시험이 대체)
- V5 스키마에서 기준 Java 코드 실행은 설계상 제외(SQL·슬라이스 시험이 대체 근거)
- 계정 2개 보유 우회 미차단, 담합/DB 권한자/잠금/회전 정책 범위 밖
- 타 운영 조치(재큐/provider 검토 해소/레거시 무이체 확인/취소) 4-eyes 미적용, 이유는 ADR-0092 쌍별 표
- 시간 값: 공유 호스트 맥락

## 검증 상태

- `측정`: 단일 JVM MockMvc 보안 슬라이스 2건 / actor 규칙 시험, trigger 비용 min 31 / p50 41 / p95 172 / max 2,060 µs
- `계산`: trigger p95 172 µs와 외부 호출 / PBKDF2 수십 ms 가정으로 요청 시간 대비 무시 가능성성
- `설계상 제외`: 다중 인스턴스 / 실제 HTTP 경계 동시 승인, 앱 전체 기동 rollback flag, V5 스키마 기준 Java 코드, 고동시성 INSERT 처리량(승인 빈도), MFA 로그인 강제(등록만 요구), `Connection refused` 23건 원인 분석
- `운영 게이트`: Live 지급 충분성(ADR-0078 타 gate 승인 전 차단), 배포 전 V5 중복 승인 행 점검 쿼리 실행
- `가정`: 계정 2개 보유 / 담합 / DB 권한자는 위협 모델 밖

## 주장 표

| 주장 | 근거 | 신뢰도 |
|---|---|---|
| 기준 코드의 동일 자격 증명 검증/승인 성공, actor 동일 | E3 100라운드 | 확인(로컬) |
| 기준 코드의 동시 승인 `PAYOUT_APPROVED` 2건 | E3 100/100 | 확인(로컬, 단일 JVM) |
| 수정 후 동시 승인 행 1/outbox 1 | E2 100라운드, 0/100(상한 3%) | 확인(로컬) |
| 동일인 규칙의 service 미경유 INSERT 적용 | E1 x3(0/200), 통합 직접 INSERT | 확인(로컬) |
| 현재 profile 행 규칙의 버전 이동 미탐 | E1 x2, N 200/200 | 확인(로컬, 결정적 끼어들기) |
| service 검사/조건부 SQL의 우회 미차단 | E1 x3, 200/200 | 확인(로컬, SQL 모형) |
| 감사 actor=인증 principal(account id) | E2 H6, 본문 actor 무시 | 확인(로컬, n=1) |
| 권한 해제/계정 정지의 동일 토큰 즉시 적용 | E2 H8 | 확인(로컬) |
| V5 additive, rollback SQL 복원 | 되돌리기 훈련, 행 해시 동일 | 확인(로컬, SQL) |
| rollback flag의 단일 자격 증명 복원 | 보안 슬라이스 2건/actor 규칙 테스트 | 확인(로컬), 전체 기동은 설계상 제외 |
| 신원 모델의 MFA 강제 | TOTP 등록만 요구, 로그인 사용 미검사 | 설계상 제외(로그인 MFA 강제는 이 변경 범위 밖) |
| Live 지급 충분성 | ADR-0078 타 gate 미결 | 운영 게이트(ADR-0078 잔여 gate 승인 전 차단) |
| 공모/계정 이중 보유 차단 | 미해당 | 미차단 |
| trigger의 높은 동시성 INSERT 비용 | 설계상 제외(단일 요청 비용만 측정) | 설계상 제외(단일 요청 비용만 측정) |
| `Connection refused` 23건 원인 | 재실행 통과, 원인 미확정 | 설계상 제외(원인 분석은 이 실험 범위 밖) |

## 식별자와 파일

- 기준: `origin/main`, `verified_by`, `PENDING_REVIEW`
- 감사 표: `seller_payout_profile_action`, `seller_payout_profile_action`
- 감사 상태: `PROFILE_VERIFIED`, `PROFILE_VERIFIED`, `ACTIVE`, `ACTIVE`
- 조치 표: `settlement_payout_operator_action`, `settlement_payout_operator_action`
- 조치 값: `PAYOUT_APPROVED`, `PAYOUT_APPROVED`, `PAYOUT_APPROVED`, `PAYOUT_APPROVAL_REPLAYED`
- outbox: `settlement_payout_dispatch_outbox`, `payout_operator_account`
- 수동 지급: `MANUAL_PAYOUT_SENT`, `MANUAL_PAYOUT_APPROVED`, `MANUAL_PAYOUT_CONFIRMED`
- flag: `identity=shared-credential`, `identity=shared-credential`, `identity=shared-credential`
- 하네스: `run.sh`와 `exp_try`의 `accepted`, `rejected`, `error`
- dblink 연결: `a`, `b` 두 이름
- SQL: `LIKE`
- 파일: `migration-drill`, `migration-drill.tsv`, `enforcement-comparison.tsv`
- 파일: `trigger-cost-and-plan.txt`, `environment.txt`
- 테스트: `PayoutOperatorMakerCheckerIntegrationTest`, `BaselineSharedCredentialProbeIntegrationTest`
- 실행: `H7_ROUNDS=100`, `firstApproval=false`, `find`
- 경로: `load-tests/operator-separation/`
- 환경: `uptime`, `uptime`
- 변수: `bound_verifier`, `current_verifier`

## 수치 요약

- E3: 100/100, 2건, 200행, 100행
- H4: 100 라운드, 승인 1, outbox 1
- H4: 202 200/200, 409 0, 위반 0/100, 95% 상한 3%
- H8: 401, 403, 403, 403
- H8: 403, 403
- H8: 정지 401
- H10 없음 0: 21, 89
- H10 없음 1: 16, 21
- H10 없음 2: 89, 1,196µs
- H10 있음 1: 31, 41, 172
- H10 있음 2: 172, 2,060µs
- 환경: load 152 구간, 152
- 표본: N=200, 지급 50, 50건
- 표본: 감사 50행, 상한 3/200
- 변이: 1, 2, 3, 4
- 변이: 5, 7, 9
- 파일: 3,000건 × 2
- E1 기대: D0, N만 통과와 D0, S, C 통과
- undo: 0, 0, 0, 0
- 변이: M5, M6, M7
- 변이: H5, H9, V5
- 가설: H1, H2, H3
- 가설: H2, H3, H4
- 가설: H4, H5
- 시간: p50, p95

## 재현

- SQL 하네스(E1/되돌리기/비용/계획): 저장소 밖
- 파일 5개: 한 폴더(`$TMPDIR/exp096`)에 같은 이름, 실행
- 선행: Docker, `psql` 포함 `postgres:18.6`, 저장소 `atlas-application/src/main/resources/db/migration/V*.sql`
- 경로: `run.sh`는 `$HERE/../..`로 루트 탐색, `load-tests/operator-separation/` 배치 또는 `ROOT` 수정

```sh
# E1 SQL 수준(컨테이너 1개, 약 1~2분). 원본 출력은 $OUT(기본 $TMPDIR/exp096-out)에 쓴다.
N=200 TAG=h7 OUT=$TMPDIR/exp096-out ./run.sh

# E2 앱 수준(Testcontainers). H7_ROUNDS로 동시 승인 라운드 수를 올린다(기본 3).
H7_ROUNDS=100 ./gradlew --no-build-cache :atlas-application:cleanTest :atlas-application:test \
  --tests com.atlas.settlement.PayoutOperatorMakerCheckerIntegrationTest
```

- E3 탐침/변이 스크립트: 저장소 밖, 내용은 "삭제한 파일의 내용"
- 동작 재확인: trigger off 음성 대조 `withTheRuleDisabledTheSameOperatorFlowSucceeds`

## 삭제한 파일의 내용

- 원본 위치: 로컬 `$TMPDIR`만, 미커밋, 이 문서가 결과 재독에 필요한 전부

### E3 기준 커밋 탐침

- 위치: `82345acd` 별도 worktree, 테스트 파일 1개
- 환경: `postgres:18.6` Testcontainers / `atlas.settlement.payout.operator.enabled=true` / username `payout-operator` / 32자 테스트 비밀번호
- PayPal 설정: `atlas.payment.paypal.payouts.enabled=true`, `PayPalIntegrationTestSupport` 로컬 MockWebServer
- (1) 시드: Seller / 수취 account / `PENDING_REVIEW` 프로필 v1 / 원장 capture 10,000원 / 지급 요청
- (2) 검증: 운영자 Basic으로 `POST /api/internal/settlement/payout-profiles/{sellerId}/verify`(`profileVersion=1`)
- (3) 동시 승인: `CyclicBarrier(2)` 두 스레드가 같은 자격 증명으로 `POST /api/internal/settlement/payouts/{payoutId}/approve`, 서로 다른 Idempotency-Key
- (4) 판독: 검증 상태 코드 / 승인 응답 / `PAYOUT_APPROVED` 행 수 / outbox 행 수 / 검증·승인 actor
- 명령: `H7_ROUNDS=100 ./gradlew --no-daemon --no-build-cache :atlas-application:cleanTest :atlas-application:test --tests <탐침 클래스>`
- 캐시: 처음 두 번 `FROM-CACHE` 재사용으로 라운드 수 미반영, `--no-build-cache` 결과 사용
- 출력(n=100): `rounds=100 sameCredentialVerifyAndApproveAccepted=100 verifierEqualsApproverActorRounds=100 approvedRowsTotal=200 roundsWithDuplicateApprovalRows=100 outboxRows=100`
- 이전(n=3): `approvedRowsTotal=6 roundsWithDuplicateApprovalRows=3 outboxRows=3`

### SQL 하네스 5개

- (1) 컨테이너 `postgres:18.6` 라벨 `atlasexp=$TAG`, 종료 시 `trap` 삭제
- (2) 되돌리기: V1~V4 DB `pre`에 `fixtures.sql`/지급 50건/`legacy-operator` 승인 감사 50행, 행 해시
- 이어서 1: V5 적용, 해시 비교
- 이어서 2: 기존 actor 감사 INSERT, `undo.sql`
- 이어서 3: 객체 수/해시 비교, V5 재적용 trigger 수
- (3) 강제 수단: V1~V5 DB `exp`에 `fixtures.sql`+`scenarios.sql`, `CALL exp_run('x0'..'x3', $N)`, `exp_result` TSV
- (4) 비용/계획: 같은 DB에서 `timing.sql`
- 환경 변수: `N`(반복, 기본 200), `TAG`(기본 `h7`), `OUT`(출력 폴더)

| 파일 | 목적 | 입력 | 기대 결과 |
|---|---|---|---|
| `fixtures.sql` | `exp_seed(bound,current)`: 프로필 v3 ACTIVE/현재 `verified_by`/v3 `PROFILE_VERIFIED`/v3 outbox 지급 | actor 2개 | seller/payout id |
| `scenarios.sql` | 변형 5종×시나리오 4종, 변형별 `exp_action_<변형>` 표, `exp_run` 집계 | `exp_run(시나리오, n)` | x0 전부 통과, x1 D0만, x2 D0/N만, x3 D0/S/C만 |
| `timing.sql` | 타 Seller 20,000명 감사 200,000행, EXPLAIN과 D0/T 각 3,000건 시간 | 미해당 | 전체 스캔 0, 같은 자릿수 |
| `undo.sql` | V5 신규 객체만 삭제(인덱스/trigger 2/함수 2/표) | 미해당 | trigger/함수/표/인덱스 0 |
| `run.sh` | 전체 흐름/집계 출력 4종 | `N`/`TAG`/`OUT` | |

- 시나리오 입력/기대(n=200, 변형별):

| 시나리오 | 입력(검증자/승인자) | 의미 | D0 | S | C | T | N |
|---|---|---|---|---|---|---|---|
| x0 | 묶인 A, 현재 A / 승인자 C | 정당 승인의 과잉 거절 여부 | 통과 | 통과 | 통과 | 통과 | 통과 |
| x1 | 묶인 A, 현재 A / 승인자 A | 같은 사람 | 통과(위반) | 거절 | 거절 | 거절 | 거절 |
| x2 | v3 검증자 B / 승인자 B, 승인 중 v4→v5 전환, outbox v3 | TOCTOU | 통과(위반) | 거절 | 거절 | 거절 | 통과(위반) |
| x3 | 묶인 B / 승인자 B, 규칙 미경유 직접 INSERT | 우회 경로 | 통과(위반) | 통과(위반) | 통과(위반) | 거절 | 거절 |

- 변형 정의 1: D0 규칙 없음 / S 별도 문장 검증자 조회 후 동일 시 미INSERT(dblink `a`)
- 변형 정의 2: C `INSERT ... SELECT ... WHERE NOT (EXISTS ...)` / T `enforce_payout_operator_separation()`를 `exp_action_t`에 부착
- 변형 정의 3: N 현재 `seller_payout_profile.verified_by` trigger(`exp_enforce_current_row`)

아래는 파일 내용 그대로(주석 포함)

`fixtures.sql`

```sql
-- EXP-096 고정 데이터. 실제 V1 표에 프로필·지급·outbox를 한 벌 만든다(시나리오와 되돌림 훈련이 함께 쓴다).
-- 고정 데이터: 프로필 v3(ACTIVE, 현재 행 verified_by = current_verifier), v3의 PROFILE_VERIFIED 행(actor = bound_verifier),
-- 그 버전에 묶인 outbox가 있는 지급.
CREATE OR REPLACE FUNCTION exp_seed(bound_verifier text, current_verifier text, OUT seller uuid, OUT payout uuid)
LANGUAGE plpgsql AS $$
DECLARE
    account uuid := gen_random_uuid();
BEGIN
    seller := gen_random_uuid();
    payout := gen_random_uuid();
    INSERT INTO seller(seller_id) VALUES (seller);
    INSERT INTO user_account(account_id, email, password_hash, email_verified_at)
        VALUES (account, account || '@exp.test', 'h', now());
    INSERT INTO seller_account(account_id, seller_id) VALUES (account, seller);
    INSERT INTO seller_payout_profile(seller_id, recipient_account_id, country_code, payout_currency, status,
        profile_version, created_at, updated_at, verified_at, verified_by)
        VALUES (seller, account, 'US', 'USD', 'ACTIVE', 3, now(), now(), now(), current_verifier);
    INSERT INTO seller_payout_profile_action(seller_id, profile_version, action, idempotency_key,
        request_facts_sha256, actor, reason, created_at)
        VALUES (seller, 3, 'PROFILE_VERIFIED', 'v3-' || seller, repeat('0', 64), bound_verifier, 'case', now());
    INSERT INTO settlement_payout(payout_id, seller_id, period_start, period_end, amount_won, state,
        idempotency_key, requested_at, updated_at)
        VALUES (payout, seller, now() - interval '1 day', now() + interval '1 day', 1000, 'APPROVED',
        'exp-' || payout, now(), now());
    INSERT INTO settlement_payout_dispatch_outbox(payout_id, profile_version, recipient_email_ciphertext,
        recipient_country_code, requested_amount_won, provider_amount_minor, fx_rate_won_per_usd, fx_source,
        fx_as_of_date, provider_debit_book_value_won, payout_fx_rounding_expense_won, sender_batch_id,
        sender_item_id, paypal_request_id, request_payload_sha256, status, available_at, first_enqueued_at,
        created_at, updated_at)
        VALUES (payout, 3, 'x', 'US', 1000, 100, 1000, 'exp', current_date, 1000, 0, 'b-' || payout,
        'i-' || payout, 'r-' || payout, repeat('a', 64), 'PENDING', now(), now(), now(), now());
END $$;
```

`scenarios.sql`

```sql
-- EXP-096 E1: 승인자 ≠ 검증자 규칙의 강제 수단 비교(SQL 수준).
-- 실행: load-tests/operator-separation/run.sh (컨테이너를 만들고 migration을 적용한 뒤 이 파일을 실행한다).
--
-- 변형(variant)별로 감사 행 표를 따로 만들어 같은 고정 데이터(실제 V1 표)를 읽게 한다.
--   d0 규칙 없음(음성 대조)
--   s  service 검사: 버전에 묶인 검증자를 읽고(별도 문장), 다르면 INSERT
--   c  조건부 SQL: INSERT ... SELECT ... WHERE NOT EXISTS (버전에 묶인 검증자 = actor)
--   t  DB trigger: V5가 만든 enforce_payout_operator_separation() 그대로
--   n  "현재 profile 행의 verified_by" 를 읽는 trigger(음성 대조: 규칙이 읽을 값을 잘못 고른 경우)
--
-- 시나리오(scenario)
--   x0 정당한 승인(검증자와 다른 사람)         기대: 전 변형 통과(규칙이 과하게 거절하지 않음)
--   x1 같은 사람(검증자 = 승인자)              기대: d0만 통과
--   x2 승인 트랜잭션 도중 프로필이 다음 버전으로 넘어감. 승인자는 outbox에 묶인 버전의 검증자  기대: d0, n 통과(위반)
--   x3 규칙을 모르는 경로의 직접 INSERT(검증자 = 승인자)  기대: d0, s, c 통과(위반), t, n 거절
-- 승인 트랜잭션은 dblink 연결 a, 프로필 이동은 연결 b이고 한 세션 안에서 순서를 결정적으로 고정한다.
\set ON_ERROR_STOP on
\timing off
CREATE EXTENSION IF NOT EXISTS dblink;
SELECT dblink_connect('a', format('dbname=%s user=%s', current_database(), current_user));
SELECT dblink_connect('b', format('dbname=%s user=%s', current_database(), current_user));

DROP TABLE IF EXISTS exp_result;
CREATE TABLE exp_result (
    scenario text NOT NULL, variant text NOT NULL, accepted int NOT NULL DEFAULT 0,
    rejected_by_rule int NOT NULL DEFAULT 0, other_error int NOT NULL DEFAULT 0, n int NOT NULL DEFAULT 0,
    PRIMARY KEY (scenario, variant));

DO $$
DECLARE v text;
BEGIN
    FOREACH v IN ARRAY ARRAY['d0', 's', 'c', 't', 'n'] LOOP
        EXECUTE format('DROP TABLE IF EXISTS exp_action_%s', v);
        EXECUTE format('CREATE TABLE exp_action_%s (LIKE settlement_payout_operator_action INCLUDING DEFAULTS)', v);
    END LOOP;
END $$;

CREATE TRIGGER exp_t BEFORE INSERT ON exp_action_t
    FOR EACH ROW EXECUTE FUNCTION enforce_payout_operator_separation();

CREATE OR REPLACE FUNCTION exp_enforce_current_row() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.actor !~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$' THEN RETURN NEW; END IF;
    IF NEW.action IN ('PAYOUT_APPROVED', 'PAYOUT_APPROVAL_REPLAYED') AND EXISTS (
        SELECT 1 FROM settlement_payout payout
        JOIN seller_payout_profile profile ON profile.seller_id = payout.seller_id
        WHERE payout.payout_id = NEW.payout_id AND profile.verified_by = NEW.actor) THEN
        RAISE EXCEPTION 'exp_n_separation_of_duties' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER exp_n BEFORE INSERT ON exp_action_n
    FOR EACH ROW EXECUTE FUNCTION exp_enforce_current_row();

-- 한 시도를 한 변형에서 실행하고 'accepted' / 'rejected' / 'error' 중 하나를 돌려준다.
-- client_path=true 이면 s, c 변형은 자기 검사를 거치고, false 이면 규칙을 모르는 경로의 직접 INSERT 다.
CREATE OR REPLACE FUNCTION exp_try(variant text, payout uuid, actor text, client_path boolean) RETURNS text
LANGUAGE plpgsql AS $$
DECLARE
    bound_match text := format($q$SELECT EXISTS (SELECT 1 FROM settlement_payout p
        JOIN settlement_payout_dispatch_outbox o ON o.payout_id = p.payout_id
        JOIN seller_payout_profile_action v ON v.seller_id = p.seller_id AND v.profile_version = o.profile_version
            AND v.action = 'PROFILE_VERIFIED'
        WHERE p.payout_id = %L AND v.actor = %L)$q$, payout, actor);
    plain text := format($q$INSERT INTO exp_action_%s(payout_id, idempotency_key, action, actor, reason, created_at)
        VALUES (%L, %L, 'PAYOUT_APPROVED', %L, 'exp', now())$q$, variant, payout, gen_random_uuid()::text, actor);
    conditional text := format($q$INSERT INTO exp_action_c(payout_id, idempotency_key, action, actor, reason, created_at)
        SELECT %L, %L, 'PAYOUT_APPROVED', %L, 'exp', now() WHERE NOT (%s)$q$, payout, gen_random_uuid()::text, actor,
        regexp_replace(bound_match, '^SELECT ', ''));
    matched boolean;
    status text;
BEGIN
    IF client_path AND variant = 's' THEN
        SELECT m INTO matched FROM dblink('a', bound_match) AS t(m boolean);
        IF matched THEN RETURN 'rejected'; END IF;
        PERFORM dblink_exec('a', plain);
    ELSIF client_path AND variant = 'c' THEN
        status := dblink_exec('a', conditional);
        IF status = 'INSERT 0 0' THEN RETURN 'rejected'; END IF;
    ELSE
        PERFORM dblink_exec('a', plain);
    END IF;
    RETURN 'accepted';
EXCEPTION WHEN OTHERS THEN
    IF SQLERRM LIKE '%separation_of_duties%' THEN RETURN 'rejected'; END IF;
    RAISE NOTICE 'exp_try other error (%): %', variant, SQLERRM;
    RETURN 'error';
END $$;

-- n회 반복. 시도마다 새 데이터를 쓰고 변형 실행 순서를 무작위로 섞는다.
CREATE OR REPLACE PROCEDURE exp_run(which text, n int) LANGUAGE plpgsql AS $$
DECLARE
    a_id text := gen_random_uuid()::text;
    b_id text := gen_random_uuid()::text;
    c_id text := gen_random_uuid()::text;
    v text;
    s record;
    outcome text;
    i int;
BEGIN
    FOR i IN 1..n LOOP
        FOR v IN SELECT x FROM unnest(ARRAY['d0', 's', 'c', 't', 'n']) AS x ORDER BY random() LOOP
            IF which = 'x0' THEN
                SELECT * INTO s FROM exp_seed(a_id, a_id);
            ELSIF which = 'x1' THEN
                SELECT * INTO s FROM exp_seed(a_id, a_id);
            ELSIF which = 'x2' THEN
                SELECT * INTO s FROM exp_seed(b_id, b_id);
            ELSE
                SELECT * INTO s FROM exp_seed(b_id, b_id);
            END IF;
            COMMIT;
            PERFORM dblink_exec('a', 'BEGIN');
            IF which = 'x2' THEN
                -- 승인 트랜잭션이 프로필을 읽은 뒤, 다른 연결이 프로필을 v4(PENDING_REVIEW) → v5(ACTIVE, 검증자 a)로 넘긴다.
                PERFORM * FROM dblink('a', format('SELECT verified_by FROM seller_payout_profile WHERE seller_id = %L', s.seller))
                    AS t(verified_by text);
                PERFORM dblink_exec('b', format($q$UPDATE seller_payout_profile SET status = 'PENDING_REVIEW',
                    profile_version = 4, verified_at = NULL, verified_by = NULL WHERE seller_id = %L$q$, s.seller));
                PERFORM dblink_exec('b', format($q$UPDATE seller_payout_profile SET status = 'ACTIVE', profile_version = 5,
                    verified_at = now(), verified_by = %L WHERE seller_id = %L$q$, a_id, s.seller));
                PERFORM dblink_exec('b', format($q$INSERT INTO seller_payout_profile_action(seller_id, profile_version, action,
                    idempotency_key, request_facts_sha256, actor, reason, created_at)
                    VALUES (%L, 5, 'PROFILE_VERIFIED', 'v5-' || %L, repeat('0', 64), %L, 'case', now())$q$,
                    s.seller, s.seller, a_id));
            END IF;
            outcome := exp_try(v, s.payout,
                CASE which WHEN 'x0' THEN c_id WHEN 'x1' THEN a_id ELSE b_id END,
                which <> 'x3');
            PERFORM dblink_exec('a', CASE outcome WHEN 'accepted' THEN 'COMMIT' ELSE 'ROLLBACK' END);
            INSERT INTO exp_result(scenario, variant, n, accepted, rejected_by_rule, other_error)
                VALUES (which, v, 1, (outcome = 'accepted')::int, (outcome = 'rejected')::int, (outcome = 'error')::int)
                ON CONFLICT (scenario, variant) DO UPDATE SET n = exp_result.n + 1,
                    accepted = exp_result.accepted + EXCLUDED.accepted,
                    rejected_by_rule = exp_result.rejected_by_rule + EXCLUDED.rejected_by_rule,
                    other_error = exp_result.other_error + EXCLUDED.other_error;
            COMMIT;
        END LOOP;
    END LOOP;
END $$;
```

`timing.sql`

```sql
-- EXP-096 H10: trigger가 INSERT 한 건에 더하는 비용(맥락)과 trigger 조회의 실행 계획.
-- 시간은 공유 호스트의 값이라 판정에 쓰지 않는다. 판정은 실행 계획의 노드 종류(Index Scan 여부)로 한다.
\set ON_ERROR_STOP on
\timing off
-- 계획 확인용으로 다른 Seller 20,000명의 프로필 감사 행 200,000개를 FK 검사 없이 채운다.
SET session_replication_role = replica;
INSERT INTO seller_payout_profile_action(seller_id, profile_version, action, idempotency_key,
    request_facts_sha256, actor, reason, created_at)
SELECT s.id, 1 + (g % 10), 'PROFILE_SUBMITTED', 'bulk-' || g, repeat('0', 64), 'bulk', 'bulk', now()
FROM generate_series(1, 200000) g CROSS JOIN LATERAL (SELECT (md5((g % 20000)::text))::uuid AS id) s;
SET session_replication_role = origin;
ANALYZE seller_payout_profile_action;

SELECT seller AS seller, payout AS payout FROM exp_seed(gen_random_uuid()::text, gen_random_uuid()::text) \gset
COMMIT;

\echo '--- trigger 조회의 실행 계획 (seller_payout_profile_action 200,000행)'
EXPLAIN (ANALYZE, COSTS OFF, TIMING OFF, SUMMARY OFF)
SELECT EXISTS (
    SELECT 1 FROM settlement_payout payout
    JOIN settlement_payout_dispatch_outbox outbox ON outbox.payout_id = payout.payout_id
    JOIN seller_payout_profile_action verification ON verification.seller_id = payout.seller_id
        AND verification.profile_version = outbox.profile_version AND verification.action = 'PROFILE_VERIFIED'
    WHERE payout.payout_id = :'payout' AND verification.actor = 'x');

CREATE TABLE IF NOT EXISTS exp_timing(variant text, micros double precision);
TRUNCATE exp_timing;
DO $$
DECLARE
    payout uuid := (SELECT payout_id FROM settlement_payout ORDER BY requested_at DESC LIMIT 1);
    actor text := gen_random_uuid()::text;
    started timestamptz;
    v text;
    i int;
BEGIN
    FOR i IN 1..3000 LOOP
        FOR v IN SELECT x FROM unnest(ARRAY['d0', 't']) AS x ORDER BY random() LOOP
            started := clock_timestamp();
            EXECUTE format($q$INSERT INTO exp_action_%s(payout_id, idempotency_key, action, actor, reason, created_at)
                VALUES (%L, %L, 'PAYOUT_APPROVED', %L, 'exp', now())$q$, v, payout, gen_random_uuid()::text, actor);
            INSERT INTO exp_timing VALUES (v, extract(epoch FROM clock_timestamp() - started) * 1e6);
        END LOOP;
    END LOOP;
END $$;
\echo '--- INSERT 한 건 시간(마이크로초), 변형별. 3,000건씩, 순서 무작위'
SELECT variant, count(*) AS n, round(min(micros)::numeric) AS min_us,
       round(percentile_cont(0.5) WITHIN GROUP (ORDER BY micros)::numeric) AS p50_us,
       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY micros)::numeric) AS p95_us,
       round(max(micros)::numeric) AS max_us
FROM exp_timing GROUP BY variant ORDER BY variant;
```

`undo.sql`

```sql
-- V5의 되돌림 SQL(EXP-096 "되돌리기 훈련"). 새로 만든 것만 지우므로 기존 표·행은 그대로다.
DROP INDEX uq_settlement_payout_operator_action_approved;
DROP TRIGGER settlement_payout_operator_action_separation ON settlement_payout_operator_action;
DROP FUNCTION enforce_payout_operator_separation();
DROP TRIGGER seller_payout_profile_action_separation ON seller_payout_profile_action;
DROP FUNCTION enforce_profile_verifier_is_not_recipient();
DROP TABLE payout_operator_account;
```

`run.sh`

```bash
#!/usr/bin/env bash
# EXP-096 E1 한 줄 실행: load-tests/operator-separation/run.sh
# 환경 변수: N(시나리오·변형당 반복, 기본 200), TAG(컨테이너 label atlasexp=<TAG>, 기본 h7), OUT(원본 결과 출력 폴더, 기본 $TMPDIR/exp096-out. 저장소에 넣지 않는다)
# 컨테이너 1개(postgres:18.6)를 만들고 끝나면 지운다. 이미지 기본 설정이며 값은 맥락이다.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
N="${N:-200}"
TAG="${TAG:-h7}"
OUT="${OUT:-$TMPDIR/exp096-out}"
MIGRATIONS="$ROOT/atlas-application/src/main/resources/db/migration"
NAME="${TAG}-pg-opsep"
mkdir -p "$OUT"
cleanup() { docker rm -f "$NAME" >/dev/null 2>&1 || true; }
trap cleanup EXIT
psql_db() { local db="$1"; shift; docker exec -i "$NAME" psql -U postgres -d "$db" -v ON_ERROR_STOP=1 -X -q "$@"; }
apply() { local db="$1"; shift; for f in "$@"; do psql_db "$db" -o /dev/null < "$f"; done; }

echo "uptime(before): $(uptime)" | tee "$OUT/environment.txt"
docker run -d --label "atlasexp=$TAG" --name "$NAME" -e POSTGRES_PASSWORD=x postgres:18.6 >/dev/null
for _ in $(seq 1 60); do
  if docker exec "$NAME" psql -U postgres -c 'select 1' >/dev/null 2>&1; then sleep 2; \
     docker exec "$NAME" psql -U postgres -c 'select 1' >/dev/null 2>&1 && break; fi
  sleep 1
done
docker exec "$NAME" psql -U postgres -tAc 'select version()' | tee -a "$OUT/environment.txt"
docker stats --no-stream --format 'docker stats {{.Name}} cpu={{.CPUPerc}} mem={{.MemUsage}}' "$NAME" | tee -a "$OUT/environment.txt"

PRE=()
while IFS= read -r f; do PRE+=("$f"); done < <(ls "$MIGRATIONS"/V*.sql | grep -v 'V5__payout_operator_identity' | sort -V)
V5="$(ls "$MIGRATIONS"/V5__payout_operator_identity*.sql)"

echo "== A. migration additive drill (V5 전후 기존 행 해시, 기존 흐름, 되돌림, 재적용)"
psql_db postgres -c 'create database pre' >/dev/null
apply pre "${PRE[@]}" "$HERE/fixtures.sql"
SNAPSHOT="select md5(coalesce(string_agg(t.x, '|' order by t.x), '')) from (
  select p::text x from settlement_payout p union all select o::text from settlement_payout_dispatch_outbox o
  union all select a::text from seller_payout_profile_action a union all select s::text from seller_payout_profile s
  union all select u::text from user_account u union all select oa::text from settlement_payout_operator_action oa) t"
psql_db pre -c "do \$\$ declare i int; s record; begin for i in 1..50 loop select * into s from exp_seed('legacy-operator','legacy-operator');
  insert into settlement_payout_operator_action(payout_id, idempotency_key, action, actor, reason, created_at)
  values (s.payout, 'legacy-'||i, 'PAYOUT_APPROVED', 'legacy-operator', 'legacy', now()); end loop; end \$\$"
BEFORE="$(psql_db pre -tA -c "$SNAPSHOT")"
ROWS_BEFORE="$(psql_db pre -tA -c "select (select count(*) from settlement_payout)||','||(select count(*) from settlement_payout_operator_action)")"
apply pre "$V5"
AFTER="$(psql_db pre -tA -c "$SNAPSHOT")"
apply pre "$HERE/undo.sql"
GONE="$(psql_db pre -tA -c "select (select count(*) from pg_trigger where tgname='settlement_payout_operator_action_separation')||','||(select count(*) from pg_proc where proname='enforce_payout_operator_separation')||','||(select count(*) from pg_class where relname='payout_operator_account')||','||(select count(*) from pg_class where relname='uq_settlement_payout_operator_action_approved')")"
AFTER_UNDO="$(psql_db pre -tA -c "$SNAPSHOT")"
apply pre "$V5"
REAPPLIED="$(psql_db pre -tA -c "select count(*) from pg_trigger where tgname='settlement_payout_operator_action_separation'")"
LEGACY_FLOW="$(psql_db pre -tA -c "do \$\$ declare s record; begin select * into s from exp_seed('legacy-operator','legacy-operator');
  insert into settlement_payout_operator_action(payout_id, idempotency_key, action, actor, reason, created_at)
  values (s.payout, 'legacy-after-v5', 'PAYOUT_APPROVED', 'legacy-operator', 'legacy', now()); end \$\$; select 'ok'" | tail -1)"

{
  echo -e "check\tvalue"
  echo -e "rows_before(payout,action)\t$ROWS_BEFORE"
  echo -e "snapshot_equal_after_V5\t$([ "$BEFORE" = "$AFTER" ] && echo yes || echo NO)"
  echo -e "legacy_actor_flow_after_V5\t$LEGACY_FLOW"
  echo -e "objects_after_undo(trigger,function,table,index)\t$GONE"
  echo -e "snapshot_equal_after_undo\t$([ "$BEFORE" = "$AFTER_UNDO" ] && echo yes || echo NO)"
  echo -e "trigger_count_after_reapply\t$REAPPLIED"
} | tee "$OUT/migration-drill.tsv"

echo "== B. 강제 수단 비교 (N=$N)"
psql_db postgres -c 'create database exp' >/dev/null
apply exp "${PRE[@]}" "$V5"
{
  cat "$HERE/fixtures.sql" "$HERE/scenarios.sql"
  for s in x0 x1 x2 x3; do echo "CALL exp_run('$s', $N);"; done
} | psql_db exp -o /dev/null
psql_db exp -A -F $'\t' -c "select scenario, variant, n, accepted, rejected_by_rule, other_error from exp_result order by scenario, variant" \
  | tee "$OUT/enforcement-comparison.tsv"

echo "== C. trigger 비용과 실행 계획"
psql_db exp < "$HERE/timing.sql" | tee "$OUT/trigger-cost-and-plan.txt"
echo "uptime(after): $(uptime)" | tee -a "$OUT/environment.txt"
docker ps -a --filter "label=atlasexp=$TAG" --format '{{.Names}}' | sed 's/^/remaining container: /'
```

### E2 동시 승인 출력

- 출력: `rounds=100 approvedRows=100 outboxRows=100 verifierRejected=100 approverConflict409=0 approverAccepted202=200`
- 승인자 응답 202, 진 쪽 감사 행 `PAYOUT_APPROVAL_REPLAYED`
- 첫 실행(n=3, 수정 전): "승인 행 정확히 1건" 단정 실패(2건), 기준 코드 중복 승인 행 발견으로 연결

### E1 환경과 되돌리기 훈련 원본

- load average: 실행 전 21.36/25.10/22.08, 후 20.48/24.47/21.97(N=200)
- 스택: PostgreSQL 18.6(Debian 18.6-1.pgdg13+2, aarch64), 컨테이너 CPU 0.06%
- 메모리: 25.9 MiB/12.64 GiB(유휴)

| 점검 | 값 |
|---|---|
| V5 전 행 수(지급, 운영자 조치) | 50, 50 |
| V5 적용 뒤 관련 표 행 해시 동일 | 예 |
| V5 적용 뒤 `legacy-operator` 승인 감사 INSERT | 통과 |
| `undo.sql` 뒤 (trigger, function, table, index) 수 | 0, 0, 0, 0 |
| rollback 뒤 행 해시 동일 | 예 |
| V5 재적용 뒤 trigger 수 | 1 |

- 해시 대상: `settlement_payout`/`settlement_payout_dispatch_outbox`/`seller_payout_profile_action`/`seller_payout_profile`/`user_account`/`settlement_payout_operator_action`의 전 행 문자열 정렬/연결 MD5
- 최종 V5 구성: trigger 2/함수 2/인덱스 1/표 1, `N=200` 전체 실행
- 하네스 버그: N=20 확인 실행의 `snapshot_equal_after_undo`가 `NO`, 원인은 점검 순서(rollback 전 신규 행 삽입 후 해시)
- 수정: "기존 actor 흐름" 점검을 rollback 뒤로 이동, `yes` 확인, V5 문제 아님
- 계획/INSERT 시간: H10 절 값이 원본(`ANALYZE` 뒤 계획, 3,000건 × 2, 순서 무작위)

### 변이 검증 절차

- 각 변이: 파일 1개에 문자열 치환 1개(`str.replace` 첫 일치, 불일치 시 중단)
- 실행: `H7_ROUNDS=20`으로 `PayoutOperatorMakerCheckerIntegrationTest`를 `--no-build-cache` 실행, 원본 복구, `cmp` 일치 확인

| 변이 | 치환 |
|---|---|
| M1 | V5 `IF NEW.action IN ('PAYOUT_APPROVED', 'PAYOUT_APPROVAL_REPLAYED') THEN` → `IF NEW.action IN ('NEVER_MATCHES') THEN` |
| M2 | `boolean firstApproval = dispatches.find(payoutId).isEmpty();` → `boolean firstApproval = true;` |
| M3 | `CREATE UNIQUE INDEX uq_settlement_payout_operator_action_approved` → `CREATE INDEX ...` |
| M4 | converter `accounts.isPayoutOperator(accountId)` 조건 → `true` |
| M5 | V5 `IF NEW.action = 'PROFILE_VERIFIED' AND EXISTS (` → `IF NEW.action = 'NEVER' AND EXISTS (` |
| M6 | V5 `ELSIF NEW.action = 'MANUAL_PAYOUT_SENT' THEN` → `ELSIF NEW.action = 'NEVER_SENT' THEN` |
| M7 | V5 `AND verification.profile_version = outbox.profile_version` → `AND ... >= 0 ...` |

- 결과: 위 변이 검증 표
- M7: "묶인 버전" 테스트 추가 전(7건 중 실패 0)과 후(8건 중 실패 1, 변이 없는 코드 8건 통과) 모두 실행

### 한 번 실패한 전체 실행

- 실행: `schema` 묶음 동시 실행, 23건 `Connection refused`(`PayoutOperatorMakerCheckerIntegrationTest` 7건 포함, load 152 구간)
- 재실행: 코드 무변경, 전부 통과, 원인 미확정
- 마지막 `./gradlew clean check`(기준 `origin/main`, Docker 공유)
- 결과: XML 178개 / 테스트 1,048건 / 실패 0 / 14분 8초
