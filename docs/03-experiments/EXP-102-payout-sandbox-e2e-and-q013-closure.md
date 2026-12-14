# EXP-102: Sandbox 앱 전체 지급 E2E와 Q-013 종결

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 질문
  - (a) 지급 경로 전체의 **앱, PostgreSQL, 실제 PayPal Sandbox** 성립 여부
    - 1단계: 정산 원장 → Seller 프로필
    - 2단계: 운영자 검증/승인 → 워커 전송
    - 3단계: provider 항목 상태 → journal
  - (b) Q-013 잔여 운영자 통제의 구현/결정 구분
    - 통제: 로그인 TOTP 강제/잠금/회전/재큐/provider 검토 해소 4-eyes
  - (c) 보내는 국가(운영 법인 소재국) 적격성의 공개 자료 확정 여부
- 상태
  - **완료**
  - 가설/반증 조건/결정 규칙: 실행 전 별도 커밋(마크다운만)으로 고정, 결과는 그 뒤 작성
  - 가설 표와 결정 규칙: 무수정
  - 앱 전체 지급 E2E: 실제 Sandbox 15/15 기대 종결 상태(유형 1)
  - 운영자 MFA 세션/money-moving 4-eyes: PostgreSQL 통합 테스트로 구현(유형 1)
  - 영구 잠금/정기 회전: DECIDED-OUT(유형 2)
  - South Korea 발송 적격성: EXTERNAL-BLOCKED(유형 3)
