# ADR-0026: PayPal Sandbox 결제와 내부 정산 원장 연동

- 상태: ✓ 확정
- 날짜: 2026-11-09
- 결정 ID: [D-081](../../00-governance/decision-log.md), [D-085](../../00-governance/decision-log.md), [D-086](../../00-governance/decision-log.md), [D-170](../../00-governance/decision-log.md)
- 관련 요구사항: [FR-017/BR-017/INV-014](../../01-requirements/requirements-index.md), [Q-006](../../01-requirements/requirements-index.md#assumptions-and-open-questions)
- 통화 경계: [ADR-0030](ADR-0030-paypal-currency-boundary.md)
- 관련 Issue: [Issue #191](https://github.com/Neo1228/ATLAS/issues/191)
- 선행 결정: [ADR-0011 원장](ADR-0011-gross-capture-settlement-ledger.md), [ADR-0013 환불](ADR-0013-pre-shipment-refund-recording.md), [ADR-0015 초기 payment progression (대체된 결정)](ADR-0015-initial-payment-progression.md)

## 배경

- PayPal AI Hackathon 결제 흐름: PayPal Orders API Sandbox 사용
- 핵심 설계 문제: provider operation, order 상태, inventory, 내부 ledger 간 일관성

## 결정

- PayPal Orders API Sandbox: 결제 provider 연결
- 구매자 승인 후 authorization, capture, void, capture refund 지원 대상
- Order, Settlement 원장: KRW 유지
- PayPal 요청: [ADR-0030](ADR-0030-paypal-currency-boundary.md)의 PaymentAttempt 고정 FX 스냅샷 USD 금액·통화 사용
- Client 입력 금액: 결제 근거 제외
- Provider order/authorization/capture/refund ID와 operation 결과 저장
- HTTP provider 호출: 업무 DB transaction 밖 실행
- `PayPal-Request-Id`: endpoint 공식 지원 확인 시에만 사용
- 미지원/불명확 operation: 내부 operation ID와 PayPal resource 상태 조회로 복구
- 무조건 재시도 금지
- Webhook: PayPal 서명 확인 후 event ID 중복 제거
- Provider 결과 확인 뒤 checkout, coupon, inventory, 원장 변경 적용
- 모듈 책임
  - `Atlas-payment`: PayPal API, provider operation, PaymentAttempt 상태
  - `Atlas-order`: 구매자 승인/결제 상태와 환불 정책
  - `Atlas-settlement`: 확인된 capture/refund의 내부 원장 기록
  - `Atlas-application`: HTTP 경로, 설정, Flyway migration
- PayPal credentials 부재 시 payment request `PROVIDER_UNAVAILABLE` 실패
- 비결제 기능: 계속 사용 유지
- Settlement ledger: PayPal 확인 capture/refund만 기록
- Ledger entry: provider-confirmed event 대응 내부 회계 기록
- `PAYPAL_CLIENT_ID`, `PAYPAL_CLIENT_SECRET`, `PAYPAL_WEBHOOK_ID`, `BOK_ECOS_API_KEY`: 비밀 저장소·환경 변수 전달 전용
- Sandbox URL: `PAYPAL_BASE_URL` 구성
- GitHub Actions Secret 로컬 자동 전달 미지원

## 근거와 대안

- Runtime payment request: PayPal Sandbox provider 사용
- HTTP stub: 반복 가능한 contract test 전용
- PayPal call을 Order transaction 안에서 실행 시 위험
  - network delay로 DB lock 증가
  - provider 성공 후 local rollback 시 provider/DB 상태 불일치
- Provider call: transaction 밖 수행, 결과 reconciliation
- Capture/refund 제출 직후 ledger posting 금지
- Provider `PENDING`/unknown: 확인 전 hold 유지, 중복 posting 방지
- Spring `RestClient`, Spring Security OAuth2 Client: PayPal HTTP와 client-credentials token 수명주기 담당
- SDK 자체 구현, token cache 수작업 배제
- Provider interface: 결제 경계 1곳에만 유지

## 흐름과 복구

```mermaid
sequenceDiagram
    participant B as Buyer
    participant A as ATLAS API
    participant P as PayPal Sandbox
    participant L as Internal Ledger
    B->>A: 결제 시작
    A->>P: AUTHORIZE order 생성 (stable operation ID)
    P-->>A: order ID + approval URL
    A-->>B: approval URL
    B->>P: 구매자 승인
    P-->>A: return/webhook
    A->>P: 승인 확인 및 authorization/capture
    P-->>A: 확정 상태 + resource ID
    A->>L: 확인된 capture/refund posting
    P-->>A: 중복/지연 event 또는 timeout 결과
    A->>P: 서명 확인·resource 상태 조회
```

- Timeout/연결 끊김: 성공·실패 단정 없이 `UNKNOWN` 상태 보존
- 재조정: PayPal resource 상태 조회 후 같은 내부 operation 결과 적용
- 새 operation key 무조건 재결제 금지
- Webhook signature verification: PayPal API 호출
- Event 처리와 업무 상태 전이: idempotent

## 검증

- HTTP stub contract test 범위
  - approval, authorization/capture/void/refund
  - 중복 request/event, invalid signature
  - timeout, unknown-result recovery
  - 중복 ledger posting 방지
- Sandbox smoke test: GitHub Actions Secrets 또는 환경 변수로 credential 전달
- `.env`와 `.env.local`: ignore 대상, commit/log 금지
- Webhook signature verification: PayPal developer account 등록 Sandbox `PAYPAL_WEBHOOK_ID` 필수
- Protected API: JWT와 principal/resource ownership 검증
- `buyerRef`, `checkoutId`: 식별자, 권한 증거 미해당 ([ADR-0027](ADR-0027-account-jwt-authentication.md))

> [!NOTE]
> Webhook signature는 provider payload 진위만 확인, local payment와 ledger entry 대응 여부는 별도 확인 대상

| Webhook 조건 | 처리 | 결과 |
|---|---|---|
| Provider resource와 local operation 미연결 | 검증 event의 최소 정규화 필드 retry queue 저장, 제한 backoff 재시도 | 저장 성공 `204`, 저장 실패 `5xx` |
| 연결 resource의 amount, currency, status, order, capture ID 불일치 | Order·ledger 미변경, event `FAILED` 기록, 재시도 중단 | `204` |
| 이미 처리된 event ID | Unique event ID와 row lock으로 중복 effect 방지 | 중복 판정 |

- correlation 미확립 검증 webhook event: 최소 정규화 필드만 queue 저장, 유한 횟수 재시도 ([ADR-0032](ADR-0032-paypal-webhook-retry-queue.md), [#277](https://github.com/Neo1228/ATLAS/issues/277))
- raw payload, signature 미저장
- 영구 amount, currency, order, capture 불일치와 서명 실패: 재시도 배제
- `PAYPAL_BASE_URL`: 공식 Sandbox hostname, loopback test host만 허용
- 다른 host: SSRF와 provider 설정 오류 방지로 거절

## D-085 — Balance report matching

- Balance Reconciliation report 선택
- 공식 안내: merchant portal과 SFTP CSV, `RH`/`RD`/`RF` row type
  - column-header 기반 parsing, single/multi-file footer
  - transaction, fee, withdrawal 활동 포함
- 구현: 수동 단일 CSV 업로드 단독 경로
- 제한: 10 MiB, 10,000 detail 행
- 행 결과 보존: Record/Related/Original ID, type/subtype
- 금액 보존: currency, gross, 제공 fee/net amount, Transfer ID
- 미지원: 자동 SFTP 수집, multi-file merge, 원본 보존
- PayPal 정의: `Record ID` transaction unique ID, `Related Record ID` prior transaction reference
- Orders API capture ID 직접 mapping 미보장
- Mapping 독립 검증 전 `Sale`, `Refund`: `UNMATCHED`와 `PROVIDER_ID_MAPPING_UNVERIFIED` 응답
- internal attempt/refund ID, journal amount 미노출
- `MATCHED`: mapping 검증 뒤 별도 결정으로만 허용
- 처리 가능 `DUPLICATE`, `MISMATCH`: Balance report 내 동일 Record ID 반복 또는 행 사실 충돌
- Gross, 제공 fee/net 금액 차이: 행 사실 충돌 분류
- Payment, Settlement module 조회, `REPEATABLE_READ` cross-module snapshot 미사용
- Report 통한 payment, FX, order mutation 금지
- Report 통한 inventory, settlement mutation 금지
- `Transfer ID`: merchant bank statement transfer identifier, bank statement line correlation 후보
- PayPal report만으로 은행 실제 입금 수령 미증명, `NOT_VERIFIED_FROM_PAYPAL_REPORT_ALONE` 표시
- PayPal Disbursement Reconciliation Report: embedded integration 범위
- Transaction Detail Report 접근·목적: 별도 문서 기준
- 내부 KRW journal: provider/bank receipt evidence 미해당

## D-086 — Read-only operator access

- Account-sensitive report 결과 경로: `ATLAS_SETTLEMENT_REPORT_OPERATOR_ENABLED=true` 시만 등록
- 전용 stateless HTTP Basic user, 32자 이상 비밀번호, 기존 PBKDF2 encoder
- 일반 Buyer/Seller JWT role 접근 불가
- 활성화 환경 필수 배포 경계: external TLS termination, secret vault, rotation, `Authorization` header log redaction
- 기본 비활성화: operator credential bean, report route 미등록

## D-087 — Exact provider-ID reconciliation

- Sale row match 조건
  - Balance report `Record ID` = persisted PayPal capture ID (`provider_capture_id`)
  - payment attempt `CAPTURED`
  - report currency/gross = stored provider currency/amount
- Refund row match 조건
  - `Record ID` = persisted PayPal refund ID (`provider_refund_id`)
  - refund `COMPLETED`
  - `Related Record ID` = refund operation capture ID와 confirmed persisted capture ID
  - currency/negative gross = stored provider refund facts
- Top-level Order ID, fuzzy matching, amount-only matching, missing parent links: match 불가
- Payment-owned query 조회 필드
  - provider record ID, capture ID
  - amount, currency, confirmation boolean
- 단일 read-only query
- FX snapshot, settlement journal, ledger state 미조회
- payment, inventory, order state mutation 불가
- settlement, ledger, payout state mutation 불가
- internal attempt/refund identifier: operator 응답 미포함
- 공식 출처: field/ID 정의, universal Balance `Record ID` crosswalk 미보장
- `MATCHED`: exact row-level equality + fact validation, 모든 merchant report mapping 주장 아님
- Merchant-specific entitlement/version, real report verification: Live gate LG-1 in [ADR-0095](ADR-0095-balance-report-id-crosswalk-evidence-and-live-gate.md)
- ID rule: real Sandbox transaction records 교차 확인 ([EXP-103](../../03-experiments/EXP-103-balance-report-id-crosswalk-real-sandbox.md))
- `Transfer ID`, report row: bank receipt 미증명, payout은 운영 게이트 — Live merchant 자격과 LG-1 승인 필요 조건

## 참고 자료

- [PayPal Balance Reconciliation report](https://developer.paypal.com/reports/balance), [공개 CSV sample](https://www.paypalobjects.com/ppdevdocs/Sample-Balance%20Report-CCOP.csv)
  - `Record ID`, `Related Record ID`, `Transfer ID`
  - major-currency amount, negative refund, file/footer contract
  - 실제 merchant 설정에 따라 sample/report 차이 가능 ([REF-123/124](../../00-governance/reference-register.md))
- [Orders v2 capture example](https://developer.paypal.com/api/orders-v2/track-orders/use/), [Payments v2 refund details](https://developer.paypal.com/api/payments/v2/refunds-get)
  - order ID와 capture ID 구분
  - `refund_id`: PayPal-generated refund identifier
  - 두 API ID와 Balance report `Record ID` universal crosswalk: 공식 자료 확인 0건 ([REF-125/126](../../00-governance/reference-register.md))
- [PayPal Transaction Detail Report](https://developer.paypal.com/reports/transaction-detail/), [Disbursement Reconciliation Report](https://developer.paypal.com/platforms/reports/partner-merchant-reconciliation/disbursement-reconciliation-report/)
  - report access와 embedded-integration scope 비교
- [PayPal OAuth 2.0](https://developer.paypal.com/api/rest/authentication/)
- [PayPal authorization status](https://developer.paypal.com/api/orders/v2/definitions/authorization_status)
- [PayPal REST API idempotency](https://developer.paypal.com/api/rest/reference/idempotency/)
- [PayPal webhook signature verification](https://developer.paypal.com/api/rest/webhooks/rest)
- [PayPal Multiparty seller onboarding](https://developer.paypal.com/docs/multiparty/get-started)
- [PayPal Payouts account setup](https://developer.paypal.com/payouts/use-payouts/set-up)
- [PayPal Transaction Detail Report](https://developer.paypal.com/reports/transaction-detail/)
- [PayPal Disbursement Reconciliation Report](https://developer.paypal.com/platforms/reports/partner-merchant-reconciliation/disbursement-reconciliation-report/)
- [Spring Security OAuth2 Client](https://docs.spring.io/spring-security/reference/servlet/oauth2/client/core.html)

## Issue #277: transient webhook

- 서명 검증 PayPal webhook의 일시 상관관계 실패 시
  - 정규화 최소 재시도 레코드 영속화 후 성공 응답
- 원본 payload, signature 미저장
- 영구 amount, currency, status 불일치: terminal 처리 대상, queue 제외
- provider identifier 불일치: 동일 적용
- 재시도·lease 상태 머신: [ADR-0032](ADR-0032-paypal-webhook-retry-queue.md) 기록
- Issue [#277](https://github.com/Neo1228/ATLAS/issues/277)

## 근거 보강

- 주장: PayPal Orders API Sandbox 채널에서 provider 호출을 업무 트랜잭션 밖에서 실행하고, 확인된 capture/refund만 원장 기록
- 측정 환경: HTTP stub contract test와 Sandbox smoke test, 처리량 / 지연은 설계상 제외 — smoke는 기능 확인 범위
- 가정/가설: Balance report CSV 업로드 상한 10 MiB / 10,000 detail 행은 실제 merchant 보고서 크기 분포 근거 없는 운영 guardrail, operator 비밀번호 32자 이상도 정책값
- 공식/재계산: 공식 미해당, 10 MiB / 10,000행의 도달 시간이나 행당 바이트는 본문에 수치 부재로 계산 불가
- 신뢰도: 설계 결정(가정 기반), Live merchant 보고서 dry-run(LG-1) 전, provider 지연 / webhook 처리량 주장 미해당
- 링크: [capacity-claim-register.md](../capacity-claim-register.md)(RPS 주장 미등록), [ADR-0095](ADR-0095-balance-report-id-crosswalk-evidence-and-live-gate.md), [ADR-0032](ADR-0032-paypal-webhook-retry-queue.md)

## 검증 상태

- 측정: HTTP stub contract test(approval, authorization, capture, void, refund, 중복, 서명, timeout), Sandbox smoke test — 기능 항목 통과만, 성능 수치 0건
- 가정: Balance report 10 MiB / 10,000행과 operator 비밀번호 32자는 merchant 분포 근거 없는 guardrail
- 설계상 제외: 처리량 / 지연은 기능 검증 범위 밖, 성능 수치 주장 미등록
- 운영 게이트: Live merchant 보고서 / payout은 자격과 LG-1 승인 전 차단
