# 도메인 난제와 ATLAS 해법

> [!NOTE]
> 이 문서는 결제·정산·재고·광고 도메인에서 기업이 실제로 겪는 어려운 문제를 공식 문서와 코드·시험·실험 근거로 대조한 기록이다. 외부 사례의 규모와 구조를 그대로 적용하지 않았으며, ATLAS가 아직 해결하지 못한 경계도 함께 적는다.

## 1. 실제 돈의 불변식: append-only 원장과 coherence 점검

### 외부 사례: 불변 원장과 coherence

- **Stripe Ledger**: 실제 자금 이동을 불변 event와 double-entry ledger로 기록하고, 차변·대변 균형으로 누락·중복을 검증하며, 외부 보고와 대조한다.[^stripe-ledger]
- **Monzo**: 결제 lifecycle에서 잘못된 상태를 잡는 coherence check를 SQL과 event-driven service로 구현하고, reconciliation으로 외부 사실과 내부 상태를 대조한다. coherence check만으로는 부족해 monitoring·alerting과 함께 쓴다고 설명한다.[^monzo-payments]

이 문제가 일반 CRUD와 다른 지점은 세 가지다.

1. 돈이 움직인 사실과 잔액을 같은 값으로 두면 오류 정정이 불가능하다. 전표는 추가만 되고 잔액은 파생돼야 한다.
2. 한 테이블의 합이 맞아도 업무 의미가 맞지 않을 수 있다. 예를 들어 차변·대변 합은 같지만 clearing 금액이 capture 금액과 다를 수 있다.
3. 장애 중에는 "돈이 나갔는지 모르는" 상태가 생긴다. 실패 확정과 결과 미확정을 구분해야 한다.

### ATLAS 해법: 전표 가드와 점검

| 문제 | ATLAS 구현 | 확인 근거 |
|---|---|---|
| 전표 추가만 허용 | `settlement_journal`·`settlement_entry`에 append-only 트리거, 차변·대변 합계 deferred 제약, 소유자 XOR 제약 | [ADR-0011](../02-decisions/adr/ADR-0011-gross-capture-settlement-ledger.md), [ADR-0100](../02-decisions/adr/ADR-0100-settlement-ledger-guards.md) |
| 장부와 업무 의미 일치 | 읽기 전용 `ledger-audit.sql`의 18개 점검(분개 불일치, capture/refund split, refund reservation, checkout allocation, payout 분개, checkpoint drift 등) | `atlas-settlement/src/main/resources/ledger-audit/ledger-audit.sql`, `SettlementLedgerAuditService` |
| 판매자 잔액의 깊이 제한 | `settlement_seller_balance_checkpoint`와 cursor로 마감 행 뒤의 꼬리만 합산. 시도 사이 마감이 움직이면 다시 읽는다 | [ADR-0104](../02-decisions/adr/ADR-0104-seller-balance-checkpoint-and-bounded-statement-reads.md), `SettlementPayoutRepository.negativePayableExposure` |
| 외부 provider와 대조 | PayPal report와 내부 원장을 대조하고, 차이는 `reconciliation_finding`으로 남겨 운영자가 원인·조치를 기록 | [ADR-0033](../02-decisions/adr/ADR-0033-paypal-balance-report-reconciliation-history.md), [ADR-0119](../02-decisions/adr/ADR-0119-provider-truth-reconciliation-and-pull.md), [ADR-0135](../02-decisions/adr/ADR-0135-reconciliation-finding-operator-review.md) |
| 증거 보관 | 원장 지속성·잠금·환불 불변식 실험과 GUI 대시보드 | [EXP-111](../03-experiments/EXP-111-ledger-integrity-durability.md), [EXP-179](../03-experiments/EXP-179-refund-money-invariants.md), [EXP-204](../03-experiments/EXP-204-domain-integrity-dashboard.md) |

**희소한 부분**은 전표의 DB 제약·append-only 가드·업무 의미 점검·운영자 조사 기록을 한 PostgreSQL 안에서 연결한 점이다. 외부 ledger 서비스 없이도 commit 시점의 대차 불변식을 보장하고, 별도 점검이 "합은 맞지만 의미가 틀린" 분개를 탐지한다.

**남은 한계**는 자동 수정이 없다는 점이다. 대조 차이는 운영자가 원인을 확인해 조치하며, 대량 원장의 주기 점검 비용은 운영 크기에서 다시 측정해야 한다.

## 2. Marketplace 음수 잔액과 판매자 지급 보류

### 외부 사례: 음수 잔액과 자금 분리

Marketplace는 환불·분쟁·조정이 이미 지급한 돈을 뒤집을 때 판매자 잔액을 음수로 만들 수 있다.

- **Stripe Connect risk management**: 환불·분쟁 같은 negative transaction이 connected account 잔액을 음수로 만들 수 있고, negative balance 책임은 플랫폼 또는 Stripe 통합에 따라 달라진다. Stripe는 외부 계좌 자동 출금 또는 platform reserve로 음수 금액을 상계한다.[^stripe-negative]
- **Stripe Connect balances**: available과 pending을 구분하고, 지급과 환불이 잔액에 반영되는 시점을 분리한다.[^stripe-balances]
- **Stripe refunds**: 환불은 원래 결제의 수수료·전송금액과 부분 환불 비율에 따라 달라지며, 플랫폼과 판매자 부담을 별도로 다룬다.[^stripe-refunds]
- **Stripe funds segregation**: separate charges and transfers에서 지정된 자금을 추적·할당하는 기능을 제공한다.[^stripe-segregation]

