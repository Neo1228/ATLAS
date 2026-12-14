# ADR-0092: 지급 운영자 신원과 직무 분리 trigger

- 상태: 채택(제안 PR, 병합은 통합 담당)
  - 범위: Sandbox 전용
  - Live 지급: [ADR-0078](ADR-0078-payout-operator-controls-production-gate.md)의 나머지 gate 폐쇄 후 별도 결정
- 날짜: 2026-11-25
- 관련: [ADR-0078](ADR-0078-payout-operator-controls-production-gate.md), [ADR-0085](ADR-0085-v1-scope-channel-operator-and-payout-decisions.md), [ADR-0027](ADR-0027-account-jwt-authentication.md)
- 관련: [ADR-0057](ADR-0057-financial-operation-outbox-and-payout-reconciliation.md), [EXP-096](../../03-experiments/EXP-096-operator-identity-maker-checker.md)
- 추적: [Q-007, Q-013](../../01-requirements/requirements-index.md#assumptions-and-open-questions), [D-162](../../00-governance/decision-log.md), [Issue #651](https://github.com/Neo1228/ATLAS/issues/651)

## 문제

- 운영자 인증: 설정값 1개(username, password)
  - 감사 행 actor의 사람 구분 불가
  - Seller 지급 프로필 검증 계정과 승인 계정의 동일성 차단 불가(ADR-0078 사실 1)
- ADR-0078 결정 2와 ADR-0085: "사람별 신원 선행, 이후 승인자 ≠ 검증자 검사"를 Live 전 조건(gate 7)으로 유예
- 이 ADR: 기존 account 모듈 위 최소 신원 구성, 경쟁 조건 내구 규칙 배치

## 결정

1. **운영자 = 기존 `user_account` + `payout_operator_account` 권한 행**
   - 새 인증 틀 미생성
   - 인증: 기존 로그인(PBKDF2 `DelegatingPasswordEncoder`, `AuthAttemptLimiter`, 선택형 TOTP)의 access JWT
   - 운영자 chain(`@Order(1)`, `/api/internal/settlement/payouts/**`, `payout-profiles/**`): JWT 검증 후 `PayoutOperatorAuthenticationConverter`가 **요청마다** DB 확인
     - 권한 행(해제되지 않음), 계정 `ACTIVE`, 이메일 검증, **TOTP 등록 완료**
   - 결과: `ROLE_SETTLEMENT_PAYOUT_OPERATOR` 부여, 해제와 정지가 토큰 수명(10분) 미대기
   - principal 이름: account id, 감사 actor
2. **승인자 ≠ 검증자: `settlement_payout_operator_action`의 BEFORE INSERT trigger(Flyway V5)**
   - 검사 시점: 감사 행 저장 순간, DB
   - 판독 값: 현재 profile 행의 `verified_by`가 아닌 **지급 outbox가 묶은 `profile_version`의 `PROFILE_VERIFIED` 감사 행**

   | 감사 행 action | 같으면 거절하는 이전 단계 |
   |---|---|
   | `PAYOUT_APPROVED`, `PAYOUT_APPROVAL_REPLAYED` | 묶인 버전의 `PROFILE_VERIFIED` actor |
   | `MANUAL_PAYOUT_SENT` | 같은 지급의 `MANUAL_PAYOUT_APPROVED` actor |
   | `MANUAL_PAYOUT_CONFIRMED` | 같은 지급의 `MANUAL_PAYOUT_SENT` actor |
   | (`seller_payout_profile_action`) `PROFILE_VERIFIED` | 그 프로필의 수취 account(운영자의 자기 계정 프로필 검증) |

   - 위반: SQLSTATE 23514, `..._separation_of_duties` 이름, `GlobalExceptionHandler`의 **403 `SEPARATION_OF_DUTIES`**
   - 트랜잭션 롤백 → 상태 전이, outbox, 감사 행 0건
3. **동시 승인 직렬화**
   - 새 잠금 없이 기존 Seller 지급 잠금(`SettlementPayoutServiceImpl.approve`의 `lockSellerPayouts`)
   - 기존 결함: 패배 측 `PAYOUT_APPROVED` 추가 행(기준 커밋 100라운드 중 100라운드 승인 행 2건) → 수정
   - 수정: 승인 직전 outbox 존재 시 `PAYOUT_APPROVAL_REPLAYED`
   - `PAYOUT_APPROVED`: 부분 unique 인덱스로 지급당 1건 제한
4. **actor 모양 규칙**
   - trigger 적용: actor가 UUID 모양(= account id)일 때만
   - rollback 모드 단일 자격 증명 username: UUID 아님 → 규칙 미적용(의도)
   - 한계: "사람이 아닌 actor에는 이 규칙 부재"
5. **rollback flag**
   - `atlas.settlement.payout.operator.identity=account`(기본) | `shared-credential`
   - 후자: 기존 HTTP Basic 단일 자격 증명 chain 유지(WARN 로그)
   - migration: 새 표, trigger, 인덱스 추가만, 기존 행과 열 불변
   - rollback SQL: EXP-096 "삭제한 파일의 내용"의 `undo.sql`
6. **첫 운영자 부여(bootstrap): DB 권한자 INSERT**(`docs/operations-guide.md`)
   - 앱 부여 API 미제공
   - 표에 행 부재 시 운영자 경로 403 → 단일 공유 자격 증명의 영구 backdoor 방지
   - 공유 자격 증명: flag 명시 시에만 활성

## 쌍별 4-eyes 판단 (상태를 바꾸는 운영자 조치를 모두 나열)

- **프로필 검증 → 지급 승인(PayPal)**
  - 쌍: 검증자 ≠ 승인자
  - 4-eyes: **필요, 적용**
  - 이유: 수취 계정 확정과 자금 집행 결정의 단일인 귀속 → 내부자 단독 사기 위험
- **프로필 검증 ↔ 수취 account**
  - 쌍: 검증자 ≠ 수취 account
  - 4-eyes: **필요, 적용**
  - 이유: 운영자 account도 Seller 연결 가능한 일반 account → 자기 프로필 검증 허용
- **수동 승인 → 수동 송금 기록**
  - 쌍: 승인자 ≠ 기록자
  - 4-eyes: **필요, 적용**
  - 이유: 외부 송금 승인자의 "보냈다" 단독 주장 → 사실 확인 부재
- **수동 송금 기록 → 수동 확인**
  - 쌍: 기록자 ≠ 확인자
  - 4-eyes: **필요, 적용**
  - 이유: 같은 주장의 자기 확인은 확인이 아님
- **승인 취소(`cancel-before-dispatch`), 수동 실패(`manual-fail`)**
  - 쌍: 단독
  - 4-eyes: 불필요
  - 이유: 자금 집행 **차단** 방향이라 단독 수행이 안전, 4-eyes 적용 시 사고 대응 지연
- **재큐(`requeue`), provider 검토 해소(`resolve-provider-review`), 레거시 무이체 확인(`manual-no-transfer`)**
  - 쌍: 단독
  - 4-eyes: **미적용, 열린 위험**
  - 이유: provider 결과의 운영자 판정 조치, 같은 사람의 승인과 재큐·판정 허용
  - 보완 통제: 증거 참조 기록과 provider 사실 대조, 4-eyes 아님
  - 후속: Live 전 정책 결정
- **기타 운영자 chain**
  - 대상: 계정 정지, 해제, 결제 복구
  - 대상: PayPal 보고서, 웹훅 운영자
  - 쌍: 단독
  - 4-eyes: 범위 밖
  - 이유: 별도 chain(단일 자격 증명), 이번 이슈는 지급 경로 한정

## 대안

- **A0: 하지 않음(ADR-0078 (a) 유지)**
  - 얻는 것: 변경 0
  - 잃는 것: gate 7 미결, 같은 사람의 검증과 승인 차단 불가
  - 최강 반론: V1은 Sandbox라 자금 무이동
- **A1: IdP, gateway 신원 제공(ADR-0078 (c-2))**
  - 얻는 것: 신원, MFA, 회전, 잠금 일괄
  - 잃는 것: 인프라 도입과 운영, 저장소 부재
  - 관계: 이 설계와 배타적 아님(IdP 도입 시 converter 교체, trigger 유지)
- **A2: 설정 Basic 사용자 N명**
  - 얻는 것: 코드 소형
  - 잃는 것: 비밀번호 환경 변수 보관, 회전과 잠금, MFA 부재, 사용자 추가 시 재배포
- **A3: Basic 인증을 `user_account` 해시로 검증**
  - 얻는 것: 해시 재사용
  - 잃는 것: 온라인 추측 한도, MFA 부재
- **A4: account JWT + 권한 표(선택)**
  - 얻는 것: 해시와 로그인 한도, TOTP
  - 얻는 것: 세션 폐기 재사용, 요청마다 해제 반영
  - 잃는 것: 운영자의 buyer 연결 계정 로그인 필요(F8), 첫 부여의 DB 작업

- **강제 수단(EXP-096 E1, 각 시나리오 n=200)**
  - service 검사(S), 조건부 SQL(C): **해당 코드 경유 요청**만 차단, 규칙 미지 INSERT(x3) 200/200 통과
  - trigger(T): x3에서 200/200 거절
  - "현재 profile 행" trigger(N): 승인 중 프로필 버전 이전(x2) 200/200 미검출
  - 결론: trigger가 outbox 묶인 버전의 감사 행 판독

## 다루지 않는 것 (정직한 한계)

- **MFA 강제 범위**
  - 운영자: TOTP 등록 완료 필수
  - 미검사: 앱의 **토큰 발급 로그인 TOTP 경유 여부**(access JWT에 인증 수단 claim 부재)
  - 등록 필수, 로그인 시 사용은 account 로그인 규칙 의존(등록 시 challenge 요구)
  - 행동별 재인증과 step-up: 부재
- **계정 잠금**: 기존 `AuthAttemptLimiter` 시간 window 한도만, 영구 잠금과 알림 부재
- **자격 증명 회전, 비밀번호 정책**: 기존 account 규칙(최소 12자)뿐, 운영자 전용 정책 부재
- **담합**: 검증자와 승인자 공모 미차단(4-eyes 본질 한계)
- **DB 권한자**: `payout_operator_account` INSERT와 trigger 비활성 권한자, 범위 밖
- **사람 ≠ account**
  - principal 이름의 1인 지시: 운영 절차(계정 공유 금지) 의존, 앱 검사 불가
  - 한 사람의 2 account 보유 시 규칙 우회
- **소규모 팀 가용성**: 운영자 1명이면 지급 미진행(의도), 운영자 2명 이상 부여 필수
- 다른 운영자 chain(계정 정지, 결제 복구, PayPal 보고서, 웹훅): 단일 자격 증명 유지

## 결과

- [EXP-096](../../03-experiments/EXP-096-operator-identity-maker-checker.md)에 가설별 판정
- ADR-0078 gate 7 갱신: "사람별 신원은 앱에서 충족, MFA와 회전, 잠금은 미충족"
- 나머지 gate 불변

## 되돌리기

1. flag: `ATLAS_SETTLEMENT_PAYOUT_OPERATOR_IDENTITY=shared-credential` 재기동 → 기존 동작(통합 테스트 확인)
2. migration: V5 추가 전용
   - rollback: EXP-096 `undo.sql`(DROP INDEX, TRIGGER 2, FUNCTION 2, TABLE)
   - 실행 확인: 기존 행 해시 V5 전 = rollback 후(EXP-096)
3. 코드만 되돌리고 migration 유지 시
   - 기준 커밋 코드: 동시 승인 패배 측의 `PAYOUT_APPROVED` 추가 쓰기 → 부분 unique 인덱스 오류(중복 행 대신 실패)
   - 방향은 안전, 소음 발생 → 코드 복귀 시 `undo.sql`(EXP-096) 동반
   - 미실시: 기준 커밋 Java 코드의 V5 스키마 실행
   - 확인: SQL 수준 기존 actor 문자열 감사 행 INSERT의 V5 이후 통과

## 배포 전 점검 (사전 부검에서 나온 항목)

- V5 부분 unique 인덱스: 지급 하나에 `PAYOUT_APPROVED` 2건 이상이면 **생성 실패**
- 기준 커밋: 동시 승인 시 해당 행 100라운드 중 100라운드 생성(EXP-096)
- Sandbox의 동시 승인 DB: 중복 기존재 우려
- migration 전 아래 쿼리 결과 0행 확인
- 전제 주의: 저장소 baseline 주석은 미배포 DB 전제, 이 PR은 배포 DB 유무 확인 0건

```sql
SELECT payout_id, count(*) FROM settlement_payout_operator_action
WHERE action = 'PAYOUT_APPROVED' GROUP BY payout_id HAVING count(*) > 1;
```

## 검증 상태

- 측정: EXP-096 E1 각 시나리오 n=200, service와 조건부 SQL과 trigger 비교, 동시 승인 100라운드 중 100라운드
- 계산: 규칙 미지 INSERT 200/200 통과, trigger 200/200 거절, N 200/200 미검출
- 가정: 현재 profile 행 trigger 판독, 4-eyes 본질 한계
- 설계상 제외: MFA 로그인 경유, 계정 잠금, 자격 증명 회전, 담합, DB 권한자, 사람과 account 불일치
- 운영 게이트: 배포 전 중복 `PAYOUT_APPROVED` 0행 확인, 배포 DB 유무 확인
- 추가 검증: EXP-096, ADR-0078
