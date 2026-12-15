# ADR-0057: 금융 provider 작업 outbox와 정산 대조

- 상태: Accepted — Sandbox-only 구현. Live 송금은 별도 출시 gate
- 날짜: 2026-11-22
- 관련 결정: [ADR-0026](ADR-0026-paypal-sandbox-payments.md), [ADR-0029](ADR-0029-order-payment-recovery-contract.md), [ADR-0030](ADR-0030-paypal-currency-boundary.md)
- 관련 결정: [ADR-0052](ADR-0052-settlement-fee-reserve-payout.md), [ADR-0053](ADR-0053-shared-infra-adoption-gates.md)
- 추적: [D-123](../../00-governance/decision-log.md#d-123), [Issue #456](https://github.com/Neo1228/ATLAS/issues/456)

## 문제와 RDD 기준선

- buyer capture/refund: provider resource ID, idempotency key 기반 재조정
- 추가 기반: `UNKNOWN`, durable recovery job
- Seller payout: 내부 상태 전이만, 외부 송금 요청 ID/provider status/recipient snapshot 부재

- `SettlementPayoutService.fail()`: `SENT`→`FAILED` 전이 허용
- `pendingAmount()`: `FAILED` 예약액 제외
- 위험 경로: 외부 송금 후 응답 모호 시 실패 처리 → 같은 payable 새 지급 재예약 여지

새 PostgreSQL 통합 회귀 테스트 `sentPayoutCannotBeFailedWithoutProviderEvidence` 선추가

- 변경 전 실제 PostgreSQL: 기대 conflict 미발생으로 실패
- `SENT → FAILED` 차단 후 13개 PostgreSQL integration tests 통과
- 포함 범위: payout reservation, same-period replay, 기존 pre-send 실패 재시도

실제 중복 송금 발생 주장이 아니라 상태 기계 허용 잠재 위험의 재현

## 결정

### 1. 범위와 domain ownership

- `atlas-payment`: buyer capture/refund와 PayPal provider contract 소유
- 기존 `payment_attempt`, `payment_refund_operation`, `payment_recovery_job`: durable provider evidence, unknown recovery 기제공 → 전면 rewrite 미실시
- `atlas-settlement`: Seller payable, payout reservation, fee/reserve policy, payout FX rounding, immutable ledger journal 소유
- `PayoutFx` contract: KRW payable→USD minor unit 계산과 1% rounding 상한을 settlement가 소유하고, application은 provider quote를 `PayoutFx.Quote`로 전달
- `SellerPayoutProfile` model: profile submit/confirm/verify/active 전이 결정을 settlement가 소유
- 기존 `SellerPayoutProfilePolicy` 판정은 model method로 통합
- `PayoutDispatchAgePolicy`: batch waiting, unknown handoff, hold-before-handoff 나이 한도를 settlement가 소유
- `PayoutDispatchOutcome`: provider 결과의 dispatch·payout 상태 전이와 settlement 반영을 settlement가 소유
- `PayoutManualOperator`: PayPal 미호출 수동 승인, 송금 표시, 확인, provider review 해소를 settlement가 소유
- application manual adapter: HTTP DTO 변환만 담당
- application 책임: account 확인, idempotency 검증, persistence orchestration
- `atlas-application`: 두 domain 사이 operator/API orchestration, payout dispatch outbox, scheduler 소유
- `atlas-application` 추가 소유: provider reconciliation, metrics
- Migration: 계속 `atlas-application` 관리
- 외부 PayPal call: DB transaction 밖 실행
- Payout 승인 상태와 outbox intent: 같은 PostgreSQL transaction commit
- Provider 결과: application orchestration 경유 settlement 조건부 상태 전이 반영
- Capture/refund/payout: 같은 provider-operation 원칙 준수
  - 불변 원칙: immutable identity, explicit UNKNOWN
  - 재시도/원장 원칙: bounded retry, verified-result-only ledger effect
  - 저장소/queue 통합: 측정된 중복 비용 또는 운영 실패 시에만 후속 decision 검토

#### Refund와 payout의 교차

- `OrderRefundService`: PayPal refund 전 seller/refund/amount별 settlement hold를 같은 DB transaction 기록
- `PENDING`/`UNKNOWN` refund: hold 유지
- 최종 provider 성공: hold를 refund journal로 원자 전환
- provider 미환불 확정: hold 해제
- 새 payout 가능액: `max(0, SELLER_PAYABLE − pending payout reservations − full pending refund commitments)`
- 실제 refund journal: `SELLER_RESERVE` 우선 소비, 부족분만 `SELLER_PAYABLE` 차감
- Hold 효과: 경제적 보수성, dispatch 이전 payout의 같은 돈 재예약 차단
- V1: 미확정 환불 전액을 신규 payout 가능액에서 차감
- V1 효과: 최종 refund journal의 `SELLER_RESERVE` 우선 소비로 Seller liquidity 일시 보수 제한, duplicate payout 차단
- 상이 순서 환불의 reserve/payable 몫 재배정: 별도 commitment ledger 필요, 후속 증거 전 미도입
- Refund와 payout dispatch: 같은 Seller advisory transaction lock 사용
- Refund 선commit: `REQUESTED`/`APPROVED` payout `CANCELLED`, provider call 미시작
- Worker: provider POST 전 `APPROVED` 또는 operator 재queue `UNKNOWN`/`NEEDS_REVIEW`를 `DISPATCHING` 조건부 전이, 같은 lock 사용
- `DISPATCHING` 이후: network send 시작 가능성으로 payout 취소 배제
- Buyer refund: 중단 없이 유지
- Provider outcome/negative seller payable: 별도 risk signal과 reconciliation 대상 유지
- 외부 transfer 가능 critical section: DB transaction 포장 배제
- 신규 refund hold 최초 생성: 미전송 payout preempt
- 동일 refundId/facts hold replay: 이후 생성 net-available payout 취소 배제
- `recordRefund`: 기존 `RESERVED`/`POSTED` hold만 journal 전환, hold 없는 posting은 conflict 거부

### 1.1 Provider 결과 판정 경계

- `PayoutProviderResult`: PayPal batch/item 응답을 settlement 중립 값으로 변환
- `PayoutDispatchResultService`: batch ID, sender ID, item 수, 환전, 금액, 수수료, 상태 분기 판정
- application worker: provider 호출, raw 응답 변환, scheduler, metric만 유지
- 전이 부수효과: `PayoutDispatchOutcome`과 `PayoutFx` 계약으로만 반영
- 변경 이유: provider 결과 분기가 application에 남아 있으면 scheduler 변경이 settlement 규칙을 변경
- 검증: `PayoutDispatchResultServiceImplTest`, `PayoutDispatchSchedulerTest`

### 2. Durable dispatch와 idempotency

- 기존 Seller payout request: 금액 caller 미지정, 현재 payable만 산출, seller-period/idempotency 제약 예약
- Operator 승인 transaction: payout `APPROVED` 전이 + payout별 `payout_dispatch_outbox` intent 동시 기록
- Worker claim 시점: commit 이후만
- Outbox 저장 항목: payout ID
- Outbox 식별자: deterministic `sender_batch_id`, `sender_item_id`
- Outbox payload: request payload hash
- Outbox 추가 항목: provider batch/item ID, status
- Outbox 운영 항목: due/lease, attempt count, safe error code
- `sender_batch_id`: payout UUID 생성, retry마다 동일
- `request_payload_sha256`: immutable financial/provider facts + 목적 분리 recipient HMAC fingerprint 포함
- 제외 항목: plaintext email, 사전 대입 가능 unkeyed email hash
- AES-GCM ciphertext: 별도 저장
- Worker: bounded batch, PostgreSQL `FOR UPDATE SKIP LOCKED` lease, exponential backoff 사용
- Worker 추가: max attempts/age, `NEEDS_REVIEW`
- Provider call: retry, worker restart 뒤에도 같은 batch identity만 반복
- PayPal: `sender_batch_id`를 30일 중복 방지 identity 취급, HTTP 5xx 후 동일 ID retry 허용
- 30일 경과 후 outcome 모호: 새 ID blind retry 배제, `NEEDS_REVIEW` 승격
- 첫 구현: PostgreSQL outbox만
- Redis/Kafka/SQS: payout volume/backlog age, DB contention 측정 전 미추가
- Broker 도입: outbox 합의 backlog-age 예산 지속 초과 + DB queue 병목 실험 확인 후 별도 ADR 판단

### 3. 상태와 provider truth

- `settlement_payout`: Seller payable 경제적 상태 소유
- Outbox: 외부 실행/reconcile 작업 상태 소유

```text
REQUESTED → APPROVED → DISPATCHING → SENT → CONFIRMED
  ↘ CANCELLED (refund/operator preemption before dispatch)
  ↘ FAILED (definitive no-send before external attempt)
UNKNOWN → DISPATCHING (same-ID retry; max age/attempt stays reserved)
NEEDS_REVIEW → DISPATCHING (operator requeue only; same immutable batch/item IDs)
DISPATCHING → UNKNOWN (response lost; keep reserve/retry same ID)
SENT → UNCLAIMED → CONFIRMED
DISPATCHING/SENT/UNKNOWN/UNCLAIMED → NEEDS_REVIEW
DISPATCHING/SENT/UNKNOWN/UNCLAIMED/NEEDS_REVIEW → FAILED only after provider or audited manual no-transfer evidence
```

- `SENT`: PayPal batch 접수 의미, recipient 수령 완료 아님
- Batch `PENDING`/`PROCESSING`과 item `UNCLAIMED`: payable reservation 유지
- Batch `SUCCESS`만으로 journal 미생성
- 확정 조건: Payout item API `transaction_status=SUCCESS`와 amount/currency/fee snapshot 대조 통과
- 확정 동작: `CONFIRMED` 전이, payout journal을 한 transaction 1회 기록
- Webhook event `PAYMENT.PAYOUTS-ITEM.SUCCEEDED`: event payload만으로 확정 배제
- `currency_conversion` 응답 존재: USD→USD, 송금액 동일 양쪽 금액, 환율 1 모두 확인
- 비-USD 수령/부분 변환 정보/값 불일치: 자동 원장 반영 없이 `NEEDS_REVIEW`
- `UNKNOWN`: POST 응답 timeout/reset 이후 provider outcome 미지 상태
- `UNKNOWN` 제한: `FAILED` 전환, 새 sender ID 재전송 배제
- `UNKNOWN` 복구: 동일 batch ID 재조회·retry, limit/age 초과 시 `NEEDS_REVIEW`, 금액 예약 유지
- Item `BLOCKED`/`RETURNED`/`REFUNDED`/모순 amount/currency: 자동 release·retry 배제, `NEEDS_REVIEW`와 별도 reversal 정책 이관
- 일반 operator fail: REQUESTED/APPROVED만 허용
- Dispatch 후 manual no-transfer: evidence reference와 감사 기록 요구
- `FAILED`/`DENIED` item: provider item ID + 명시적 USD fee 0 조건만 자동 실패 확정
- Fee 누락/비0: `NEEDS_REVIEW` 유지
- V1 fee-only failure journal 미지원: manual no-transfer resolution에도 zero-fee evidence 필수
- V1: payout webhook 미소비, bounded polling과 batch/item GET이 authoritative evidence
- 향후 webhook: idempotent inbox 저장, polling 기상 signal만 사용, payload만으로 journal 확정 배제
- Outbox `NEEDS_REVIEW`: operator audit/idempotency 아래 `PENDING` 또는 `WAITING_PROVIDER` 재queue
  - `PENDING`: batch ID 미확정
  - `WAITING_PROVIDER`: batch ID 확정
- Batch ID 존재: GET만 재실행
- Batch ID 부재: 29일 duplicate window 내 같은 ID만 사용
- Payout state: authoritative provider result 도착까지 예약 유지

### 4. Recipient와 통화·회계 정책

- Public payout request body: 임의 receiver 수신 배제
- Payout recipient: seller-owned, verified payout profile만 결정
- 승인 시: profile version과 recipient snapshot 고정
- Raw email/recipient: response, log, metric tag 미노출
- V1 PayPal provider amount: USD
- Recipient profile: USD 수령 동의 + provider 지원 country/currency eligibility 보유
- PayPal Payouts: separate API permission 요구
- 공식 currency conversion 문서: South Korea 자동 환전 제외 지역 명시
- 주장 배제: KRW 자동 환전, 전 지역 지원 주장
- 미지원/미확정 profile: 자동 dispatch 아닌 manual review 유지
- 승인 시: payout-time KRW/USD FX snapshot 고정
- `providerAmountUsdMinor = ceil(reservedPayableWon × 100 / fxRateKrwPerUsd)`: cent 단위 올림, Seller KRW payable 대비 provider 송금 가치 미달 배제
- `providerDebitBookWon = ceil(providerAmountUsdMinor × fxRateKrwPerUsd / 100)`: reserved payable 차이는 `PLATFORM_PAYOUT_FX_ROUNDING` expense 기록
- 자동 송금: FX rounding expense payable 1% 이하만 허용
- 초과 시: 작은 잔액 1-cent 최소 단위 비용 과도 전가 방지 manual review
- Provider 실제 보고 payout fee: V1 Seller payable 미차감, `PLATFORM_PAYOUT_FEE` expense 기록
- USD fee·payout KRW book value: 고정 FX snapshot 계산
- Journal 균형: `SELLER_PAYABLE` debit + payout fee/rounding expense debit = `PSP_CLEARING` credit
- Provider 상이 funding currency/fee semantics 또는 합계 불일치: `NEEDS_REVIEW`
- 차이 은폐·임의 zero 처리: 배제
- PayPal Payouts country eligibility: provider contract + Sandbox 실측 확인
- Sender-account permission: provider contract + Sandbox 실측 확인
- Recipient currency conversion: provider contract + Sandbox 실측 확인
- Country/profile support: versioned config/DB policy 유지
- Live-money readiness와 Sandbox feature readiness: 혼동 배제

### 5. Security와 rollout

- `ATLAS_PAYPAL_PAYOUTS_ENABLED`와 worker flag 기본값: `false`
- Payouts OAuth scope `https://uri.paypal.com/services/payments/payouts`: buyer checkout OAuth registration과 분리
- **갱신(2026-11-26, [EXP-102](../../03-experiments/EXP-102-payout-sandbox-e2e-and-q013-closure.md)):** registration 분리, scope 미요청
- 실제 Sandbox: 이 scope(`/services/payments/payouts` 문자열) 요청 시 토큰 scope `openid`만 발급
- 실제 Sandbox 지급 생성: 403 `NOT_AUTHORIZED`
- 재실행 조건: 2026-11-26 n=1, `/services/` 없는 문자열은 payouts scope 유지
- 기존 PayPal endpoint validation: Sandbox/local test host만 허용, Live host/credential 사용 금지
- Automatic approval 고정 항목: Seller 연결 active verified account email
- Automatic approval 추가 고정: operator-reviewed country, USD 수령 동의
- Automatic approval 저장: outbox intent와 `APPROVED` 원자 저장
- 미지원/증거 부족 profile: 자동 송금 제외
- Payouts 활성 manual fallback: 별도 operator 경로, provider outbox 부재
- Manual resolution: 제한 audit reason/evidence reference + idempotency key 요구
- Manual resolution 제한: provider-managed payout evidence gate 우회 배제
- Recipient ciphertext: AES-GCM v2, envelope key ID, AAD version/key ID 결합
- Keyring 구성: active + prior decryption key
- Rotation: overlap 배포
- 기존 v1 ciphertext 잔존: 이전 키 `legacy-v1` 유지, 전 row retired 전 decryption key 제거 금지
- Recipient 주소: 암호화, 검증된 계정 identity만 관리
- Provider credential·recipient PII: outbox log, HTTP DTO, CI output 미기록
- 추가 제외: Micrometer tag 미포함
- 관측 지표: outbox ready/submitted/unknown/needs-review 수, oldest age, attempt 수
  - 추가 지표: provider latency/status, 최종 payout journal 수, refund/negative-payable exposure
- Tag: operation/status만, sellerId/email/payoutId/providerBatchId 금지
- Feature flag off: payout provider call·worker dispatch 0건
- Rollback: flag off, persisted outbox/provider IDs/journals 보존, payout state·원장 행 삭제 배제

## 대안과 trade-off

| 대안 | 결정 |
|---|---|
| 기존 수동 `SENT`/`CONFIRMED` 표시 유지 | evidence·idempotency 부재, ambiguous send 뒤 재예약 위험 → 기각 |
| Seller API controller의 PayPal POST 동기 실행 | DB commit/HTTP timeout 경계와 재기동 복구 보장 불가 → 기각 |
| Recovery queue 즉시 통합 | payment recovery/module ownership 변경 비용 과다, 증거 확보까지 기각 |
| Kafka/Redis/SQS 선추가 | 처리량/backlog 기준 부재, atomicity 난이도 상승 → 후순위 |
| PayPal local currency conversion 가정 | South Korea exclusion과 recipient country/currency 부재 무시 → 기각 |

## 결과, 한계, 되돌리기

- `SENT → FAILED` generic operator 전이: 금지
- `FAILED`/reservation release 조건: provider definitive item 실패
- 대안 조건: no-transfer manual evidence의 outbox·operator audit 기록
- Refund intent: payout availability 보수 반영
- Refund 선commit: unsent payout `CANCELLED`
- Dispatch fence 선commit: payout reservation 유지
- 동시 관찰: refund 생성 negative payable/credit exposure 별도
- Provider item `SUCCESS` 반영 조건: item ID, sender ID, USD amount/currency
- 추가 조건: fee 검증 통과 후 payout journal 1건
- Journal 균형: Seller principal, cent-rounding expense, provider fee 합계와 `PSP_CLEARING` credit 일치
- Unsupported recipient/country: PayPal 자동 전송 미생성
- 별도 operator manual route: provider outbox 부재
- Manual resolution: bounded evidence reference, operator identity, idempotency key 기록
- Manual resolution 제한: provider-managed payout evidence gate 우회 배제
- Outbox: 승인 후 worker 장애/응답 유실에도 동일 payout identity 보존
- Operational cost: PostgreSQL queue, metrics, migration 발생으로 backlog·oldest age 관측
- Kafka/Redis: 병목 실험 전 미도입
- Seller payout profile country/PayPal eligibility와 USD 수령 지원 부재 계정: 자동 송금 대상 제외
- South Korea seller payout: provider currency support 확인 전 manual path 유지
- Payment provider Sandbox access: Payouts permission 부재 가능성
- Permission absent: integration/MockWebServer/PostgreSQL tests 통과
- 운영 게이트: Sandbox end-to-end transfer(Payouts permission 승인 뒤 수용 기준)
- Live money movement: 본 ADR 범위 밖
- Rollback: feature flag off + worker 중지
- 기provider 제출 batch: 삭제/재송금 배제, 동일 sender_batch_id 대조
- Recipient key rotation: 이전 key를 decryption keyring 유지, pending/review row ciphertext 선확인

## 검증 기준

- 일반 `fail()`: `SENT/UNKNOWN/UNCLAIMED` conflict 반환
- `REQUESTED/APPROVED` pre-send failure와 명시적 provider/manual no-transfer evidence: 별도 경로 검증
- Refund reservation과 payout dispatch 동시 경쟁: 단일 Seller lock 직렬화
- Refund 선행: 미전송 payout 취소, POST 0건
- Dispatch 선행: payout hold 유지와 pending refund commitment 관측 확인
- Provider response loss/same-ID retry/duplicate error/HATEOAS: 새 batch 중복 생성 부재
- Item status lag/worker crash/lease expiry/max-age review: unknown reservation 조기 해제 부재
- Batch `SUCCESS`만으로 미정산
- 일치 item success: FX rounding, provider fee expense 포함 balanced journal 1건만 생성
- Provider fee/no-transfer 증거 불충분: manual review 유지
- Capture/refund recovery suite: FX/idempotency/webhook/ownership regression 부재
- V1 payout polling: bounded 유지, webhook delivery 불요
- Testcontainers/PostgreSQL, MockWebServer, Sandbox opt-in 결과: 별도 기록
- production SLO 측정 주장: 부재

## 참고

- [Issue #456](https://github.com/Neo1228/ATLAS/issues/456)
- [PayPal create batch](https://developer.paypal.com/api/payments.payouts-batch/v1/payouts-post): sender batch duplicate window and same-ID 5xx retry
- [PayPal apps, scopes, and credentials](https://developer.paypal.com/apps-scopes-and-credentials): Payouts 권한에 사용하는 OAuth scope
- [PayPal Payouts workflow](https://developer.paypal.com/docs/payouts/standard/integrate-api): asynchronous batch/item statuses, polling/webhooks
- [PayPal Payouts webhook events](https://developer.paypal.com/payouts/webhooks): batch events omit item-level data
- [PayPal country/currency restrictions](https://developer.paypal.com/docs/payouts/standard/reference/currency-conversion/): South Korea conversion exclusion

## 검증 상태

- `측정`: Testcontainers / PostgreSQL, MockWebServer, Sandbox opt-in 결과
- `계산`: provider resource ID와 idempotency key 기반 재조정
- `설계상 제외`: Live 송금은 별도 출시 gate, 본 ADR 범위 밖
- `운영 게이트`: Sandbox end-to-end transfer(Payouts permission 승인 뒤 수용), production SLO