### ATLAS 해법: 지급 가능 금액과 보류

| 문제 | ATLAS 구현 | 확인 근거 |
|---|---|---|
| 환불·분쟁이 지급 가능 금액을 줄임 | capture 전표와 refund 전표를 분리하고 `SELLER_PAYABLE`의 부호 있는 합으로 잔액을 계산 | [ADR-0011](../02-decisions/adr/ADR-0011-gross-capture-settlement-ledger.md), [ADR-0111](../02-decisions/adr/ADR-0111-provider-originated-refunds-and-disputes.md) |
| 지급 전에 예약·보류 반영 | payout 요청은 pending payout·refund reservation·hold·분쟁 금액을 차감하고, 음수면 지급을 거절한다 | [ADR-0052](../02-decisions/adr/ADR-0052-settlement-fee-reserve-payout.md), [ADR-0115](../02-decisions/adr/ADR-0115-dispute-payout-hold-expired-refund-operator-and-cancel-cooldown.md), [ADR-0116](../02-decisions/adr/ADR-0116-chargeback-credit-back-refund-race-and-dispute-hold-read-cost.md) |
| 판매자 판매 중지·보류 | 정지·폐쇄 판매자의 판매를 막고 지급을 보류 | [ADR-0112](../02-decisions/adr/ADR-0112-seller-suspension-stops-sales-and-holds-payouts.md) |
| 음수 잔액 관측 | 판매자·계정 라벨 없이 음수 잔액 판매자 수와 금액 합계를 gauge로 제공 | `PayoutRiskMetrics`, [EXP-204](../03-experiments/EXP-204-domain-integrity-dashboard.md) |
| 운영자 통제 | payout 승인·보류·재시도·조사 결정에 사람 신원과 maker-checker 절차를 둔다 | [ADR-0078](../02-decisions/adr/ADR-0078-payout-operator-controls-production-gate.md), [ADR-0092](../02-decisions/adr/ADR-0092-payout-operator-person-identity-and-maker-checker.md) |

**희소한 부분**은 음수 잔액을 단순 오류로 숨기지 않고, 지급 가능 금액 계산·보류 사유·운영자 결정·감사 기록으로 분리한 점이다. 판매자별 잔액을 전체 이력 없이 계산하기 위해 checkpoint와 꼬리 재읽기로 깊이를 제한한다.[ADR-0104](../02-decisions/adr/ADR-0104-seller-balance-checkpoint-and-bounded-statement-reads.md)

**남은 한계**는 외부 은행 계좌 자동 출금이나 플랫폼 대출·충당금 제도가 없다는 점이다. 현재 음수 잔액은 이후 수입과 상계하고 필요한 동안 지급을 막는 방식이다. 규제 지역의 고객 자금 분리·신탁 계좌는 ATLAS 범위 밖이며, 실제 서비스 전에 별도 법무·정산 요건이 필요하다.

## 3. 결과 미확정 결제와 crash convergence

### 외부 사례: 결제 단계 coherence

Monzo는 payment lifecycle에서 잘못된 상태를 잡는 coherence check를 두고, SQL 기반 점검과 event-driven backend service로 구현한다. reconciliation으로 외부 사실과 내부 상태를 대조한다.[^monzo-payments]

### ATLAS 해법: 미확정 상태와 복구

| 문제 | ATLAS 구현 | 확인 근거 |
|---|---|---|
| provider 호출과 DB 상태 분리 | provider phase claim, 요청 idempotency key, 결과 미확정 상태를 별도로 기록하고 DB transaction 밖에서 호출 | [ADR-0029](../02-decisions/adr/ADR-0029-order-payment-recovery-contract.md), [ADR-0038](../02-decisions/adr/ADR-0038-durable-payment-recovery-workflow.md), [ADR-0120](../02-decisions/adr/ADR-0120-provider-phase-claims-across-instances.md) |
| 재시도 폭주 제한 | full jitter 전략과 retry budget, 다중 인스턴스 claim fencing | [ADR-0106](../02-decisions/adr/ADR-0106-payment-recovery-retry-budget-and-distributed-candidates.md) |
| provider 사실 우선 대조 | PayPal webhook·조회·report로 실제 결과를 확인하고 내부 상태와 대조, 차이는 reconciliation finding으로 기록 | [ADR-0033](../02-decisions/adr/ADR-0033-paypal-balance-report-reconciliation-history.md), [ADR-0119](../02-decisions/adr/ADR-0119-provider-truth-reconciliation-and-pull.md) |
| crash 지점 검증 | saga-crash-point 열거 실험과 결제 실패·복구 통합 시험 | [EXP-186](../03-experiments/EXP-186-saga-crash-point-enumeration.md), [EXP-128](../03-experiments/EXP-128-paypal-transaction-and-webhook-pull-reconciliation.md) |
| claim 거절 보상 | 재고 복원 없이 결제·정산 환불만 준비하고, 실패한 보상 환불은 운영자가 새 idempotency key로 재시도 | [ADR-0149](../02-decisions/adr/ADR-0149-refund-claim-provider-ledger.md), `OrderRefundService` |

