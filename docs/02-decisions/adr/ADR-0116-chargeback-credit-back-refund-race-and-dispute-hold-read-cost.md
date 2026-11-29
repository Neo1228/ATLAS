# ADR-0116: 차지백 판매자 승소는 운영자가 확인한 재입금으로 되돌리고, 운영자 환불 종료와 웹훅의 경합을 시험으로 고정하며, 송금 worker 분쟁 보류 판정은 한 문장으로 거른다

- 상태: Accepted(사용자 지시 "막힌 돈 경계 셋을 닫고 스스로 고른다"에 따른 에이전트 결정. 사용자 승인 여부는 확인하지 못함)
- 날짜: 2026-11-29
- 관련 결정: [ADR-0111](ADR-0111-provider-originated-refunds-and-disputes.md)(provider 발 환불·역전), [ADR-0115](ADR-0115-dispute-payout-hold-expired-refund-operator-and-cancel-cooldown.md)(분쟁 보류·운영자 환불 종료), [ADR-0112](ADR-0112-seller-suspension-stops-sales-and-holds-payouts.md)(단일 보류 계약 `PayoutHoldCheck`), [ADR-0100](ADR-0100-settlement-ledger-guards.md)(V7 균형·추가 전용), [ADR-0104](ADR-0104-seller-balance-checkpoint-and-bounded-statement-reads.md)(V10 잔액 마감), [ADR-0092](ADR-0092-payout-operator-person-identity-and-maker-checker.md)(지급 운영자 계정·MFA)
- 근거: 이슈 [#766](https://github.com/Neo1228/ATLAS/issues/766), 회귀 시험 `ProviderOriginatedMoneyEventIntegrationTest.sellerWonChargebackGoesToOperatorReviewAndOneCreditBackRestoresTheReversedShare`, `ExpiredRefundOperatorIntegrationTest.operatorResolutionAndRefundWebhookRacingOnOneRefundPostOnceAndEndInOneState`, D-198

## 1. 차지백 판매자 승소 뒤 재입금

### 1.1 문제

`PAYMENT.CAPTURE.REVERSED`는 판매자 몫을 환불 분개로 뺀다(ADR-0111). 카드사 차지백에서 판매자가 이겨 그 돈이 돌아와도 원장에는 되돌리는 길이 없었다. 신호도 없었다. 차지백은 역전이 먼저 판매자 몫을 빼므로 분쟁 생성 때 보류할 몫이 남지 않아 분쟁 행이 `CLOSED`로 시작하고, 판매자 승소 결과는 끝난 행을 바꾸지 않았다.

main(a9fb4183)에서 PostgreSQL 18.6과 실제 웹훅 경로로 재현했다. 전액 역전, 분쟁 생성, `RESOLVED_SELLER_FAVOUR` 해결 순서로 보내면 판매자 몫은 capture 원화만큼 빠진 채이고 분쟁 행은 `status = CLOSED`, `review_reason = null`이다(회귀 시험이 `REVIEW` 기대에서 실패).

### 1.2 PayPal 문서로 확인한 사실

2026-11-29에 `.omp/scripts/fetch-doc.py`로 열어 확인했다. 웹훅 사건 이름 문서는 `.md`가 404라 읽기 전용 프록시로, disputes overview는 `.md` 원문으로, 명세는 GitHub 원본으로 읽었다.

| 확인한 것 | 문장·값 | 출처 |
|---|---|---|
| 역전 사건 | `PAYMENT.CAPTURE.REVERSED`: "PayPal reverses a payment capture." | [Webhook event names](https://developer.paypal.com/api/rest/webhooks/event-names/) |
| 역전을 되돌리는 REST 사건 | 없다. 사건 이름 전체에서 `CANCEL`·`REVERS`·`RELEAS`·`REINSTAT`·`RETURN`·`ADJUST`를 찾으면 `PAYMENT.CAPTURE.REVERSED`, `PAYMENT.SALE.REVERSED`, `CHECKOUT.PAYMENT-APPROVAL.REVERSED`와 구독·청구서·주문·지급 항목 취소뿐이다 | 같은 문서 |
| 차지백에서 판매자가 이긴 경우 | 외부 분쟁: "If resolved in the merchant's favor, the bank or card issuer reverses the transaction amount." 그다음 PayPal은 "Updates dispute status and notifies the merchant." | [PayPal disputes overview](https://developer.paypal.com/disputes/overview) |
| 분쟁 결과 코드 | `RESOLVED_SELLER_FAVOUR`("resolved in the merchant's favor"), `RESOLVED_WITH_PAYOUT`, `CANCELED_BY_BUYER`, `NONE`, 폐기 예정 `DENIED` 등 | [customer_disputes_v1.json](https://raw.githubusercontent.com/paypal/paypal-rest-api-specifications/main/openapi/customer_disputes_v1.json) |
| 분쟁의 돈 이동 필드 | `fund_movements[]`: "The movements of fund due to the dispute."(`party` SELLER·BUYER·PAYMENT_PROCESSOR, `type` DEBIT·CREDIT, `reason` `DISPUTE_SETTLEMENT`·`REVERSED_TRANSACTION_FEE` 등). `CUSTOMER.DISPUTE.RESOLVED` 웹훅 본문에 이 필드가 실린다는 예시나 문장은 명세에서 찾지 못했다 | 같은 명세 |
| 예전 IPN의 표시 | `payment_status = Canceled_Reversal`: "A reversal has been canceled. For example, you won a dispute with the customer, and the funds for the transaction that was reversed have been returned to you." ATLAS는 IPN을 받지 않고 REST 웹훅(`/v1/notifications/verify-webhook-signature`)만 쓴다(`git grep -i ipn` 0건) | [IPN and PDT variables](https://developer.paypal.com/api/nvp-soap/ipn/IPNandPDTVariables/) |

판단: REST 웹훅에는 "역전이 취소돼 돈이 돌아왔다"는 사건이 없다. 판매자 승소 분쟁 결과는 그 돈이 돌아왔을 수 있다는 신호지만, 어느 역전의 돈인지(같은 capture에 은행 역전이 따로 있을 수 있다), 얼마인지(수수료 처리), 언제인지는 문서가 말하지 않는다. 그래서 **자동으로 넣지 않고 운영자 검토로 보내며**, 운영자가 PayPal 거래 내역에서 돌아온 돈의 거래 id를 확인하면 그 id로 재입금한다.

### 1.3 결정

1. **판매자 승소 결과가 검토를 연다.** 분쟁 해결 결과가 판매자 몫을 남기는 것(`RESOLVED_SELLER_FAVOUR`, `RESOLVED_WITH_PAYOUT`, `CANCELED_BY_BUYER`, `DENIED`)이고 그 capture에 아직 되돌리지 않은 역전이 있으면, 분쟁 행을 `REVIEW`(`REVERSAL_CREDIT_BACK_CHECK`)로 둔다. 진행 중(`HOLD`)뿐 아니라 `CLOSED`로 시작한 차지백 분쟁도 이 결과로만 `REVIEW`가 된다. 그 밖의 늦은 사건은 예전처럼 끝난 행을 되살리지 못한다(ADR-0115 결정 2). `NONE`은 같은 거래의 새 분쟁으로 결정 없이 닫힌 것이라 넣지 않는다.
2. **재입금은 운영자 API 하나다.** `POST /api/internal/payment/provider-adjustments/{reversalAdjustmentId}/credit-back`, 본문 `{"providerTransactionId":"<돌아온 돈의 PayPal 거래 id>"}`. 지급 운영자 경계(계정 JWT, `payout_operator_account`, MFA 세션)를 쓰고 `atlas.settlement.payout.operator.enabled`로 켜진다(ADR-0115 2.2절과 같은 경계). 원장에 들어간(`POSTED`) 역전만 받는다.
3. **원장은 역전 분개의 반대 사본이다(V19).** `payment_provider_adjustment`에 재입금 행(`kind = CREDIT_BACK`, `credited_adjustment_id` = 역전 행)을 두고, `settlement_journal`에 다섯째 모양(`source_order_id` + `source_credit_back_id`)을 더한다. 항목은 역전의 환불 분개 항목을 계정·금액 그대로 두고 차변·대변만 바꿔 옮긴다. 그래서 역전이 보류금에서 뺀 몫은 보류금으로, 지급 가능액에서 뺀 몫은 지급 가능액으로 돌아가고, 분개는 균형이다(V7 지연 트리거가 커밋 때 확인). 원래 분개는 바꾸지 않는다(V7 추가 전용). 잔액 읽기는 새 항목을 V10 마감 꼬리로 더한다. 시험은 역전 항목을 마감 아래로 접은 뒤 재입금해 마감 행 + 꼬리로 읽은 지급 가능액·보류금이 역전 전과 같음을 본다.
4. **멱등은 provider id 하나와 역전 하나다.** 같은 거래 id의 재요청은 같은 재입금을 돌려준다(`(kind, provider_resource_id)` 유일 인덱스). 다른 역전에 이미 쓴 거래 id, 이미 다른 거래로 되돌린 역전은 409다(부분 유일 인덱스 `payment_provider_adjustment_credit_back_once`와 코드 검사). 원장 분개는 `source_credit_back_id` 유일 인덱스로 한 번이다. 기록·감사 행·원장 반영은 주문 계층의 한 트랜잭션이고, 웹훅과 같은 순서(결제 시도 → adjustment)로 잠근다.
5. **capture 남은 금액에서 재입금을 뺀다.** `refundedTotalsForAttempt`와 분쟁 패소 차감의 "이미 넣은 역전"(`reversedMinorForAttempt`)이 재입금을 뺀 순 역전을 쓴다. 돌아온 capture는 다시 우리 환불의 대상이다.
6. **재입금은 역전 전액이다.** 일부만 돌아온 경우는 받지 않는다. 그 경우는 운영 가이드의 원장 정정 절차로 남긴다(재검토 조건).
7. 감사 행 `PAYMENT_REVERSAL_CREDITED_BACK_BY_OPERATOR`(actor = 운영자 계정 id, payload `credit_back_adjustment_id`·`reversal_adjustment_id`·`attempt_id`·`evidence`(거래 id)·`amount_won`). 판매자 정산서에는 `CREDIT_BACK` 행(양수)이 생기고 기간 환불 합(`refundReversalAmountWon`)은 재입금만큼 줄어든다. 재입금이 끝나 되돌리지 않은 역전이 남지 않으면 그 capture의 `REVERSAL_CREDIT_BACK_CHECK` 검토를 `CLOSED`로 닫는다.

### 1.4 대안과 기각 이유

| 안 | 근거 | 결정 |
|---|---|---|
| 판매자 승소 결과가 오면 같은 capture의 역전을 자동으로 되돌림 | 문서가 역전과 분쟁을 잇지 않고 돌아온 금액도 말하지 않는다. 은행 역전이 따로 있으면 돌아오지 않은 돈을 판매자에게 넣어 손실이 플랫폼으로 간다 | ✗ 기각 |
| 분쟁 자원의 `fund_movements` CREDIT으로 자동 재입금 | 웹훅 본문에 실린다는 근거를 찾지 못했다. 없을 때 동작이 정해지지 않는다 | ✗ 기각 |
| IPN `Canceled_Reversal`을 받음 | REST 웹훅과 다른 예전 알림 경로(검증 방식이 다르다)를 사건 하나 때문에 새로 연다. 현재 ATLAS는 IPN을 받지 않는다 | ✗ 기각(재검토 조건) |
| 역전 분개를 고치거나 지움 | V7 추가 전용 트리거가 거절한다. 감사 이력도 사라진다 | ✗ 기각 |
| 음수 환불 분개로 되돌림 | `gross_amount_won > 0` 제약, 정산서·원장 점검의 환불 의미가 깨진다 | ✗ 기각 |
| 검토만 열고 재입금은 원장 정정 SQL로 | 손으로 균형·감사를 맞춰야 하고 멱등이 없다 | ✗ 기각 |
| 위 1~7 | 회귀 시험이 수정 전 실패·수정 뒤 통과, 아래 변이 시험 | ✓ 채택 |

### 1.5 변이 시험

변이를 하나씩 넣고 회귀 시험을 돌렸다(실행 기록은 커밋하지 않음).

| 없앤 것 | 결과 |
|---|---|
| 판매자 승소 + 되돌리지 않은 역전이면 `REVIEW`로 보내는 분기 | ✓ 잡힘. 분쟁 행이 `CLOSED`, 검토 사유 없음(수정 전과 같음) |
| `CLOSED`로 시작한 차지백 분쟁을 `REVIEW`로 옮기는 갱신 | ✓ 잡힘. 같은 결과 |
| capture 남은 금액 합에서 재입금을 빼는 식 | ✓ 잡힘. 재입금 뒤 우리 환불이 "Refund exceeds the captured payment amount"로 거절 |
| 재입금 항목의 차변·대변 뒤집기 | ✓ 잡힘. 정산서 재입금 행이 10,000원 대신 −10,000원 |
| 같은 거래 id 재요청을 같은 재입금으로 돌려주는 분기 | ✓ 잡힘. 재요청이 409 |
| 역전 하나에 재입금 하나 코드 검사만 | 살아남음. V19 부분 유일 인덱스가 두 번째 행을 막아 409가 된다 |
| 코드 검사와 V19 유일 인덱스를 모두 | ✓ 잡힘. 다른 거래 id로 같은 역전이 두 번 재입금됨(예외 없음) |
| 정산서 capture 갈래에서 재입금 분개 제외 | ✓ 잡힘. 재입금이 `ORDER_CAPTURE` 행으로도 나옴 |
| 분쟁 보류 거르기 문장의 checkout 주인 조건(3절) | ✓ 잡힘. 분쟁이 열린 판매자의 몫 전부 지급 요청에도 보류 없음 |

## 2. 운영자 `resolve-expired`와 환불 웹훅의 경합

### 2.1 시험

`operatorResolutionAndRefundWebhookRacingOnOneRefundPostOnceAndEndInOneState`. 회차마다 새 주문을 결제하고, PayPal 응답이 끊겨 결과를 모르는 환불을 30일 넘긴 뒤(ADR-0108), 두 스레드가 latch 하나에서 동시에 출발한다. 하나는 운영자 `resolve-expired`(COMPLETED, 그 refund id)를 실제 HTTP 경계(MFA 운영자 세션)로 부르고, 하나는 같은 refund id의 `PAYMENT.CAPTURE.REFUNDED` 웹훅을 `PayPalWebhookService.handle`로 넣는다. 짝수 회차는 refund id를 모르는 환불, 홀수 회차는 id는 받았지만 결과를 모르는 환불이다. 웹훅이 재시도로 돌아간 회차를 위해 재시도 대기열처럼 같은 사건을 한 번 더 보낸다. 50회차 모두 다음을 단정한다: 운영자 응답 200 또는 409, 웹훅 예외 없음, 그 환불의 환불 분개 1건, 판매자 몫이 환불 원화만큼 한 번 줄어듦, 같은 refund id의 provider 발 adjustment 0건, 환불 작업 `COMPLETED`와 주문 환불 `COMPLETED`.

### 2.2 결과와 결정

- 수정 전 코드(main a9fb4183)에서 통과했다(50/50회차). 고칠 결함은 재현되지 않았다. 시험은 회귀 시험으로 남긴다.
- 막는 장치는 이미 있던 것이다. 두 경로가 결제 시도 → 환불 작업 순서로 잠그고(ADR-0115 2.2절 결정 4의 잠금), 짝이 없는 웹훅은 결제 시도 잠금 아래에서 refund id를 다시 찾는다(ADR-0111 결정 2). 원장 반영은 주문 환불 상태의 조건부 갱신과 `source_refund_id` 유일로 한 번이다.
- 변이 시험은 아래 표다. 살아남은 변이는 이 시험이 그 장치를 지키지 못한다는 뜻이라 그대로 적는다.

| 없앤 것 | 결과 |
|---|---|
| 짝 없는 웹훅이 결제 시도 잠금 아래에서 refund id를 다시 찾는 검사(ADR-0111 결정 2) | 살아남음. 운영자가 커밋한 뒤 웹훅이 잠금을 얻으면서도 첫 조회는 커밋 전에 끝나는 창이 필요한데, latch 출발만으로는 50회차에서 그 순서가 나오지 않았다. 이 검사는 ADR-0111의 `refundWebhookForOurOwnUnpricedRefundIsNotPostedAsProviderOriginated`가 순차로 지킨다 |
| 운영자 경로의 결제 시도 잠금 | 살아남음. 운영자는 환불 작업을 "id 없음·미확정"에서 "id 있음·완료"로 한 문장에 바꾸고, 웹훅은 "미확정 작업 있음" 다음에 "id 있음"을 보므로 어느 시점에 읽어도 재시도로 간다. 이 경합에서 그 잠금은 정확성에 필요하지 않다 |

위 두 장치를 이 시험이 지키지 못한다는 뜻이다. 결제 시도 행을 시험이 먼저 잠가 두 스레드를 같은 잠금 뒤에 줄 세우는 방식(`BuyerFlowIntegrationTest`의 잠금 대기 패턴)이면 첫 변이를 잡을 수 있다. 이 PR에는 넣지 않았다(재검토 조건).

## 3. 송금 worker의 진행 중 분쟁 읽기 비용

### 3.1 측정

일회성 측정 하네스(커밋하지 않음)로 실제 결제 한 건을 복제해 진행 중 분쟁(`HOLD`)을 10, 1,000, 10,000건 만들고, 분쟁 1건을 가진 다른 판매자에 대해 `DisputePayoutHold.holdReason`을 부르는 시간(예열 3회 뒤 9회의 중앙값)과 그 한 번의 문장 수(`pg_stat_statements`), 질의의 `EXPLAIN (ANALYZE, BUFFERS)`를 쟀다. 호스트 잠금(`measure-lock.sh`)을 잡고 돌렸다. 같은 호스트에서 다른 에이전트의 스택(라벨 컨테이너 8~10개)이 돌아 load1이 17~29였다. 시간은 오염된 값이라 맥락으로만 쓰고, 결론은 문장 수와 버퍼 수로 낸다.

| 진행 중 분쟁 | 수정 전 주문 조회 문장 수 | 수정 전 중앙값 | 수정 뒤 문장 수(보류 판정 전체) | 수정 뒤 중앙값 | 수정 뒤 주인 거르기 문장의 버퍼 |
|---|---|---|---|---|---|
| 10 | 10 | 113 ms | 7 | 22 ms | 2 |
| 1,000 | 1,000 | 4,305 ms | 7 | 41 ms | 35 |
| 10,000 | 10,000 | 27,720 ms | 7 | 97 ms | 20,001 |

- 수정 전에는 분쟁마다 주문을 JPA로 한 번씩 찾았다(`findAllByCheckoutIdOrderBySellerIdAsc`). 한 번의 조회는 `purchase_order_checkout_seller_unique` 인덱스로 0.04 ms, 버퍼 3이다. 비용은 색인이 아니라 분쟁 수만큼의 왕복이었다.
- 진행 중 분쟁 읽기(`heldDisputes`)는 10,000건에서 실행 14~29 ms, 버퍼 960이다. 이 측정 데이터는 모든 adjustment가 `HOLD`라 순차 읽기가 맞는 계획이다. 운영처럼 `HOLD`가 일부면 V18의 부분 인덱스 `payment_provider_adjustment_dispute_hold`가 쓰인다.
- 수정 뒤 주인 거르기는 한 문장이다. 10,000건에서 버퍼 20,001은 분쟁마다 기본 키나 `(checkout_id, seller_id)` 인덱스를 한 번씩 찾은 값이다(일반 계획). 같은 문장을 판매자 리터럴로 `EXPLAIN`하면 판매자 인덱스로 그 판매자의 주문만 읽어 버퍼 6이다.

### 3.2 결정

1. `OrderRefundServiceImpl.disputeHoldWon`은 진행 중 분쟁을 한 번 읽고, 그 주인(주문 또는 checkout) 중 이 판매자의 것인지는 `OrderRefundRepository.heldWonOwnedBySeller` 한 문장(`unnest` 배열 + `EXISTS` 두 개)으로 거른다. 결과(보류 원화 합, 여러 판매자 checkout은 담긴 판매자 모두에게 셈)는 바뀌지 않는다. 기존 분쟁 보류 시험이 그대로 통과하고, checkout 주인 조건을 깨는 변이를 잡는다(1.5절 표).
2. **V19에 색인을 더하지 않는다.** 각 조회는 이미 인덱스를 썼고 늘어난 것은 왕복 수였다. 판매자로 거르는 색인은 `payment_provider_adjustment`에 판매자 열이 없어(여러 판매자 checkout의 분쟁은 판매자 여럿) 만들 수 없다.

## 결과

- 판매자 승소 차지백은 `REVIEW`(`REVERSAL_CREDIT_BACK_CHECK`)로 보이고, 운영자가 PayPal 거래 id로 재입금하면 판매자 몫이 역전 전과 같아진다. 같은 id 재요청은 같은 결과, 다른 id나 다른 역전은 409다.
- 운영자 환불 종료와 웹훅이 같은 환불을 동시에 닫아도 분개 1건·끝 상태 하나임을 50회차 시험이 지킨다.
- 송금 worker 한 시도의 분쟁 보류 판정은 진행 중 분쟁 수와 무관하게 7문장이다. 진행 중 분쟁 읽기 하나는 여전히 분쟁 수에 비례한다(10,000건에서 14~29 ms).

## 롤백

- 코드: 이전 jar로 돌아가도 V19의 열은 nullable이라 읽고 쓸 수 있다. 이전 코드는 `CREDIT_BACK` 행을 `ProviderAdjustmentKind.valueOf`로 읽지 못하지만, 이전 코드가 adjustment 행을 읽는 경로(환불·역전 id 조회, 분쟁 id 조회, 웹훅 결과 id)는 재입금 행에 닿지 않는다. 이전 정산서 질의는 재입금 분개를 `ORDER_CAPTURE`로 잘못 보여 준다(잔액 계산은 항목 합이라 맞다). 되돌린 동안의 재입금은 원장 정정 절차로 한다. 이미 남긴 재입금 분개는 V7 추가 전용이라 지우지 않는다.
- V19: `credited_adjustment_id`, `source_credit_back_id` 열과 두 유일 인덱스를 더하고, `kind`·`owner_xor`·분쟁 전용 상태 CHECK를 넓힌다. `owner_xor`를 다시 만들 때 `settlement_journal` 전체를 한 번 검사한다(시간은 측정하지 않았다).

## 재검토 조건

- PayPal 문서에 역전 취소 REST 사건이 생기거나 `CUSTOMER.DISPUTE.RESOLVED` 본문에 `fund_movements`가 실리는 것을 실제 payload로 확인하면: 그 사건으로 재입금을 자동화한다.
- `REVERSAL_CREDIT_BACK_CHECK` 검토가 한 달에 5건을 넘으면: IPN `Canceled_Reversal` 수신이나 PayPal 거래 검색 API 대조를 다시 잰다.
- 역전 일부만 돌아온 사례가 1건이라도 확인되면: 부분 재입금(금액 증거)을 받는다.
- 웹훅·운영자 경합 경로의 잠금이나 검사를 바꾸면: 시험이 결제 시도 행을 먼저 잠가 두 스레드를 줄 세우게 고쳐 위 변이 1을 잡게 한다.
- 진행 중 분쟁이 10,000건을 넘거나 `heldDisputes` 한 번이 100 ms를 넘으면: 진행 중 분쟁에 판매자 소유를 따로 기록하는 표를 잰다.
