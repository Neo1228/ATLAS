# ADR-0094: 지급 운영자 2차 인증과 자금 이동 조치 DB 분리

- 상태: 채택(Sandbox/V1 운영자 경계 한정). Live 지급 개방: ADR-0078 gate 충족 뒤 별도 승인
- 날짜: 2026-11-26
- 관련: [ADR-0057](ADR-0057-financial-operation-outbox-and-payout-reconciliation.md), [ADR-0078](ADR-0078-payout-operator-controls-production-gate.md), [ADR-0085](ADR-0085-v1-scope-channel-operator-and-payout-decisions.md)
- 관련: [ADR-0092](ADR-0092-payout-operator-person-identity-and-maker-checker.md), [EXP-102](../../03-experiments/EXP-102-payout-sandbox-e2e-and-q013-closure.md)
- 추적: [Q-013](../../01-requirements/requirements-index.md#assumptions-and-open-questions), [D-169](../../00-governance/decision-log.md), [Issue #671](https://github.com/Neo1228/ATLAS/issues/671)

## 문제

- ADR-0092: 운영자 식별 = account JWT, TOTP 등록 요구
  - MFA 등록 전 password-only access JWT: 등록 뒤에도 지급 경로 통과
- DB trigger: 프로필 검증자와 지급 승인자 분리
  - 재큐, provider 결과 판정, 수동 송금 없음 판정: 동일인 단독
- 일부 조치: provider transfer 시작, payout reservation 해제
  - 서비스 코드 규칙만으로 직접 INSERT 차단 불가

## 측정한 사실

- 기준 코드와 동일한 PostgreSQL 통합 시나리오: 등록 전 password-only access session, 지급 운영자 경로 20/20회 통과
  - TOTP enrollment 완료 뒤 password-only login: MFA challenge 반환, token 미생성
  - 이미 발급한 session: 유효
- 같은 account의 payout 승인 뒤 provider review `NOT_PAID` 판정: 20/20회 성공
  - 반환 payable로 두 번째 payout 요청: 20/20회 성공
- `MANUAL_PAYOUT_SENT` 기록자와 같은 사람의 `MANUAL_NO_TRANSFER_CONFIRMED` 종결: HTTP 200
- 같은 approver의 outbox `NEEDS_REVIEW` 재큐: HTTP 200
  - 사전등록 표에 없는 재큐 위험, 코드 검토 후 탐색적 추가
  - EXP-102에 사전등록 이탈로 표시
- `PAYOUT_REQUEUED`: 같은 stable provider ID와 payload 사용
  - 최초 POST의 provider 미도달 시, 재큐가 첫 실제 transfer 생성
  - 중복 방지: 4-eyes 필요성 대체 불가
- `AuthAttemptLimiterIntegrationTest`: time-window limit 초과 올바른 비밀번호도 차단하는 기존 정책 검증
  - 기본값: LOGIN subject 15분 window 10회, origin 15분 window 60회
  - 영구 계정 잠금과 다른, 만료되는 rate limit

## 결정

1. **MFA 사용과 현재 enrollment generation의 결속(V6)**
   - `refresh_token_family.mfa_verified_at` 추가
   - password-only family: NULL
   - MFA challenge 완료 family(TOTP, 일회용 recovery code): 발급 시각 기록
   - `PayoutOperatorAuthenticationConverter`: JWT `sid` family와 현재 `account_mfa_secret.enabled_at` 동시 판독
     - 운영자 권한 조건: `family.mfa_verified_at >= mfa.enabled_at`
   - Refresh: 같은 family와 표식 유지
   - 기존 session: `NULL`이라 거절, 새 MFA challenge 요구
2. **Family 생성 시각만으로 MFA 추론 금지**
   - MFA disable/re-enrollment: 새 `enabled_at` 생성
   - 이전 enrollment MFA session: 새 enrollment 시각보다 선행
   - 통과 조건: 새 enrollment의 TOTP challenge 완료 session(H4b, EXP-102)
3. **money-moving payout 조치 4-eyes의 PostgreSQL trigger 강제(V6)**

   | 조치 | 구분 | 4-eyes 규칙 | 이유 |
   |---|---|---|---|
   | `PAYOUT_APPROVED` | 송금 intent 생성 | 프로필 버전 검증자와 상이(기존 V5) | recipient 검증과 송금 승인 분리 |
   | `PAYOUT_REQUEUED` | provider 최초 요청 미접수 시 실제 transfer 시작 | 같은 payout의 `PAYOUT_APPROVED` 또는 `PAYOUT_APPROVAL_REPLAYED` actor와 상이 | ambiguous 상태의 단독 재개 차단 |
   | `PROVIDER_REVIEW_PAID` | payout journal 확정 | 같은 payout의 승인, 승인 replay actor와 상이 | provider 결과 판정과 지급 결정 분리 |
   | `PROVIDER_REVIEW_NOT_PAID` | reservation 해제, 같은 payable의 새 payout 요청 가능 | 같은 payout의 승인, 승인 replay actor와 상이 | 잘못된 무이체 판정의 중복 지급 차단 |
   | `MANUAL_NO_TRANSFER_CONFIRMED` | SENT/NEEDS_REVIEW payout의 FAILED 전환과 reservation 해제 | 같은 payout의 `MANUAL_PAYOUT_SENT` actor와 상이 | 송금 기록자의 단독 무송금 선언, 이중 지급 차단 |
   | `MANUAL_PAYOUT_APPROVED` → `MANUAL_PAYOUT_SENT` → `MANUAL_PAYOUT_CONFIRMED` | manual transfer | 기존 V5 trigger대로 인접 단계 actor 분리 | 승인자의 송금 기록, 확인 단독 완료 차단 |
   | `PAYOUT_CANCELLED`, `MANUAL_PAYOUT_FAILED` | 송금 차단 | 단독 허용 | payout 생성, payable 해제 경로의 재송금 차단 |

   - service 검사만 쓰는 대안: EXP-096에서 규칙 미인지 직접 INSERT 200/200 허용, 기각
   - Trigger 검사 시점: action audit row 저장 순간
   - 위반: SQLSTATE `23514` / `SEPARATION_OF_DUTIES`, 전체 transaction rollback
4. **영구 계정 잠금의 V1 미도입**
   - 기존 LOGIN rate limit 사용
   - 영구 잠금의 비용: password guessing 지연 대신 운영자 계정 잠금 DoS
   - 재검토 기준: 운영자 계정 1개의 15분 내 10회 LOGIN subject limit 도달 관측
   - 재검토 기준: 실제 credential attack incident 확인
   - 재검토 시: alert, temporary lockout, 복구 절차 동시 검토
5. **정기 password rotation 미도입**
   - 즉시 회전 검토 조건: credential compromise, 운영자 역할 철회, 법규, 계약상 주기 요구
   - 재검토 입력: 확인된 compromise incident, 보존 기간과 회전 주기를 요구하는 문서화된 compliance 조건
   - acceptance criterion: 변경 전후 기존 refresh family 폐기와 새 credential login 성공의 통합 테스트 증명
6. **South Korea sender eligibility: public sources만으로 미확정**
   - 2026-11-26 PayPal Developer `Countries and supported features` markdown endpoint 재확인
   - 표: 92개 국가 행
   - feature-set `Send, receive, and withdraw` 정의: `Merchants can send payouts from this country`
   - South Korea 행: 부재
   - 페이지 currency-conversion exclusion: `South Korea` 항목
   - exclusion 의미: 수취 국가 자동 환전 문구, South Korea 등록 merchant 송금 불가 문구 아님
   - PayPal 질문: `A business account registered in the Republic of Korea (South Korea) as the sender: can it initiate PayPal Payouts in Live, and if yes, which funding source and payout currencies are enabled?`
   - V1 입장: 서면 답변과 계정별 Live Payouts enablement 증거 전까지 Live payout 가능성 미주장

## 대안과 trade-off

| 안 | 장점 | 기각 이유 또는 비용 |
|---|---|---|
| MFA enrollment 시각과 family created_at 비교 | schema 무수정 | enrollment/login 경합 시 password-only family가 enrollment 이후 생성 |
| access JWT `amr` claim만 | DB 열 부재 | access JWT와 refresh 인증 수단의 일관 무효화·연결 곤란, 권한 확인은 요청별 DB 판독 |
| money-moving 분리를 service 검사로만 | 빠른 구현 | 직접 SQL, 다른 저장 경로의 규칙 우회(EXP-096) |
| 재큐도 단독 허용 | 동일 ID 재사용 중복 방지 | 최초 POST 미접수 시 재큐가 새 transfer 최초 시작 |
| 영구 잠금과 강제 주기 rotation | 정책 단순 | 계정 잠금 DoS, 근거 부재. 기존 throttle과 재설정 유지, incident/규제 시 재검토 |
| Korea sender를 public 표 부재만으로 불가 판정 | 차단 정책 단순 | 표 부재는 명시적 거절 아님, PayPal 서면 확인 요구 |

## 검증, 한계, 되돌리기

- 결과: [EXP-102](../../03-experiments/EXP-102-payout-sandbox-e2e-and-q013-closure.md)에 집계
  - PostgreSQL 통합 테스트 `PayoutOperatorMakerCheckerIntegrationTest` 14건
  - n=20 입력 변형: 등록 전 세션 20/20 → 0/20
  - n=20 입력 변형: MFA 재등록 이전 세션 20/20 → 0/20
  - 같은 account provider 검토 해소: 20/20 → 0/20, 오거절 0/20
  - 변이 12건: 전부 시험 실패
  - 생존 변이 1건(비밀번호 로그인에도 표식 기록): `>= enabled_at` 비교로 관측 동작 동일, 동등 변
  - 실제 Sandbox 앱 전체 지급: 15/15 기대 종결 상태
- 이 ADR의 범위 밖: 두 운영자 공모, 운영자 account 탈취 후 사용(MFA 통과 세션 내 행동), Live
- V6 변경: column 추가, trigger function 교체만. 기존 row 미갱신
- rollback 절차
  1. 애플리케이션 코드의 V6 이전 복귀, flag off, 운영자 경로 폐쇄
  2. `refresh_token_family.mfa_verified_at` 제거, V5 trigger function body 복원
  - V6 column 제거 상태의 V6 코드 실행: operator query 실패, schema downgrade 전 code rollback 필수
- Payout provider feature flag와 worker flag 기본값 `false`
  - 실제 Sandbox credential: repository와 workflow에 미저장

## 참고

- [PayPal countries and supported features](https://developer.paypal.com/payouts/supported-features)
- [PayPal currency conversion](https://developer.paypal.com/payouts/currency-conversion)
- [OWASP Multifactor Authentication Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/Multifactor_Authentication_Cheat_Sheet.html)
- [ADR-0092](ADR-0092-payout-operator-person-identity-and-maker-checker.md)
- [EXP-096](../../03-experiments/EXP-096-operator-identity-maker-checker.md)