**희소한 부분**은 "timeout = 실패"로 처리하지 않고, provider 결과 미확정과 내부 복구 대기 상태를 상태 기계로 분리한 점이다. crash 지점을 열거해 각 지점의 복구 결과를 시험으로 확인한 기록도 함께 남긴다.[EXP-186](../03-experiments/EXP-186-saga-crash-point-enumeration.md)

**남은 한계**는 PayPal Sandbox와 실제 Live 계정의 동작 차이다. Live gate와 provider 보고서의 식별자 교차 증명은 별도 운영 확인이 필요하다.[ADR-0095](../02-decisions/adr/ADR-0095-balance-report-id-crosswalk-evidence-and-live-gate.md)

## 4. 광고 전환의 사후 보정(restatement/retraction)

### 외부 사례: 전환 보정 API

- **Google Ads conversion adjustments**: 전환 값이나 발생 시각을 바로잡는 restatement와 이미 기록한 전환을 제거하는 retraction을 별도 adjustment로 보낸다. 원래 전환을 수정하지 않고 보정 이력을 쌓는 API 모델이다.[^google-adjustments]

### ATLAS 현재 해법과 다음 난제

ATLAS는 클릭 attribution token을 장바구니·주문 항목에 전파하고, `PAID` 주문 항목과 클릭 기록을 서버에서 멱등 대조해 전환을 기록한다.[ADR-0173](../02-decisions/adr/ADR-0173-ad-retail-media-order-attribution.md), [ADR-0175](../02-decisions/adr/ADR-0175-ad-click-attribution-token-reconciliation.md), [EXP-198](../03-experiments/EXP-198-ad-click-token-reconciliation.md)

아직 해결하지 않은 경계는 **결제 후 환불·분쟁·부분 취소**가 전환 가치를 바꾸는 경우다. 현재 전환은 `PAID` 시점 기준으로 잠기므로, 환불이 발생해도 원 전환을 소급 수정하지 않는다.

설계 후보는 다음과 같다.

1. 원 전환을 불변으로 두고, 환불·분쟁 금액만큼 `RETRACT` 또는 `RESTATE` adjustment 전표를 새로 추가한다.
2. adjustment 키는 `(원 전환 id, 사유, provider 이벤트 id)`로 멱등 처리한다.
3. 전환 집계는 원 전환과 adjustment의 합으로 파생하고, 광고비 정산·ROAS 보고서는 별도 시점 값을 보존한다.
4. 환불과 광고 전환 보정 사이의 순서는 outbox 이벤트로 연결하되, 광고 쪽 실패가 결제·환불 트랜잭션을 막지 않도록 분리한다.

이 항목은 구현 전 설계이며, 후속 이슈 [#1308](https://github.com/Neo1228/ATLAS/issues/1308)에서 시나리오와 처리량 한도를 먼저 정한다.

## 5. 외부 사례를 그대로 복사하지 않은 지점

- ATLAS는 단일 PostgreSQL과 modular monolith를 유지한다. Stripe Ledger 같은 별도 ledger 서비스나 외부 ledger API를 운영하지 않는다.
- 대차 불변식은 DB 제약으로 강제하지만, 의미 불변식은 읽기 전용 점검으로 분리한다. 점검 실패가 자동으로 원장을 고치지 않는다.
- 음수 잔액은 플랫폼 대출·외부 출금 없이 지급 보류와 이후 수입 상계로 통제한다.
- provider 호출 중단·재시도는 full jitter와 retry budget으로 제한하고, 결과 미확정 상태를 명시적으로 남긴다.
- 광고 전환은 `PAID` 시점 집계까지만 구현했고, 사후 보정은 원 전환을 덮어쓰지 않는 adjustment 모델로 설계 중이다.

## 참고

[^stripe-ledger]: Stripe, Ledger: Stripe’s system for tracking and validating money movement. https://stripe.com/blog/ledger-stripe-system-for-tracking-and-validating-money-movement (REF-154)
[^monzo-payments]: Monzo, Processing payments safely at scale. https://monzo.com/blog/2022/02/08/processing-payments-safely-at-scale (REF-155)
[^stripe-negative]: Stripe, Risk and liability management with Connect. https://docs.stripe.com/connect/risk-management (REF-157)
[^stripe-balances]: Stripe, Balances. https://docs.stripe.com/connect/account-balances (REF-158)
[^stripe-refunds]: Stripe, Refunds. https://docs.stripe.com/refunds (REF-159)
[^stripe-segregation]: Stripe, Funds segregation for separate charges and transfers. https://docs.stripe.com/connect/funds-segregation (REF-160)
[^google-adjustments]: Google Ads API, Conversion adjustments. https://developers.google.com/google-ads/api/docs/conversions/upload-adjustments (REF-161)
