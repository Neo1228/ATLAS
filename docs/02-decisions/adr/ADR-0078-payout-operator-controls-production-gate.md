# ADR-0078: Seller 지급 운영자 통제와 Live gate

- 상태: 채택(제안 PR, 병합은 통합 담당), Sandbox 전용
  - 갱신: 운영자 사람별 신원과 승인자 ≠ 검증자 강제는 [ADR-0092](ADR-0092-payout-operator-person-identity-and-maker-checker.md)에서 구현
  - 사실 1의 "없음" 행(사람별 신원, 운영자 간 maker-checker): 기준 커밋 546d8002 시점 사실
  - gate 7 행: 현재 상태
  - Live 지급: 이 문서의 gate 전부 종결 뒤 별도 결정
  - 갱신(2026-11-26): gate 11개를 종결 유형(1 검증, 2 결정, 3 외부 차단)으로 재작성
    - 근거: [ADR-0094](ADR-0094-payout-mfa-session-and-resolution-controls.md), [EXP-102](../../03-experiments/EXP-102-payout-sandbox-e2e-and-q013-closure.md)
    - gate 1, 2, 4, 5: Live 미개방
    - 입력: PayPal 또는 treasury
- 날짜: 2026-11-25
- 관련: [ADR-0057](ADR-0057-financial-operation-outbox-and-payout-reconciliation.md), [ADR-0052](ADR-0052-settlement-fee-reserve-payout.md), [ADR-0027](ADR-0027-account-jwt-authentication.md), [EXP-073](../../03-experiments/EXP-073-paypal-sandbox-payouts-response-shapes.md)
- 추적: [Q-013](../../01-requirements/requirements-index.md), [D-142](../../00-governance/decision-log.md#d-142), [Issue #621](https://github.com/Neo1228/ATLAS/issues/621)

## 문제

- Q-013의 production 전 잔여 항목
  - PayPal Payouts 상인 권한, funding source, 수취 국가, 통화 적격성
  - USD 지갑, 환율, provider fee, 프로필 검토 증거
  - 운영자 maker-checker, MFA, 지급 일정
- 코드 보유 통제와 부재 통제, 외부 전제의 단일 정리 0건
  - "정책으로 막았다"와 "코드로 막았다" 구분 불가
- 이 ADR 범위: 두 층의 분리, V1 코드 변경 근거 비교

## 사실 1: 코드에 있는 통제와 없는 통제

- 기준 커밋: `origin/main` 546d8002, 줄 번호는 이 커밋 기준

| 통제 | 있나 | 근거 |
| --- | --- | --- |
| 지급 경로 기본 비활성 | 적용 | `application.yml` flag 3개 false, 컨트롤러 3개 조건부 등록 |
| 운영자 경로 인증 | 적용 | Basic + `ROLE_SETTLEMENT_PAYOUT_OPERATOR`, 세션 0건 |
| Seller와 운영자 분리(maker와 checker) | 적용 | Seller 생성/요청, 운영자 검증/승인, URL 공간 분리 |
| 프로필 검증 증거 | 부분 적용 | `verify` 요건 4개, DB `verified_at`, `verified_by` 제약 |
| 감사 행과 멱등성 | 적용 | action table 2개, unique key, 상태 전이와 같은 트랜잭션 |
| 감사 actor 인증 principal 출처 | 적용, 테스트 추가 | 컨트롤러 principal, 요청 본문 actor 0건 |
| 운영자 인증 경계 테스트 | 신규 추가 | 테스트 파일 grep 0건, 형제 chain 보유 |
| 사람별 운영자 신원 | 미적용 | 설정 1쌍, `InMemoryUserDetailsManager` 사용자 1명 |
| 운영자 간 maker-checker | 미적용 | `verified_by` 미조회, 동일인 차단 수단 0건 |
| MFA | 미적용 | HTTP Basic 단일 비밀번호 |
| 지급 일정 | 정의 0건 | 지급 생성 `@Scheduled` 0건 |
| 건당 한도, 잔액 사전 확인 | 미적용 | `atlas-payment` grep 0건, 미열람 경로 잔존 |

- 지급 경로 기본 비활성: 적용
  - `application.yml:171`(`ATLAS_PAYPAL_PAYOUTS_ENABLED:false`), `:177` worker `false`, `:188` operator `false`
  - 컨트롤러 3개: `@ConditionalOnProperty` 활성 시에만 등록(`PayPalPayoutOperatorController:26-27`)
- 운영자 경로 인증: 적용
  - `SettlementPayoutOperatorSecurityConfiguration:25-57`
  - 대상: `/api/internal/settlement/payouts/**`, `payout-profiles/**`
  - 요건: `ROLE_SETTLEMENT_PAYOUT_OPERATOR` + HTTP Basic, 세션 0건
  - 기동 실패: username 공백 또는 비밀번호 32자 미만(`:38-41`)
- Seller와 운영자 분리(maker와 checker): 적용
  - 프로필 생성: Seller(`SellerPayoutProfileService.configure:45-86`, `PROFILE_SUBMITTED`)
  - 프로필 검증: 운영자(`verify:89-138`)
  - 지급 요청: Seller(`SellerPayoutController:30,56`, `REQUESTED`)
  - 지급 승인: 운영자(`PayoutDispatchApprovalService.approve:51-94`)
  - URL 공간: 두 쪽 상이, 운영자 chain `securityMatcher`는 internal 경로만
  - 설계상 제외: Seller JWT chain 세부(ADR-0027 참조)
- 프로필 검증 증거: 형식 검사 적용
  - `verify` 요건: `profileVersion` 일치, `PENDING_REVIEW` 상태, 증거 참조 `[A-Za-z0-9][A-Za-z0-9._:/-]{0,499}`
  - `verify` 요건: 연결 계정의 이메일 인증
  - DB 제약: `ACTIVE`이면 `verified_at`, `verified_by` 필수(`V1__baseline.sql:1164`, `seller_payout_profile_verification_check`)
  - 증거 참조 성격: 검토 내용을 담지 않는 문자열 토큰
- 감사 행과 멱등성: 적용
  - `seller_payout_profile_action`(`V1:1172-1184`, unique `(seller_id, idempotency_key)`)
  - `settlement_payout_operator_action`(`V1:1344-1353`, unique `(payout_id, idempotency_key)`)
  - 기록 항목: actor, reason, 요청 해시
  - 원자성: 상태 전이, outbox intent, 감사 행이 한 트랜잭션(`PayoutDispatchApprovalCommitService.approve:45-79`)
  - action 값: V2 CHECK로 폐쇄
- 감사 actor 출처: 있음, 이번 테스트 추가
  - 근거: `PayPalPayoutOperatorController:43-44`, `SettlementPayoutProfileOperatorController`
  - 요청 본문: `reason`, `evidenceReference`만, actor 0건
- 운영자 인증 경계 테스트: 없었음, 이번 추가
  - `git grep "settlement.payout.operator\|SETTLEMENT_PAYOUT_OPERATOR"` 테스트 파일 결과 0건
  - 형제 chain(`PayPalReportOperatorSecurityTest`): 테스트 보유
- 사람별 운영자 신원: 미적용
  - 운영자 설정: username, password 1쌍
  - `InMemoryUserDetailsManager` 사용자 1명 생성(`:42-45`)
  - 감사 행 actor: 모든 운영자 동일 문자열
- 운영자 간 maker-checker: 미적용
  - `PayoutDispatchApprovalService.approve`: 프로필 검증자(`verified_by`) 미조회
  - `ActiveRecipient`: 검증자 필드 0건
  - 검증자와 승인자 동일인 차단 수단 0건, 신원 1개로 구분 불가
- MFA: 미적용
  - 방식: HTTP Basic 단일 비밀번호
- 지급 일정: 정의 0건
  - 지급 생성 경로: Seller 요청만
  - 지급 생성 `@Scheduled`: 0건
  - `@Scheduled` 용도: `PayoutDispatchWorker` outbox 폴링, `PayoutRiskMetrics`
- 건당 한도, provider 잔액 사전 확인: 미적용(코드 0건)
  - 탐색 범위: `atlas-payment/src/main`, `service/payout`
  - `insufficient`, 건당 상한 관련 코드 0건(git grep)
  - 미배제: 미열람 경로의 코드 잔존

- 요약: "Seller가 만들고 운영자가 승인한다"는 두 주체 분리는 구조로 강제
- 부재 항목: 운영자끼리 분리, 사람별 신원, MFA
  - 공통 뿌리: 운영자 신원 1개

## 사실 2: PayPal 공식 문서에서 확인한 전제

- 확인 시점: 2026-11-25, 페이지 본문 열람
- 페이지 성격: 클라이언트 렌더링 셸, 서버 HTML 텍스트 추출로 판독

| 주제 | 확인한 내용 | 출처 |
| --- | --- | --- |
| 상인 권한 | Live Payouts는 검증된 Business 계정 필요, 지원센터 활성화 요청 | [Set up accounts](https://developer.paypal.com/payouts/use-payouts/set-up) |
| Funding | 계정 잔액 필요, 송금 통화 잔액에서 수수료 차감 | [Fees](https://developer.paypal.com/payouts/fees) |
| Provider fee | 송금자 부담, 국가·국내외 구분별 2% 변동 수수료 | Fees 페이지 |
| 건당 한도 | 등록 60,000 USD, 미등록 20,000 USD, 배치 상한 0건 | Fees 페이지 |
| 수취 국가 | 국가 코드 92행, 개요 96개국, South Korea 0행 | [Countries](https://developer.paypal.com/payouts/supported-features) |
| 통화 변환 | South Korea는 변환 불가 국가 목록 포함 | [Currency conversion](https://developer.paypal.com/payouts/currency-conversion) |
| API 사전 조건 | sandbox, Business 설정, funding, `PayPal-Request-Id` 멱등 | [Use Payouts API](https://developer.paypal.com/docs/payouts/standard/integrate-api) |

- 상인 권한
  - Live Payouts 요건: 검증된 PayPal Business 계정
  - 선행 절차: 신원 확인, 이메일 확인, 은행 계좌 또는 카드 연결
  - 추가 절차: **PayPal 지원에 Payouts 활성화 요청**
  - 출처: [Set up accounts and environment for payouts](https://developer.paypal.com/payouts/use-payouts/set-up) (Last updated: September 10, 2026)
- Funding
  - 요건: 계정의 충분한 잔액
  - 안내 항목: 자금 연결, 잔액 이체, auto-funding
  - 수수료 차감: **송금하는 통화** 잔액에서 금액과 함께
  - 출처: 같은 페이지, [Fees and transaction limits](https://developer.paypal.com/payouts/fees) (Last updated: October 14, 2026)
- Provider fee
  - 부담 주체: 송금자
  - 비율: 보내는 국가와 국내/국제 구분별, 상한 존재, 일반적으로 변동 수수료 2%
  - 통화 변환: 추가 수수료
  - 정확한 요율: Merchant Fees 페이지 안내(미열람)
  - 출처: Fees 페이지
- 건당 한도
  - USD 기준: 등록 수취인 60,000, 미등록 수취인 20,000
  - 배치 총액 상한: 0건
  - 출처: Fees 페이지
- 수취 국가
  - 지원 국가 표: 국가별 기능 집합(Send/receive/withdraw 등)
  - 국가 코드 행 수: 92행
  - 같은 문서군 개요 표기: 96개국
  - 차이 원인: 미확정
  - **South Korea 행: 표에 0행**
  - 출처: [Countries and supported features](https://developer.paypal.com/payouts/supported-features)
- 통화 변환
  - South Korea: 통화 변환 불가 국가 목록(Asia) 포함
  - ADR-0057 주장: 현 페이지로 재확인
  - 출처: [Currency conversion](https://developer.paypal.com/payouts/currency-conversion) (Last updated: October 14, 2026)
- API 사전 조건
  - 조건: sandbox 설정, Business 계정 설정, 계정 funding
  - 멱등성: `PayPal-Request-Id` 헤더와 `sender_batch_id`
  - 출처: [Use Payouts API](https://developer.paypal.com/docs/payouts/standard/integrate-api) (Last updated: September 10, 2026)

- 외부 확인 불가 항목의 현재 상태(2026-11-26, [EXP-102](../../03-experiments/EXP-102-payout-sandbox-e2e-and-q013-closure.md))
  - South Korea 운영 법인 Business 계정의 Payouts 발송 가능 여부: 공개 문서로 미결정
    - 지원 국가 표 92행 중 South Korea 0행
    - 표 도입 문장: `The following table lists countries eligible for payouts and their available feature sets`
    - 발송 불가 명시 문장: 0건
    - "Merchants cannot send payouts from this country": `Receive and withdraw` 2행, India와 Mexico 설명
    - gate 2 처리: 유형 3(외부 차단)으로 종결
  - PayPal 고객센터 신청 안내(help250), 본사 페이지 6개: HTTP 403
    - 시도: `urllib` 6/6, 헤드리스 Chromium 4/4 실패
    - "지원에 활성화 요청" 근거: 개발자 문서 서술(`use-payouts/set-up`)
    - 인용: `Work with your account manager, call 1-888-221-1161, or contact PayPal to request Payouts access`
    - Merchant Fees 페이지: 403
  - Sandbox 사실: 앱 전체 경로 지급 생성 15/15 성공(EXP-102)
    - EXP-073 "별도 활성화 없이 생성 201": OAuth scope 미요청 직접 호출
    - 앱 요청 `/services/payments/payouts` scope: 토큰 `openid` 축소로 403(2026-11-26 재실행 n=1)
    - 이 결함: 이번 수정
    - Sandbox 사실의 Live 권한 증거: 0건

## 대안

| 안 | 내용 | 얻는 것 | 잃는 것 |
| --- | --- | --- | --- |
| (a) V1 한계 명시 + production gate | 코드 무변경, 사실과 gate 문서 고정 | 변경 최소, 거짓 안전감 0건 | 코드 강제 0건, 사람 절차 의존 |
| (b) 코드 maker-checker 강제 | `approve`에서 `verified_by`와 actor 비교 | 동일인 검증·승인 차단 | 현재 설정 전 승인 거절 |
| (c-1) MFA ATLAS 구현 | Basic chain에 2차 인증 추가 | 앱 단일 완결 | 인증 책임 앱 부담, SSOT 위험 |
| (c-2) MFA와 신원은 IdP 또는 gateway | 앱은 principal 이름만 수신 | 앱 코드 증가 0건 | IdP 도입과 운영 필요 |

- (a) 현 상태의 V1 Sandbox 한계 명시 + production gate: 채택
  - 내용: 코드 무변경, 위 사실과 gate 체크리스트 문서 고정
  - 테스트 범위: 인증 경계 회귀만
  - 얻는 것: 변경 최소, 거짓 안전감 0건
  - 얻는 것: Live 전 부재 항목의 단일 확인
  - 잃는 것: 운영자 간 분리의 코드 강제 0건
  - 잃는 것: Live 전 gate의 사람 절차 의존
- (b) 코드 maker-checker 강제(승인자 ≠ 프로필 검증자): 미채택
  - 내용: `approve`에서 `verified_by`와 actor 비교, 동일 시 거절
  - 얻는 것: 같은 사람의 검증과 승인 경로 차단
  - 잃는 것: 신원 1개로 **현재 설정에서는 모든 승인 거절**
  - 전제 변경: 운영자 설정의 사용자 목록과 역할 구조
  - 전제 변경 범위: 설정 형식, 역할 2개, 기동 검증, 문서 변경
  - DB 보호: `seller_payout_profile.verified_by`와 `settlement_payout_operator_action.actor`의 테이블 분리로 CHECK 불가
  - DB 보호 대안: trigger, 비용 큼
  - 잔존 위험: 비밀번호 공유, MFA 부재
  - 비용 성격: 코드 열람 추정, 구현 측정 0건
- (c-1) MFA의 ATLAS 구현(TOTP 등): 미채택
  - 내용: Basic chain에 2차 인증 추가
  - 얻는 것: 앱 단일 완결
  - 잃는 것: 인증, 등록, 복구, 분실 절차의 앱 부담
  - 책임 배치: 운영자 인증은 인프라 계층, 앱은 principal만 수신
  - SSOT 위험: 인증 로직 2곳
- (c-2) MFA와 사람별 신원의 IdP 또는 gateway 담당: 채택
  - 내용: 앱은 인증된 principal 이름을 감사 actor로 수신(현 구조 동일)
  - 얻는 것: 앱 코드 증가 0건
  - 얻는 것: 사람별 신원 확보 시 (b) 비용 감소
  - 잃는 것: IdP 또는 gateway 도입과 운영, 이 저장소 미보유

## 결정

- 결정 1: (a)를 V1 범위로 채택
  - 운영자 maker-checker와 MFA: V1 Sandbox의 **의도적 부재 통제**
  - 기록 위치: 이 문서, 코드 옆 Javadoc
  - 근거: V1은 feature flag off Sandbox, Live 자격 증명 미사용
  - 위협: 움직이는 돈 0건으로 "Sandbox 오염"
  - 비용 판단: 신원 모델 변경 비용이 위협보다 큼
  - 유효 범위: Live 개방 시점까지
  - gate 기록 위치: 이 문서
- 결정 2: (b) 미구현
  - 단일 신원 효과: 전부 거절 또는 의미 0건
  - 선행 조건: 신원 모델 변경
  - 구현 시점: 사람별 신원 확보 후
  - 구현 내용: 승인 전 `verified_by` 비교 1줄 검사, PostgreSQL 통합 테스트(gate 7)
- 결정 3: MFA는 (c-2)로 결정
  - 책임: 앱이 아니라 IdP 또는 gateway
  - 앱 전제: 인증된 principal 이름의 사람 1명 지시
  - 전제 기록: `SettlementPayoutOperatorSecurityConfiguration` 클래스 Javadoc
- 결정 4: 코드 변경은 테스트 1개로 한정
  - 배경: 지급 승인과 프로필 검증의 유일한 관문인 운영자 인증 경계에 테스트 0건
  - `PayoutOperatorSecurityTest` 불변식 2개
    - (1) 자격 증명 부재 또는 오류 시 401, 서비스 호출 0건
    - (2) 감사 actor는 요청 본문이 아니라 인증 principal
  - 운영 코드 동작 변경 0건, Javadoc 1블록 추가

## Production gate 체크리스트

- 개방 조건: 아래 전 항목 종결
- 코드 아닌 증거 항목: 증거 위치 지정, 이 표에 링크
- 종결 유형
  - **1** 검증: 실행한 명령과 결과
  - **2** 결정: 이유, 대안, 재검토 조건의 같은 행 기록
  - **3** 외부 차단: 증거, 필요한 입력, V1의 무입력 수행 범위
- 모든 Live gate의 종결 조건: 아래 인수 기준 충족

| # | gate | 인수 기준 | 담당 | 상태 (종결 유형) |
| --- | --- | --- | --- | --- |
| 1 | Live 계정 검증과 Payouts 활성화 | PayPal 서면 회신 사본 1건 | treasury | 외부 차단(3) |
| 2 | 보내는 국가 적격성 | PayPal 서면 답변 | compliance, treasury | 외부 차단(3) |
| 3 | 수취 국가와 통화 | 국가 행, 환전 목록, E2E 3건 | product, compliance | 충족(1), US |
| 4 | Funding 잔액 | funding 절차 문서, 부족 응답 재현 | treasury | 외부 차단(3) |
| 5 | Provider fee와 회계 | 요율표 승인, 첫 5건 대사 | finance | 외부 차단(3) |
| 6 | 건당 한도 | `max-amount-usd`와 4xx 시험 | product | 결정(2), 상한 0건 |
| 7 | 사람별 신원과 MFA | 4-eyes·MFA 통합 테스트 | security, backend | 충족(1) |
| 8 | 프로필 검토 증거 | 검토 항목 문서, 증거 참조 연결 | compliance | 결정(2), 형식 검사만 |
| 9 | 지급 일정 | 정책 문서와 설정 강제 | product, finance | 결정(2), 요청만 |
| 10 | 감사 보관 기간 | 보존 기간 정책, 삭제 방지 시험 | compliance | 결정(2), 미삭제 |
| 11 | Live host 차단 | gate 1, 2, 4, 5 종결 뒤 별도 PR | backend | 결정(2), 차단 유지 |

### gate 1: Live 계정 검증과 Payouts 활성화

- gate: PayPal Live Business 계정 검증과 **Payouts 활성화**
- 인수 기준: PayPal의 해당 Live 앱 Payouts 활성화 서면 회신 사본 1건 첨부
  - 첨부 전 Live host 검증(gate 11) 해제 금지
- 담당: treasury
- 상태: **외부 차단(3)**
  - 증거: PayPal 개발자 문서의 "request Payouts access" 요구(계정 담당자 또는 PayPal 연락)
  - 증거: 이 저장소의 Live 자격 증명 사용 불가, 코드 차단
  - 코드 차단 근거: `PayPalPropertiesTest.liveEndpointRequiresExplicitOptIn`
  - 필요한 입력: Live 계정의 활성화 회신
  - V1: 실제 Sandbox 지급 15/15 성공(EXP-102), Live 미개방

### gate 2: 보내는 국가 적격성

- gate: 운영 법인 국가의 Payouts 발송 가능 국가 여부
- 인수 기준: PayPal 서면 답변에 "Republic of Korea에 등록한 business account의 Live Payouts 시작 가능" 명시
  - 답변 항목: 사용 가능한 funding source와 지급 통화
  - "불가" 답변 시: 운영 법인 국가 변경 또는 Payouts 미사용 결정으로 종결
- 담당: compliance, treasury
- 상태: **외부 차단(3)**
  - 증거(2026-11-26): 지원 국가 표 92행에 South Korea 행 0
  - 증거: South Korea 발송 불가 명시 문장 0건
  - 증거: PayPal 본사 페이지 6개 HTTP 403
  - 증거: South Korea는 수취 통화 환전 제외 목록에만 포함
  - 필요한 입력: PayPal 질의 서면 답변
  - 질의: `A business account registered in the Republic of Korea (South Korea) as the sender: can it initiate PayPal Payouts in Live, and if yes, which funding source and payout currencies are enabled?`
  - V1: 보내는 국가 주장 0건, 지급은 Sandbox, USD, flag-off

### gate 3: 수취 국가와 통화

- gate: 수취 국가, 통화
  - `supported-countries` 기본값 `US`
  - DB: `payout_currency = 'USD'`만 허용(`V1:1162`)
- 인수 기준(국가 추가 시 3개 전부)
  - (a) 지원 국가 표에 해당 국가 행 보유
  - (b) 통화 변환 제외 목록 미포함
  - (c) 그 국가 수취 계정의 실제 Sandbox E2E 3건 `SUCCESS` 기록
- 담당: product, compliance
- 상태: **충족(1), V1 범위 US**
  - `US` 프로필 USD 지급: 실제 Sandbox `CONFIRMED` 9건
  - 미등록 수취인 `UNCLAIMED`: 6건(EXP-102)
  - South Korea KRW 자동 환전 주장: 0건(`currency-conversion` 제외 목록)

### gate 4: Funding 잔액

- gate: USD 잔액의 금액과 수수료 합산 충당
- 인수 기준: treasury 문서에 funding source(선충전 또는 auto-funding) 확정
  - 문서 항목: 최소 유지 잔액, KRW의 USD 환전 주체
  - Sandbox 재현: 잔액 부족 응답이 지급 `FAILED`로 종료
  - Sandbox 재현: 같은 기간의 새 지급 요청 재가능
- 담당: treasury
- 상태: **외부 차단(3)**
  - 증거: 실제 Sandbox의 잔액 초과 지급(59,999 USD)에 HTTP 422
  - 응답 본문 키: `debug_id, information_link, links, message, name`
  - 응답 값: `name=INSUFFICIENT_FUNDS`
  - 측정 조건: 직접 호출 1/1, 돈 이동 0건
  - 앱 분류: POST 4xx를 `DEFINITIVE_NO_SEND`로 분류, `FAILED` 종료
  - 앱 검증 범위: 분류 코드와 4xx 시험 완료, 앱 전체 재현 0건
  - 필요한 입력: treasury의 funding 절차
  - V1: Sandbox 계정 잔액은 PayPal 충전, 앱의 잔액 사전 확인 0건

### gate 5: Provider fee와 회계

- gate: 계약 요율과 `PLATFORM_PAYOUT_FEE` 회계 승인
- 인수 기준: finance의 Live 계약 요율표와 회계 처리 승인
  - 대사: 앱 수수료(provider 응답값)와 요율표 일치, 첫 Live 지급 5건 이상
- 담당: finance
- 상태: **외부 차단(3)**
  - 증거: 공개 문서 "Typically, PayPal applies a variable fee of 2%"
  - 증거: 상한과 비율은 보내는 국가별, 정확한 값은 Merchant Fees 페이지(HTTP 403)
  - Sandbox 관측: 7.44 USD 지급 수수료 0.15 USD(2.02%), 15/15 동일
  - 필요한 입력: Live 계약 요율표, 재무 승인
  - V1: 앱은 provider 응답 수수료를 journal에 기록
  - V1 근거: 성공 지급 줄 4개, 합 10,212원 = 지급 10,000 + 반올림 10 + 수수료 202(EXP-102)

### gate 6: 건당 한도

- gate: 건당 한도
- 인수 기준: Live 개방 전 `max-amount-usd` 설정 추가
  - 통합 테스트: "초과 요청은 4xx, outbox 행 0건"
  - 초안: ADR-0085의 USD 5,000
- 담당: product
- 상태: **결정(2), V1 앱 상한 0건**
  - 이유: V1은 flag-off Sandbox
  - 이유: 지급마다 Seller 요청과 운영자 승인(maker-checker, MFA 세션) 경유
  - 이유: PayPal 건당 한도(등록 60,000 USD, 미등록 20,000 USD)가 최종 상한
  - 대안: 앱 상한 구현, Live 가정값 5,000의 근거 없는 코드 고정
  - 재검토 조건: Live 개방 승인 요청 시점
  - 재검토 조건: Sandbox에서 운영자 승인 단일 지급 USD 5,000 초과 시점
  - 적용: 두 조건 중 먼저 오는 시점

### gate 7: 사람별 신원과 MFA

- gate: 운영자 **사람별 신원과 MFA**
- 인수 기준: 승인자 ≠ 프로필 검증자, money-moving 조치 4-eyes, MFA 세션만 허용
  - 검증: PostgreSQL 통합 테스트(변경 전 실패, 변경 후 통과)
- 담당: security, backend
- 상태: **충족(1)**
  - 근거: [ADR-0092](ADR-0092-payout-operator-person-identity-and-maker-checker.md), [ADR-0094](ADR-0094-payout-mfa-session-and-resolution-controls.md)
  - 등록 전 세션: 20/20에서 0/20
  - MFA 재등록 이전 세션: 20/20에서 0/20
  - 같은 account의 provider 검토 해소: 20/20에서 0/20
  - 재큐와 송금 없음 확정: 같은 4-eyes
  - 변이 12건 실패 확인(EXP-102)
  - 공유 Basic 자격 증명: 기본 비활성
  - IdP, gateway: 결정(2) 미도입
  - 이유: 앱 안의 account, TOTP, DB trigger로 위 측정 충족
  - 이유: IdP는 이 저장소에 0건
  - 대안: 외부 IdP
  - 재검토 조건: 운영자 5명 초과 시점
  - 재검토 조건: 외부 IdP 보유 조직 배포 시점

### gate 8: 프로필 검토 증거

- gate: 프로필 검토 증거
- 인수 기준: compliance의 검토 항목(소유 증빙, 세무 등) 문서 확정
  - `evidenceReference`: 그 문서의 보관 위치 지시
- 담당: compliance
- 상태: **결정(2), V1 형식 검사만**
  - 이유: V1은 실제 merchant 없는 Sandbox
  - 대안: 증거 파일 저장 기능
  - 재검토 조건: production seller의 프로필 검증 1건 요청 시점
  - 재검토 조건: Live 개방 승인 요청 시점
  - 적용: 두 조건 중 먼저 오는 시점

### gate 9: 지급 일정

- gate: 지급 일정
- 인수 기준: 요청 주기, 마감 시각, 보류 기간 정책 문서 확정
  - 강제: 앱 설정
- 담당: product, finance
- 상태: **결정(2), V1 Seller 요청만, 자동 일정 0건**
  - 근거: [ADR-0085](ADR-0085-v1-scope-channel-operator-and-payout-decisions.md)
  - 이유: 자동 지급은 정기 자금 유출 경로 생성
  - 대안: 주 1회 이하 제한 설정
  - 재검토 조건: 같은 Seller의 7일 내 지급 2건 이상 요청 기록의 Sandbox 관측
  - 재검토 조건: Live 개방 승인 시점
  - 적용: 두 조건 중 먼저 오는 시점

### gate 10: 감사 보관 기간

- gate: 감사 보관 기간과 검토 주기
  - 대상: `seller_payout_profile_action`, `settlement_payout_operator_action`
- 인수 기준: compliance의 보존 기간 확정 시 정리 작업 추가
  - 시험: "기간 안의 행은 삭제되지 않는다"
- 담당: compliance
- 상태: **결정(2), V1 삭제 0건**
  - 이유: 두 표 삭제 코드 0건(`git grep "DELETE FROM"` 결과 0건)
  - 이유: V1은 Sandbox로 보존 기간 규제 입력 0건
  - 대안: 보존 기간 후 정리 작업
  - 재검토 조건: 두 표 합계 100만 행 초과
  - 재검토 조건: compliance의 최소·최대 보존 기간 확정 시점
  - 적용: 두 조건 중 먼저 오는 시점

### gate 11: Live host 차단

- gate: Live 자격 증명과 Live host의 Sandbox host 검증 차단(ADR-0057)
- 인수 기준: 해제 변경은 gate 1, 2, 4, 5 종결 후 별도 PR
  - 그 PR: Live 지급 첫 건의 사람 승인 절차 포함
- 담당: backend
- 상태: **결정(2), 현재 차단 유지**
  - 차단 근거: `PayPalPropertiesTest.liveEndpointRequiresExplicitOptIn`
  - 차단 동작: Live host에 `IllegalStateException`
  - 이유: gate 1, 2가 외부 차단으로 해제 입력 0건
  - 대안: 현 설정 해제, 거절
  - 재검토 조건: gate 1과 2의 PayPal 회신 도착 시점

## 검증

- 실행 환경: 개발 머신 1대, 단일 실행
- 새 테스트 `PayoutOperatorSecurityTest` 2건
  - 명령: `:atlas-application:test --tests com.atlas.application.PayoutOperatorSecurityTest`
  - 결과: tests=2 failures=0
- 변이 1: 운영자 chain의 `hasRole(...)`를 `permitAll()`로 변경
  - 결과: `anonymousAndInvalidCredentialsCannotApprovePayoutOrVerifyProfile` 실패
- 변이 2: `PayPalPayoutOperatorController`의 actor를 고정 문자열로 변경
  - 결과: `auditActorComesFromAuthenticatedPrincipalNotFromRequestBody` 실패
- 변이 복원: 2건 rollback
  - `git status`: 새 테스트 파일 외 변경 0건
- 아래 "한계" 항목: 범위 밖 확인 불가

## 검증 상태

- 측정: `PayoutOperatorSecurityTest` 2건 tests=2 failures=0, 변이 2건 각 해당 테스트 실패, 개발 머신 단일 실행
- 계산: gate 11개를 종결 유형(1 검증, 2 결정, 3 외부 차단)으로 분류, gate 1, 2, 4, 5는 외부 입력 0건
- 가정: 건당 한도 / 잔액 사전 확인은 `atlas-payment` grep 0건 기준, 미열람 경로 잔존
- 설계상 제외: 실제 필터 chain 순서(`@Order(1)`)와 다른 chain 상호작용 — Mock MVC 수준 테스트, 형제 chain 테스트가 대체 근거
- 운영 게이트: PayPal 상인 권한 / South Korea 발송 적격은 PayPal 회신 0건, gate 2 외부 차단 유지
- 운영 게이트: 사람별 신원, 운영자 간 maker-checker, MFA는 [ADR-0092](ADR-0092-payout-operator-person-identity-and-maker-checker.md) / ADR-0094 구현 범위

## 한계와 되돌리기

- Live 준비 완료 주장: 0건
  - gate 1, 2, 4, 5: 외부 입력 전 Live 개방 불가(현재 결론)
  - 나머지 gate: 충족(1) 또는 재검토 조건 있는 결정(2)
- 사실 1의 "없음": 이 커밋 코드의 grep과 읽기 결과
  - 미열람 경로: Seller JWT chain 세부, 건당 한도, 잔액 확인
- PayPal 문서 시점: 2026-11-25, 2026-11-26, 변경 여지
  - 페이지 "Last updated" 날짜 병기
- 새 테스트 수준: Mock MVC
  - 설계상 제외: 실제 필터 chain 순서(`@Order(1)`), 다른 chain 상호작용
- 되돌리기: 테스트 파일 삭제, Javadoc 블록 삭제
  - 운영 동작 변경 0건으로 데이터와 설정 되돌리기 0건
  - 지급 기능 rollback: ADR-0057의 flag off

## 참고

- [Set up accounts and environment for payouts](https://developer.paypal.com/payouts/use-payouts/set-up)
- [Fees and transaction limits](https://developer.paypal.com/payouts/fees)
- [Countries and supported features](https://developer.paypal.com/payouts/supported-features)
- [Currency conversion](https://developer.paypal.com/payouts/currency-conversion)
- [Use Payouts API](https://developer.paypal.com/docs/payouts/standard/integrate-api)
- [OWASP Multifactor Authentication Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/Multifactor_Authentication_Cheat_Sheet.html)
  - 권고: 관리자 등 높은 권한 사용자에 MFA 요구, MFA의 서비스화 고려
  - 단서: 위협 모델에 따라 다름
- [NIST SP 800-53 AC-5 Separation of Duties](https://csf.tools/reference/nist-sp-800-53/r5/ac/ac-5/)
  - 내용: 한 사람의 여러 핵심 역할 수행에 신중
  - 확인 범위: NIST 원문이 아니라 제3자 사이트 사본