- 날짜: 2026-11-26
- 참조
  - [Issue #671](https://github.com/Neo1228/ATLAS/issues/671)
  - [ADR-0057](../02-decisions/adr/ADR-0057-financial-operation-outbox-and-payout-reconciliation.md)
  - [ADR-0078](../02-decisions/adr/ADR-0078-payout-operator-controls-production-gate.md)
  - [ADR-0085](../02-decisions/adr/ADR-0085-v1-scope-channel-operator-and-payout-decisions.md)
  - [ADR-0092](../02-decisions/adr/ADR-0092-payout-operator-person-identity-and-maker-checker.md)
  - [EXP-073](EXP-073-paypal-sandbox-payouts-response-shapes.md)
  - [EXP-077](EXP-077-payout-dispatch-provider-integration.md)
  - [EXP-096](EXP-096-operator-identity-maker-checker.md)
- 기준 커밋: `origin/main` e0a2660a

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | 15 payouts, 3 runs |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | No rate/VU; sandbox E2E only |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 검증 상태

- 앱 전체 지급 E2E: `측정`(실제 Sandbox 3회, 지급 15/15, 항목 직접 조회 15/15)
- Q-013 MFA / 4-eyes: `측정`(변이 전건 시험 실패, 생존 1건)
- South Korea 발송 적격성: `운영 게이트`(PayPal / 운영 법인 확인 전, 차단 대상 Live 발송)
- Live 지급 / Live 자격 증명: `설계상 제외`(코드 차단 `liveEndpointRequiresExplicitOptIn`, Sandbox 한정)
- 음성 통제(틀린 금액): `설계상 제외`(금액 비교 1식, 일치 15/15만 주장)

## 문제

- 대상: FR-019, BR-019, Q-013, `◐`/`△` 종결 상태
- 이유 1: 이 실험 전 지급 경로의 앱 전체·실제 Sandbox 검증 0건
  - EXP-073: 앱 미경유 API 직접 호출
  - EXP-077: provider를 가짜 서버로 대체
- 이유 2: 운영자 통제 4가지가 "범위 밖"으로만 기록
- 이유 3: 보내는 국가 적격성 `not confirmed`
- 빈도/금액: 측정 불가로 미기재
- 영향: Live 지급 개시 전 판단 근거 부재

## 이미 아는 것과 모르는 것 (측정 전)

- 안다(EXP-073): Sandbox에서 별도 활성화 없이 지급 생성 201, 항목 `SUCCESS`/`UNCLAIMED` 관측, 단 API 직접 호출
- 안다(EXP-077, EXP-096): 워커/승인 경로는 가짜 PayPal과 PostgreSQL에서 통과, 승인자 ≠ 검증자는 DB trigger로 강제
- 모른다: 앱 전체 경로의 실제 응답 성립 여부
- 모른다: 기본 환율 공급자(BOK ECOS) 키 부재 환경의 공급자 선택
- 모른다: 운영자 JWT의 TOTP 경유 로그인 검사 여부

## 가설과 반증 조건

| # | 가설 | 지표 | 기대값 | 반증 조건 | 결정 |
|---|---|---|---|---|---|
| H1 | Sandbox 앱 전체 경로 성립 | 4조건 충족 지급 수 | 3/3 | 1건이라도 불일치 | 유형 1, 아니면 유형 3/V1 |
| H2 | 미등록 이메일 수취인 `UNCLAIMED`/journal 0 | 상태, journal, 예약 | 2/2, 0건, 유지 | journal 생성/예약 해제 | INV-016 결함 수정 |
| H3 | 같은 Idempotency-Key 재전송 멱등 | 항목 수, journal 수 | 1, 1 | 하나라도 증가 | 멱등 결함 |
| H4 | 등록 전 비밀번호 세션 JWT 통과 | 통과 수 | 전 20/20, 후 0/20 | 변경 전 거절 | 세션별 MFA 표식 |
| H5 | 승인자 본인의 provider 검토 해소 가능 | 해소 비율, 재요청 | 전 20/20, 후 0/20 | 변경 전 차단 | DB trigger 4-eyes |
| H6 | 공개 문서의 South Korea 발송 미명시 | 행/문장 수 | 0 | 명시 행/문장 존재 | 유형 3/V1 |
| H7 | `AuthAttemptLimiter`의 온라인 추측 한도 | 429 비율, 정답 거절 | 429/일시 거절 | 30회 전부 401 | 잠금/회전 결정 |

- H1 상세: Seller 프로필 `US`/USD, 운영자 검증/승인, 워커 전송
- H1 성립 조건: 항목 `SUCCESS`, payout `CONFIRMED`, payout journal 1건, 차변 = 대변
- H1 반증: 항목 비`SUCCESS` 종결, journal 0/2건 이상, PayPal 직접 조회 항목 수 ≠1, 직접 조회 금액/수수료의 DB 불일치
- H2 상세: n=2, `UNCLAIMED`, payout journal 0, 예약 잔액 유지
- H3 상세: provider 성공 뒤 같은 승인 요청 재전송, PayPal 항목/journal 불변
- H4 상세: TOTP 등록 전 비밀번호 세션 access JWT도 지급 운영자 경로 통과, 등록은 검사하지만 세션의 TOTP 경유는 미검사
- H4 결정: 20/20이면 세션별 MFA 검증 표식 구현, 변경 후 TOTP 경유 세션 20/20 통과(오거절 0) 필수
- H5 상세: 같은 운영자의 승인/`NOT_PAID` 해소/두 번째 지급 생성 가능성, n=20
- H5 결정: 20/20이면 DB 거절 23514, 다른 운영자 해소 20/20 통과, 마이그레이션 V6
- H6 상세: 공개 PayPal 문서의 South Korea 사업자 Payouts 발송 가능 여부
- H6 결정: 0이면 유형 3(PayPal 질문/V1 결정), 있으면 문구 인용 갱신
- H7 상세: 영구 잠금은 운영자 로그인 차단 공격 수단
- H7 결정: 한도 존재 시 영구 잠금/회전 정책을 결정으로 종결, 부재 시 구현 대상

## 통제

- 무변경 통제: 변경 전 코드(`origin/main`)에서 같은 측정 선행, H4/H5/H7 기준값 확보
- 음성 통제: provider 진실 대조기에 틀린 금액/존재하지 않는 batch ID 주입, 불일치 보고 확인
- 음성 통제: H4/H5 탐지기는 변경 후 코드의 의도적 규칙 위반 변이로 반응 확인
- 같은 환경 전후: H4/H5는 같은 PostgreSQL 컨테이너 버전/같은 테스트 입력으로 비교

## 표본 크기와 한계

- H1 n=3, H2 n=2
- 0/n 결과: "3/n" 규칙, 0/3이면 실패율 95% 상한 100%, 보장 0
- 3/3의 의미: 이 계정/이 날 Sandbox의 반복, Live 일반화 아님
- H4/H5: 결정적 코드 경로라 n=20은 확률이 아닌 입력 변형(계정 20개)
- 0/20 통과의 의미: "이 경로를 지나는 요청의 미통과"만 서술
- 공유 호스트(다른 에이전트 CPU/Docker 공유): 시간 값은 맥락, 결론은 횟수/불변식

## 교란 요인

| 요인 | 영향 | 배제 방법 |
|---|---|---|
| Sandbox 상태/지연의 일별 변동 | 항목 `PENDING` 장기 체류 | 종료 조건은 항목 상태, 폴링 상한 초과는 "미종결" 기록 |
| 환율 공급자 | 기본 BOK ECOS 키 부재 | `frankfurter` 고정/사실 기록, 결제 FX는 `SYNTHETIC_FIXTURE` |
| 수취인 계정 | Sandbox 개인 계정 1개 | 같은 계정 n=3, 계정 차이 일반화 배제 |
| 합성 FX 라운딩 상한 | 소액 1% 상한 자동 거절 | 10,000원 고정, 상한 거절은 단위 테스트 담당 |
| TOTP 단계 재사용 방지 | 같은 30초 두 번째 코드 거절 | 로그인 사이 다음 단계 대기 |

- Sandbox 폴링 상한 초과: 실패가 아닌 "미종결"로 기록

## 층 이동 계획

- 원칙: 한 번에 한 층, E2E 실패 시 순서대로 축소
- 1층: 하네스 없이 OAuth 토큰/지급 생성 직접 호출, 권한 분리
- 2층: 앱 요청 본문과 provider 응답 키 집합의 직접 조회 대조
- 3층: DB 상태(outbox, 감사 행, journal) 확인
- 금지: 하위 층 통과 전 상위 층 원인 단정

## 결정 대안 (구현 전 비교)

| 안 | 얻는 것 | 잃는 것 |
|---|---|---|
| 현상 유지(문서만 정정) | 코드 변경 0 | H4/H5 참이면 사람 절차 의존 구멍 |
| 세션 MFA 표식 DB 열(V6) | 요청별 TOTP 검증, 경쟁 부재 | 마이그레이션 1건, 로그인/갱신 수정 |
| 등록 시각/세션 생성 시각 비교 | 열 추가 0 | 겹침 시 표식 없는 세션 통과 경쟁 |
| 해소 4-eyes를 service 검사로 | 코드 규모 축소 | EXP-096 E1의 미인지 INSERT 200/200 통과, 우회 가능성 |
| 해소 4-eyes를 DB trigger로(V6) | 우회 경로 0 | 운영자 최소 2명(ADR-0092 전제) |
| IdP/gateway로 MFA/잠금/회전 일괄 | 완결 | 도입/운영 비용, 저장소 부재, 후속 선택지 |

## 사전 부검

- V6 기존 데이터 실패: 열 추가/함수 교체만, 기존 행 무변경, rollback SQL 동시 시험(되돌리기 훈련)
- 기존 운영자 세션 갑작스러운 거절: 의도한 결과(재로그인), 운영 절차 문서 기록
- 운영자 1명: 해소 차단, ADR-0092와 같은 의도된 결과
- 새 trigger의 replay 거절: 재생은 INSERT 없는 반환 경로, 재생 시험으로 확인

## 결정 규칙 (실행 전 확정)

1. H1 3/3이면 유형 1, 권한/계정 오류 증명이면 유형 3, 그 사이는 층 이동으로 축소 후 남은 확인 항목과 범위 기록, 유형 3 종결 금지(재실행)
2. H4/H5 기각을 확정하지 못하면 구현, 기각 시 미구현/기각 증거 기록
3. H6 0이면 유형 3, "확인하지 못했다"로 끝내지 않고 질문/필요 입력/V1 결정 기록
4. H7 결과 무관하게 영구 잠금/회전 정책 미구현(근거는 결과 절), 한도 자체 부재 시에만 구현

## 추가 사전등록 H4b (2026-11-26)

| 가설 | 지표 | 기대값 | 반증 조건 | 결정 |
|---|---|---|---|---|
| MFA 재등록 시 이전 enrollment의 2차 인증 refresh family 차단 | 이전/새 access JWT 검사 n=20 | 전 20/20, 후 0/20/오거절 0 | 변경 전 거절 | `enabled_at` 경계 비교 |

- H4b 상세: 같은 PostgreSQL account에서 disable → 새 secret enrollment/confirm
- H4b 배경: `mfa_verified_at`만으로 enrollment 재설정 구별 불가, `account_mfa_secret.enabled_at`보다 family 인증 표식 이후 여부 비교
- 등록 시각 비교의 용도: 로그인 순간 추측이 아닌 MFA enrollment generation 경계 구분
- Disable 효과: MFA secret row 삭제, re-enrollment가 새 `enabled_at` 생성
- H4b 측정: 경계 이후 처음 재사용된 이전 토큰의 반증 사례 여부 선행 실행

## 사전등록 이탈 기록

- 코드 검토: `PAYOUT_REQUEUED`의 provider 호출 전 재전송 가능성
- 멱등 한계: 같은 `sender_batch_id`/요청 ID는 중복 전송 차단
- 재큐 위험: 첫 요청 미도달 시 실제 지급 최초 생성 가능성
- 분류: 이 조치는 money-moving
- 사전등록 이탈: 이 하위 질문은 초기 표에 부재
- 기준 실행: 보완 회귀 테스트의 변경 전 기준 실행은 이미 수행 완료
- 주장 범위: H1~H7과 같은 사전등록/확증 실험 아님
- 기록 원칙: 변경 전 결과는 탐색 근거로만 기록, 수정 뒤 테스트/변이 결과도 이탈 표시 유지

## 결과 (2026-11-26)

### 실행 환경과 도구

- 앱: `atlas-application.jar`(이 브랜치, `clean` 없이 bootJar)
- 인프라: PostgreSQL 18.6 컨테이너, Toxiproxy 2.12.0, Mailpit v1.34.0(기존 `compose.toxiproxy.yaml` 이미지, `atlasexp=t2` 라벨)
- provider: 실제 PayPal Sandbox(`api-m.sandbox.paypal.com`)만 사용
- 자격 증명: 하네스가 `.env.local`에서 프로세스 안에서만 읽기, 미출력
- 신규 도구: 0건, 기존 `playwright` Chromium, Node 내장 `fetch`, Python 표준 라이브러리만 사용
- 공개 환율: `api.frankfurter.dev`(ECB 기준, 가입 불필요), JVM `hosts`에 이 호스트만 추가 고정
- 호스트 공유: 시간 값 미기재, 판정은 횟수/불변식
- 제외 층: 결제 FX는 기존 하네스와 같은 합성 값
- 지급 FX: 실제 Frankfurter 1345.4 KRW/USD(기준일 2026-11-25)를 지급 스냅샷에 고정

### 실행 중 드러나 고친 결함 3건

| # | 증상 | 원인(확인 방법) | 수정과 검증 |
|---|---|---|---|
| D1 | `provider=frankfurter` 앱 기동 실패 | `CachingExchangeRateProvider`의 `BokEcosExchangeRateProvider` 직접 의존, 컨텍스트 실패 | 위임 대상을 인터페이스/`@Qualifier`로 수신, 시험 2건, 한정자 제거 변이 2건 실패 |
| D2 | `PROVIDER_REJECTED` 종결, 사유 미표기 | 예외 메시지에 상태 코드만 존재, 로그에서 `403 name=NOT_AUTHORIZED` 최초 확인(수정 후 a4) | PayPal 오류 이름/`details[].issue`만 메시지에 포함, 시험 1건, 변이 2건 실패 |
| D3 | Sandbox 지급 생성 403 `NOT_AUTHORIZED` | 지급 OAuth 등록의 `scope=https://uri.paypal.com/services/payments/payouts` 요청 | scope 요청 제거(ADR-0057 갱신), 시험 1건, 변이 1건 실패 |

- D1 상세: 이전 에이전트 기동 로그(local-only), `No qualifying bean of type ...BokEcosExchangeRateProvider`
- D1 검증: 실제 컴포넌트 선언으로 두 설정 확인, 한정자 제거 변이 2건 각각 실패/복원 시 통과
- D2 상세: 문자 집합 `[A-Za-z0-9_. -]`만, 수취인 값 폐기, 워커 WARN 기록
- D2 검증: 시험 1건, 변이 2건 실패
- D3 상세: 문자열 한정 현상, `/services/` 없는 `https://uri.paypal.com/payments/payouts`는 payouts scope 유지/지급 생성 201(2026-11-26 재실행 n=1)
- D3 직접 호출 대조
  - scope 없는 토큰: 지급 생성 201, 배치 조회 400 `VALIDATION_ERROR`
  - scope 요청 토큰: 응답 `scope` `openid` 1개, 지급 생성 403, 배치 조회 403
- D3 수정 효과: 수정 전 a4 지급 1건 `FAILED`, 수정 후 a5/a6/a7 5/5 기대 종결 상태
- D3 발견: EXP-073(2026-11-25)의 "별도 활성화 없이 생성 201"은 scope 미요청 직접 호출 사실
- 최초 기록: 앱 경로의 실제 Sandbox 지급 생성은 이번이 최초

### H1~H3: 앱 전체 경로 (a7, 최종 코드)

- 독립 지급 5건: Seller 3명(성공 3건은 같은 Seller 기간 분리, 미등록 2건은 각각 새 Seller), 지급마다 별도 결제 캡처 1건
- 수취인: 앞 3건 Sandbox 등록 개인 계정, 뒤 2건 PayPal 계정 없는 이메일
- 금액: 지급 요청 10,000원, Frankfurter 1345.4 KRW/USD, 7.44 USD(744센트)
- 이전 실행: a5/a6 같은 결과(a5 3 SUCCESS 2 UNCLAIMED, a6 3 SUCCESS 2 UNCLAIMED, 합계 15/15 기대 종결)

| 지급 | 수취인 | payout | 항목(DB) | 직접 조회: 상태, 수, 금액, 수수료 | journal(줄) | 차변 = 대변(원) | 예약 잔액 | 재생 응답, outbox, 승인 행 |
|---|---|---|---|---|---|---|---|---|
| 1 | 등록 계정 | `CONFIRMED` | `SUCCESS` | `SUCCESS`, 1, 7.44 USD, 0.15 USD | 1(4) | 10,212 = 10,212 | 0 | 202, 1, 1 |
| 2 | 등록 계정 | `CONFIRMED` | `SUCCESS` | `SUCCESS`, 1, 7.44 USD, 0.15 USD | 1(4) | 10,212 = 10,212 | 0 | 202, 1, 1 |
| 3 | 등록 계정 | `CONFIRMED` | `SUCCESS` | `SUCCESS`, 1, 7.44 USD, 0.15 USD | 1(4) | 10,212 = 10,212 | 0 | 202, 1, 1 |
| 4 | 미등록 이메일 | `UNCLAIMED` | `UNCLAIMED` | `UNCLAIMED`, 1, 7.44 USD, 0.15 USD | 0 | 0 | 10,000 | 202, 1, 1 |
| 5 | 미등록 이메일 | `UNCLAIMED` | `UNCLAIMED` | `UNCLAIMED`, 1, 7.44 USD, 0.15 USD | 0 | 0 | 10,000 | 202, 1, 1 |

- 성공 지급 journal 4줄 합 10,212원
  - 지급 10,000원
  - 환율 반올림 비용 10원
  - 수수료 0.15 USD 올림 202원(`PLATFORM_PAYOUT_FEE`)
- 대조: DB 금액/수수료의 PayPal 직접 조회 일치, `sender_item_id` 일치
- 배치 응답 최상위 키: `batch_header, items, links, total_items, total_pages`
- 배치 상태: 항목 `SUCCESS` 뒤에도 `PROCESSING` 잔류 사례(a7 지급 1/2 직접 조회 시점), 앱은 항목 상태 판정이라 영향 0건
- 승인 재생(같은 Idempotency-Key): 지급 5건 전부 202, 4초 뒤 outbox 1건/승인 행 1건/provider 배치 ID 재생 전과 동일
- H3: 직접 조회 항목 수 1, 5/5
- H1: 3/3, 반증 조건 해당 지급 0건, Live 일반화 배제
- H2: 2/2, 상태 `UNCLAIMED`
- H2 부수: journal 0, 예약 10,000원 유지
- H2 수수료: PayPal은 수취인에게도 0.15 USD 표시
- 앱 처리: `UNCLAIMED`에서 `provider_fee_minor` 미기록
- 음성 통제(존재하지 않는 batch ID): a1 하네스 오독으로 HTTP 400, 하네스 중단
- 오독 원인: `sql()`의 앞쪽 빈 열 절단, batch ID 열 밀림
- 관측: 대조기 반응 1/1
- 수정: `sql()`은 뒤쪽 줄바꿈만 절단
- 음성 통제(틀린 금액): `설계상 제외`, 금액 비교는 문자열 동등 비교 1식, 이번 판정은 일치 15/15만 주장

### 소액 제약과 funds 실패 응답

- 10,000원 지급의 환율 반올림 비용 10원(0.1%), 1% 상한 내부
- 상한 초과 소액의 자동 전송 거절: 이번 미재측정(단위 테스트 담당)
- funds 실패 실제 응답: 등록 수취인 건당 한도(60,000 USD) 아래 59,999.00 USD 요청
- 결과: HTTP 422, `name=INSUFFICIENT_FUNDS`(1/1, 자금 이동 0)
- 응답 본문 키: `debug_id, information_link, links, message, name`
- 앱 분류: POST 4xx는 `DEFINITIVE_NO_SEND`, 지급 `FAILED`(`PROVIDER_REJECTED`)
- 앱 전체 재현: 미실시(큰 금액 정산 원장 필요), 근거는 분류 코드/4xx 시험
- 직접 호출 생성: Sandbox 지급 2건(0.74, 7.44 USD) 201/`PENDING` 생성
- 미시험: 최소 금액/funding 사전 확인

### H4/H4b/H5/재큐: 변경 전후 (n=20)

- 변경 전 기준: 이번 커밋 규칙 한 줄씩 되돌린 코드, 같은 PostgreSQL 18.6 컨테이너/같은 입력
- 방식: 기준 규칙 복원, `origin/main` 자체 재빌드 아님

| 가설 | 지표 | 기준 | 변경 후 | 기대 |
|---|---|---|---|---|
| H4 (등록 전 비밀번호 세션) | 운영자 경로 통과 | 20/20 | 0/20 | 일치 |
| H4b (MFA 재등록 이전 세션) | 이전 family 통과 | 20/20 | 0/20 (오거절 0/20) | 일치 |
| H5 (승인자의 provider 검토 해소/재지급) | 해소/재요청 성공 | 20/20, 20/20 | 0/20, 0/20 (오거절 0/20) | 일치 |
| 재큐(탐색, 사전등록 이탈) | 승인자/재생자 재큐 | 허용(규칙 제거 시험 3건, 재큐만 2건) | 403 `SEPARATION_OF_DUTIES`, 직접 INSERT 23514, 다른 운영자 200 | 탐색 |

- 재큐 시험 수: 2026-11-26 재실행으로 1건→2건 정정
- H4b: 사전등록 후 추가 가설("추가 사전등록 H4b")
- H4/H5의 `20/20 → 0/20`: 결정적 코드 경로, 확률이 아닌 입력 변형 20개(계정 20개)

### H7: 로그인 한도 (실제 앱, a7)

- 틀린 비밀번호 30회: 401 30회, 429 0회
- 지연: 앞 10회 30ms 이상(해시 계산), 11~20회 30ms 미만(해시 전 거절)
- 이후 올바른 비밀번호: 401 거절
- 실패 카운터: 30이 아닌 10에서 정지
- 사전 기대 "한도 뒤 429": 상태 코드 불일치, 한도 초과도 401(`INVALID_CREDENTIALS`, 계정 존재 노출 회피 설계, `AuthAttemptLimiterIntegrationTest` 담당)
- 반증 조건 "한도 없이 30번 전부 401": 미충족(한도 존재)
- 판정: 한도 존재(카운터 10, 정답 거절, 시간 window 경과 해제는 기존 통합 테스트)
- 결정 규칙 4: 영구 잠금/정기 회전 미구현(ADR-0094 결정 4/5)

### H6: 공개 문서의 South Korea 발송 (재열람)

- 열람: `https://developer.paypal.com/payouts/supported-features`(Last updated: September 10, 2026)
- 열람: `/payouts/currency-conversion`(Last updated: October 14, 2026), `/payouts/use-payouts/set-up`, `/payouts/fees`
- 추출: 서버 HTML 텍스트
- 지원 국가 표
  - `Send, receive, and withdraw` 53행, `Fully localized` 23행
  - `Send, receive, and withdraw in local currency` 14행
  - `Receive and withdraw` 2행(India, Mexico), 합 92행
- South Korea: 행 0, `KR` 코드 행 0
- feature set 원문: `Send, receive, and withdraw` = "Merchants can send payouts from this country. PayPal account holders can receive and withdraw money."
- feature set 원문: `Receive and withdraw` = "Merchants cannot send payouts from this country. PayPal account holders can receive and withdraw money."
- 표 도입 문장
  - 원문

```text
The following table lists countries eligible for payouts and their available feature sets:
```

- `currency-conversion`의 `South Korea`
  - 원문

```text
Currency conversion is not available for payouts to the following countries and regions
```

- 위치: Asia 목록 내부, 수취 통화 자동 환전이며 발송 가능성과 다른 문장
- 후보 PayPal 본사 페이지 6개: `paypal.com/us|kr/business/payouts-api`, `/kr/business`, `/us/cshelp/article/...help250`, `/us|kr/webapps/mpp/country-worldwide`
- 접근 결과: `urllib` 6/6 HTTP 403, 헤드리스 Chromium 4/4 HTTP 403, 읽기 실패
- 판정: H6 기대값 0 일치(표 행 0, 발송 국가 명시 문장 0)
- 한계: 공개 자료로 South Korea 발송 가능/불가 모두 미확정
- 유형 3: 질문/필요 입력/V1 결정은 ADR-0078 gate 2

### 판정표

| 항목 | 이전 → 이후 | 종결 유형 | 근거 |
|---|---|---|---|
| FR-019 앱 전체 Sandbox E2E | `◐` → `✓` | 1 검증 | 15/15 기대 종결(`SUCCESS` 9, `UNCLAIMED` 6), 직접 조회 일치 |
| BR-019 | `◐` → `✓` | 1 검증 | 재생 202 15/15, outbox/승인 행/배치 ID 불변 |
| Q-013 운영자 MFA 세션 | 미충족 → 충족 | 1 검증 | H4 20/20 → 0/20, H4b 20/20 → 0/20, 변이 실패 |
| Q-013 money-moving 4-eyes | 미충족 → 충족 | 1 검증 | H5 20/20 → 0/20, 재큐 변이 실패, DB trigger |
| Q-013 영구 잠금/정기 회전 | 범위 밖 → 결정 | 2 DECIDED-OUT | 기존 한도(H7), 재검토 ADR-0094 결정 4/5 |
| Q-013 sender country | 미해결 → 외부 차단 | 3 EXTERNAL-BLOCKED | H6, ADR-0078 gate 2 |
| OAuth scope/오류 가시성/Frankfurter 기동 | 미작동 → 수정 | 1 검증 | D1, D2, D3 |

- FR-019 상세: 앱 전체 Sandbox E2E 기록 부재 → 검증 완료
- BR-019 상세: Sandbox 앱 전체 검증 전 → 완료
- BR-019 근거 상세: 재생 뒤 outbox/승인 행/provider 배치 ID 불변은 a6/a7 10/10
- FR-019 근거 상세: 항목 직접 조회 일치(a6/a7 10/10 금액/수수료), journal은 `SUCCESS`만 1건

### 한계와 실행하지 않은 것

- 수취 계정: Sandbox 개인 계정 1개, 미등록 이메일 2종, 계정 차이 일반화 배제, 같은 계정/같은 날 실행이라 날짜 간 변동은 설계상 제외(1회 실행)
- `INSUFFICIENT_FUNDS` 앱 전체 미재현: 근거는 직접 호출 1회/분류 코드
- Live 지급/Live 자격 증명/Live host 미사용(코드 차단: `PayPalPropertiesTest.liveEndpointRequiresExplicitOptIn`)
- H4/H5 변경 전: 기준 규칙 복원 재현, 원본 `origin/main` 별도 빌드 아님
- 이전 에이전트 변경 전 지표/변이 로그(H4 20/20, H5 20/20, 재큐 변경 전 실패): 이번 복원 방식으로 같은 값 재현
- local-only: 이전 에이전트 기동 로그 인용(D1)만 local-only

## 삭제한 파일의 내용

- 범위: 저장소 미업로드 로컬 증거 파일 집계, 원본은 `$TMPDIR` 아래 보존
- 하네스 로그 a1~a7: 결과 JSON 1줄(지급별 상태, journal 수, 직접 조회 값), 앱 로그 WARN 줄
  - a1: `sql()` 열 밀림 중단
  - a2: 앱의 지급 거절 사유 부재, 원인 불명 종료
  - a3: a2와 같은 상태
  - a4: 사유 로그 `403 name=NOT_AUTHORIZED issues=[NOT_AUTHORIZED]`
  - a5/a6/a7: 3 SUCCESS 2 UNCLAIMED(a6/a7은 재생/한도 측정 포함)
- 결과 JSON: 하네스 `RESULTS_DIR`에만 기록, 저장소 미보관
- 직접 호출 기록: scope 없는 토큰의 scope 24개 서비스(`payments/payouts` 부재, 생성 201), scope 요청 토큰 `openid` 1개
- 직접 호출 생성: 201 2건(0.74, 7.44 USD), `INSUFFICIENT_FUNDS` 422 1건의 응답 키 집합
- 변이 결과: 서로 다른 변이 13건 중 12건 시험 실패, 복원 뒤 파일 비교 일치
  - MFA 표식 검사 제거 2건, enrollment 비교 제거 1건
  - MFA 로그인 표식 제거 12건, provider 검토/재큐 규칙 동시 제거 3건
  - 재큐 규칙만 제거 2건(2026-11-26 재실행으로 1건→2건 정정)
  - 승인 재생 제외 1건, 송금 없음 규칙 제거 1건
  - 환율 공급자 한정자 제거 2건 각 1건, OAuth scope 되살림 1건, 오류 요약 제거 1건, 이메일 허용 1건
- 생존 변이 1건: 비밀번호 로그인 MFA 표식 부여, 동등 변이
  - 이유: `>= enabled_at` 비교로 비밀번호 세션은 등록 이전이라 거절, 등록 이후 비밀번호 로그인은 MFA challenge 반환/세션 미생성, 관측 동작 동일
- 공개 문서 스냅샷
  - 지원 국가 표 92행 feature set 집계/국가 행 부재
  - 환율 변환 제외 목록 South Korea 줄
  - PayPal 본사 403 목록
- 컨테이너: `atlasexp=t2` 라벨/네트워크는 실행 종료 시 `compose down` 제거, 잔여 컨테이너 0

## 재실행 결과 (2026-11-26, #707)

- 이슈: [Issue #707](https://github.com/Neo1228/ATLAS/issues/707)
- 대상: 결과/판정표 중 근거가 "에이전트 보고"/로컬 전용인 주장
- Sandbox 호출: 같은 앱/같은 자격 증명(값 미기재), `api-m.sandbox.paypal.com`만, 금액 USD 0.01
- DB 트리거/MFA/결제 변이: 커밋된 시험을 하나씩 변이, 대상 클래스 실행, 복원, `git show origin/main:<경로> | cmp` 일치
- 변이 확인: 통과/실패만 확인, 호스트 부하 무관(호스트 잠금 미사용)
- Sandbox 호출: provider 수준 같은 응답 재현

### 실제 Sandbox 지급 호출(provider 수준)

| 주장 | 다시 실행한 것 | 관측(n) | 판정 |
| --- | --- | --- | --- |
| D3: scope 요청 토큰은 `openid`만/생성 403 | scope 토큰 발급/`POST /v1/payments/payouts` | 토큰 200, `[openid]`, 403 `NOT_AUTHORIZED`(n=1), `openid`만 요청도 403, 임의 scope도 403 | 재현 ✓ |
| D3: scope 없는 토큰은 생성 201 | scope 없는 토큰으로 2건 생성(등록/미등록 수취) | 둘 다 201/`PENDING`, 코드는 `.scope(...)` 부재, 토큰 scope 30개 | 재현 ✓(개수 상이) |
| D3 보강: `/services/` 없는 payouts 경로 요청 | 같은 토큰 요청/생성 1건 | payouts scope 유지/201(n=1) | 새 관측 |
| D3: 미존재 배치 조회/잘못된 본문 | 빈 `items` 지급 생성 | 권한 토큰 400 `VALIDATION_ERROR`, 잘못된 scope 토큰 403(n=1씩) | 재현 ✓ |
| 응답 모양: 201 `PENDING` → `PROCESSING` → `SUCCESS` | 지급 3건 생성/조회 5번 | 8초 뒤 `PROCESSING`, 35초 뒤 `SUCCESS`, 미가입 이메일 `UNCLAIMED`(각 n=1) | 모양 재현 ✓ |
| 같은 `sender_batch_id` 재전송 | 같은/새 `PayPal-Request-Id`로 3번 생성 | 3번 모두 400 `USER_BUSINESS_ERROR`, 필드 `SENDER_BATCH_ID` | EXP-073 일치 ✓ |
| 요약의 OAuth scope 판정 | 위 두 행 | 앱 경로(scope 없음) 생성, `/services/payments/payouts`만 403 | 재현 ✓ |

- scope 문자열 차이: 위 "24개"와 현재 30개의 차이 원인은 확인 0건(추가 조사 항목)
- `/services/` 없는 경로 부재: 토큰 payouts scope 유지
- `sender_batch_id` 재전송 상세: "Batch with given sender_batch_id already exists", 200 재생 아님, 원 배치 ID/링크 부재
- 문서/ADR-0094의 "같은 배치 ID 재전송이 원래 배치를 반환" 문장: 미발견

### 운영자 MFA/4-eyes DB 트리거 변이

- 기준선: `PayoutOperatorMakerCheckerIntegrationTest` + `AccountAuthenticationIntegrationTest` 26개 통과, 실패 0, skipped 0
- 단독 기준선: `PayoutOperatorMakerCheckerIntegrationTest` 15개, EXP-096의 8개에서 #680이 증가
- 시험 DB: Flyway V1~V6 마이그레이션의 Testcontainers PostgreSQL 18.6, 변이 마이그레이션이 곧 시험 DB

| 변이(정확한 내용) | 실패한 시험 수(이름) | `cmp` |
| --- | --- | --- |
| V6 승인-검증자 규칙 끔 | 3(`theSameOperatorCannotApprove...`, `theRuleCompares...`, `concurrentApprovals...`) | 일치 |
| 수동 송금 승인≠송금 규칙 끔 | 1(`manualPayoutStepsRequireDifferentOperators`) | 일치 |
| 송금≠확인 규칙 끔 | 1(같은 시험) | 일치 |
| provider 검토 3종/재큐 규칙 모두 끔 | 3(`anOperatorWhoReplayed...`, `requeueThatCanStart...`, `aProviderReviewCannot...`) | 일치 |
| 재큐 규칙만 끔 | **2**(`anOperatorWhoReplayed...`, `requeueThatCanStart...`) | 일치 |
| provider 검토만 끔(재큐 유지) | 1(`aProviderReviewCannot...`) | 일치 |
| `PROVIDER_REVIEW_PAID`만/`NOT_PAID`만 제거 | 각 1(같은 검토 시험) | 일치 |
| 승인 재생을 이전 승인 집합에서 제외 | 1(`anOperatorWhoReplayed...`) | 일치 |
| 송금 없음 확정 규칙 끔 | 1(`aLegacyNoTransferConfirmation...`) | 일치 |
| 사람 계정 아닌 행동자 면제 가드 삭제 | 1(`actorsThatAreNotPersonAccounts...`) | 일치 |
| 운영자 행동 트리거 통째로 삭제 | 9 | 일치 |
| V5 프로필 검증자≠수취인 규칙 끔 | 1(`anOperatorCannotVerify...`) | 일치 |
| `isActivePayoutOperator` MFA 검사 제거 | 2(`aSessionThatNeverPassed...`, `aSessionFromAnOlderMfa...`) | 일치 |
| 위 비교를 `IS NOT NULL`로 약화 | 1(`aSessionFromAnOlderMfa...`) | 일치 |
| MFA 로그인 표식 미부여 | 12 | 일치 |
| 세션 family 미사용 | 12 | 일치 |
| `23514`의 403 `SEPARATION_OF_DUTIES` 변환 제거 | 8 | 일치 |
| 비밀번호 로그인 MFA 표식 부여(동등 변이) | 0(생존) | 일치 |
| `AccountServiceTest`에 MFA 표식 제거 적용 | 0(생존) | 일치 |

- 결과: 트리거 분기/MFA 검사는 변이 전건 시험 실패(재현 ✓)
- 생존 변이: 비밀번호 로그인 표식 변이만 생존(재현 ✓, `>= enabled_at` 비교 차단)
- 모순 정정: "재큐 규칙만 제거"는 문서 1건/이번 2건, 승인 재생자 재큐 시험과 다른 운영자 재큐 시험
- 문서 정정: 재큐 행/변이 결과 목록 두 문장을 2건으로 수정
- 새 관측: `AccountServiceTest`(단위, 23개)는 MFA 로그인 표식 제거 미탐지, 통합 시험만 탐지
- rollback SQL: 커밋된 시험 부재(`git grep 'DROP COLUMN mfa_verified_at'`는 V6 머리 주석만)
- 수동 확인: `atlasexp=claims` PostgreSQL 18.6에서 V1~V6 적용/rollback/V6 재적용 1회
- 자동 시험 아님

### 결제 쪽 변이와 앱 전체 지급 E2E

- 기준선(변이 없음, `--no-build-cache`)
  - `PayPalOAuth2ClientConfigurationTest` 2, `CachingExchangeRateProviderTest` 8
  - `FrankfurterExchangeRateProviderWiringTest` 2, `PayPalPayoutsRestClientTest` 10
  - 합계 22 통과
- 변이 문자열: 문서에 원문 부재, 같은 의도로 재작성/적용

| 변이 | 실패한 시험 | `cmp` |
| --- | --- | --- |
| D1: `BokEcosExchangeRateProvider` `@Qualifier` 제거 | 1(`bokEcosProviderRemains...`) | 일치 |
| D1: `FrankfurterExchangeRateProvider` 같은 한정자 제거 | 1(`frankfurterProviderIsWrapped...`) | 일치 |
| D3: 지급 OAuth `scope(...)` 되살림 | 1(`payoutsRegistrationIsSeparate...`) | 일치 |
| D2: `errorSummary(payload)` 제거 | 1(`definitiveRejectionCarries...`) | 일치 |
| D2: 오류 코드 정규식 `@` 허용 | 1(같은 시험) | 일치 |

- 결과: 변이 5건 전부 지정 시험 실패, 복원 뒤 `cmp` 일치(재현 ✓)
- 새 관측: `CachingExchangeRateProvider` 생성자 매개변수 `@Qualifier` 제거 2건은 시험 통과, 구성마다 위임 빈 1개라 타입 주입, 시험 대상은 구성 요소 선언 한정자
- D1 기동 실패 증상: 이전 에이전트 로그 인용, 이번 미재현
- D1 재현 시도: #680 `exchange` 패키지 수정 hunk 3개 rollback, 현재 시험의 수정 후 생성자 시그니처로 `compileTestJava` 실패
- D1 미실시: 수정 전 앱 기동은 전체 스택 필요, 증상 기록 `local-only` 유지, 수정은 한정자 변이 2건이 담당

### 앱 전체 지급 E2E(실제 Sandbox, 15/15)

- 실행: `load-tests/paypal-real-fault/run-local.sh`를 `REAL_SANDBOX_OPT_IN=YES PAYOUT_E2E=YES`로 3번
- 고정 사양: 이 하네스의 지급 모드 1회 5건
  - 등록 개인 계정 수취 3건: `SUCCESS` 기대
  - 새 이메일 수취 2건: `UNCLAIMED` 기대
- 인프라: 이 브랜치 `bootJar`, PostgreSQL, Toxiproxy, Mailpit
- 실제 Sandbox: PayPal Sandbox만 사용
- 실행 자원: 위 컨테이너 구성
- 컨테이너 제거: `atlasexp=claims` 라벨 컨테이너는 종료 시 제거, 잔여 0
- 실행 조건: 통과/실패만 확인, 호스트 잠금 없이 `nice`

| 관측 | 결과(3회, 지급 15건) | 문서 주장 |
| --- | --- | --- |
| 기대 종결 상태 | 15/15: `SUCCESS` 9, `UNCLAIMED` 6, 3회 종료 코드 0 | 15/15(`SUCCESS` 9, `UNCLAIMED` 6) ✓ |
| journal | `SUCCESS` 9건 각 1건(4줄, 균형), `UNCLAIMED` 6건 0건, 예약 0/10,000원 유지 | "`SUCCESS`만 1건" ✓ |
| 승인 재생 응답 | 202 15/15, outbox/승인 행/배치 ID 불변 15/15 | 202 15/15 ✓ |
| 항목 직접 조회 | 15/15 항목 1개, 7.44 USD, 0.15 USD, `sender_item_id` 일치 | a6/a7 10/10 일치 ✓ |

- 재현 ✓: E2E 주장 전부 같은 값 재현
- 미재현: PayPal 호출 정확한 횟수(앱 로그에 provider 호출 줄 부재, 하네스 미집계, 생성/조회/상세 조회의 지급 건수 비례만 확인)
- a1~a4 실패(`sql()` 열 밀림, 403 `NOT_AUTHORIZED`): 현재 코드 미재현, 수정 반영 의미
- 신규 Sandbox 데이터: 지급 15건(각 7.44 USD 상당, 수수료 0.15 USD)

### 확신도 갱신과 문장 정정

- 판정표의 "Q-013 운영자 MFA 세션"/"Q-013 money-moving 4-eyes": 변이 실패 확인을 위 두 표로 재확인, 확신도 유지
- 판정표의 "OAuth scope/오류 사유 가시성/Frankfurter 기동"/D3 서술
- 단서: "payouts scope 요청이 토큰을 `openid`로 축소"는 `/services/payments/payouts` 문자열 한정
- 부착 위치: 이 문서, ADR-0057, ADR-0078
- `/services/` 없는 문자열: payouts scope 유지(Sandbox, 2026-11-26, n=1)
- 호출 횟수(Sandbox REST, EXP-103 재실행 합산 토큰 요청 33번 포함)
  - 지급 생성 10(201 3, 403 3, 400 4), 지급 조회 5(200)
  - 그 밖 호출: EXP-103 재실행 절(전체 526)
- 생성 Sandbox 데이터: 지급 3건 USD 0.01(구매자 계정 2, 미등록 이메일 1)
