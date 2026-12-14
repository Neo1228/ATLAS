# ADR-0115: 분쟁 송금 보류와 운영자 종료, 취소 쿨다운

- 상태: Accepted(사용자 지시 "남은 돈, 운영 공백을 닫는다, 스스로 고른다"에 따른 에이전트 결정. 사용자 승인 여부는 확인하지 못함)
- 날짜: 2026-11-29
- 관련 결정
  - [ADR-0111](ADR-0111-provider-originated-refunds-and-disputes.md)(provider 발 환불, 분쟁)
  - [ADR-0112](ADR-0112-seller-suspension-stops-sales-and-holds-payouts.md)(단일 보류 계약 `PayoutHoldCheck`)
  - [ADR-0108](ADR-0108-paypal-request-id-reuse-limit.md)(환불 30일 재전송 상한)
  - [ADR-0113](ADR-0113-buyer-checkout-hold-limits.md)(Buyer checkout 보유 상한)
  - [ADR-0052](ADR-0052-settlement-fee-reserve-payout.md)(보류금 먼저 차감)
  - [ADR-0092](ADR-0092-payout-operator-person-identity-and-maker-checker.md)(지급 운영자 계정, MFA)
- 근거
  - 이슈 [#757](https://github.com/Neo1228/ATLAS/issues/757)
  - 회귀 시험 `ProviderOriginatedMoneyEventIntegrationTest`(분쟁 5건), `ExpiredRefundOperatorIntegrationTest`(4건)
  - `CheckoutBuyerHoldLimitIntegrationTest`(취소 반복), D-196

## 검증 상태

- 분쟁 보류 / 패소 차감: `측정`(`ProviderOriginatedMoneyEventIntegrationTest` 분쟁 5건)
- 30일 경과 환불 운영자 종료: `측정`(`ExpiredRefundOperatorIntegrationTest` 4건)
- 취소 / 재checkout 쿨다운: `측정`(`CheckoutBuyerHoldLimitIntegrationTest`, 수정 전 4회 재점유 실패)
- 분쟁 수백 건 초과 규모 성능: `설계상 제외`(재검토 조건, ADR-0116 3절 별도 측정)
- PayPal capture 역전 사건 필수 여부: `가정`(PayPal 문서 문장 0건, 이중 차감 방지 규칙으로 방어)
- 사용자 승인: `운영 게이트`(에이전트 결정, 승인 확인 전 운영 반영 차단)

## 문제

- 세 경계: 분쟁 중 판매자 송금 보류와 패소 시 차감, 30일 넘은 결과 불명 환불의 운영자 종료, 취소 반복의 재checkout 쿨다운 편입

## 1. 분쟁: 보류와 판매자 패소 차감

### 1.1 문제

- `CUSTOMER.DISPUTE.*` 처리: `payment_provider_adjustment`에 `REVIEW` 행 하나만 생성(ADR-0111 결정 6)
- 그동안 판매자 송금: 보류 없이 그대로 지급
- 수정 전 코드, 분쟁이 열린 판매자의 몫 전부 지급 요청: 보류 사유 0건(`openDisputeHoldsPayout...` 실패)
- 수정 전 코드, 판매자 패소로 끝난 분쟁: 원장 변경 0건(`lostDispute...` 실패, 상태 `REVIEW`)

### 1.2 PayPal 문서로 확인한 사실

| 확인한 것 | 내용 | 출처 |
|---|---|---|
| 분쟁 금액 | PayPal 보류 문장 2개 | [PayPal disputes overview](https://developer.paypal.com/disputes/overview) |
| 구매자 승소 | 거래 금액 환불 | 같은 문서 |
| 판매자 승소 | 거래 금액 보류 해제 | 같은 문서 |
| `dispute_outcome.outcome_code` | 결과 코드 7개 | [customer_disputes_v1.json](https://raw.githubusercontent.com/paypal/paypal-rest-api-specifications/main/openapi/customer_disputes_v1.json) |
| `dispute_outcome.amount_refunded` | 환불 금액 필드 | 같은 명세 |
| 분쟁 상태 | 상태 코드 6개 | 같은 명세 |

- 보류 문장: "PayPal holds the disputed payment until resolution."
- 생성 문장: "Creates a case for the dispute and holds the disputed payment."
- 구매자 승소 문장
  "If resolved in the buyer's favor, PayPal refunds the transaction amount."
- 판매자 승소 문장
  "If resolved in the merchant's favor, PayPal releases the hold on the transaction amount."
- `dispute_outcome.outcome_code` 값
  - `RESOLVED_BUYER_FAVOUR`("resolved in the customer's favor")
  - `RESOLVED_SELLER_FAVOUR`, `RESOLVED_WITH_PAYOUT`("PayPal provided the merchant or customer with protection")
  - `CANCELED_BY_BUYER`, `NONE`
  - 폐기 예정 `ACCEPTED`, `DENIED`
- `dispute_outcome.amount_refunded`: "The amount that either the merchant or PayPal refunds the customer."
- 분쟁 상태: `OPEN`, `WAITING_FOR_BUYER_RESPONSE`, `WAITING_FOR_SELLER_RESPONSE`
- 분쟁 상태 나머지: `UNDER_REVIEW`, `RESOLVED`, `OTHER`

- 판단: PayPal이 분쟁 금액을 플랫폼 계정에 묶는 동안 ATLAS가 판매자에게 그 몫까지 송금
  - 구매자 승소 때 차감할 판매자 몫 0건, 손실은 플랫폼 부담
  - 결론: 분쟁 금액만큼 보류
- 판매자 패소 결과 코드: `RESOLVED_BUYER_FAVOUR` 하나로 고정
- ADR-0111 기각 사유 "결과 코드만으로는 차감 여부를 정할 수 없다"의 해소: `RESOLVED_WITH_PAYOUT`을 차감 대상에서 제외
- 문서 공백: 분쟁 패소 뒤 PayPal의 capture 역전 사건 필수 여부(문서에 문장 0건)
- 그래서 필요: 패소 차감과 역전 사건의 이중 차감 방지 규칙(결정 4)

### 1.3 결정

1. 분쟁 행 상태 확장(V18)
   - 진행 중 분쟁: `HOLD`
   - 차감 없이 끝난 분쟁: `CLOSED`
   - 판매자 패소: 같은 행 `POSTING → POSTED`, 기존 환불 분개 사용(`source_refund_id = adjustment_id`, V7 균형, append-only)
   - CHECK: `HOLD`, `CLOSED`는 분쟁 전용, `HOLD`는 결제 시도와 보류 원화 존재 시만 허용
   - V16이 `REVIEW`로 남긴 진행 중 분쟁: 결제 시도 원화 전부 보류 `HOLD`로 이관
2. 보류 원화: 분쟁 금액의 capture 비율 올림 값, capture 남은 원화 이내
   - 금액, 통화 읽기 실패: 남은 원화 전부 보류
   - 분쟁 중 갱신 사건: 보류 원화 재계산
   - 끝난 분쟁 4개 상태(`POSTING`, `POSTED`, `CLOSED`, `REVIEW`)
   - 늦은 사건의 부활 0건, 마지막 provider 상태만 유지
3. 보류 판정: 단일 계약 위의 빈 하나
   - `PayoutHolds implements PayoutHoldCheck`(application); 계정 정지와 분쟁 보류를 함께 판정
   - `OrderRefundService.disputeHoldWon(sellerId)`: 그 판매자의 진행 중 분쟁 원화 합 계산
   - `SettlementPayoutService.summary`의 지급 가능액(미확정 지급과 환불 예약 제외) + 보류금 < 합: `OPEN_DISPUTE` 반환
   - 송금 worker: 변경 0건(ADR-0112 결정 5)
   - "분쟁 금액만큼"의 뜻: 분쟁 금액이 원장에 남는 한 다른 몫 송금 허용
   - 여러 판매자 checkout의 분쟁: 몫 근거 0건, 담긴 판매자 모두에게 분쟁 금액 전부 계산
4. 판매자 패소만 차감
   - `RESOLVED_BUYER_FAVOUR`: `amount_refunded`(통화는 결제 시도와 동일)에서 그 결제 시도에 이미 넣은 capture 역전 제외, capture 남은 금액으로 자른 센트 차감
   - 원화 환산: ADR-0111 결정 3과 동일(남은 전부면 남은 원화 전부, 일부면 내림)
   - 0 이하: `CLOSED`
   - 차감 완료 분쟁의 결제 시도에 늦은 역전: 같은 돈 가능성, `REVIEW`(`DISPUTE_ALREADY_DEBITED`)
   - `RESOLVED_SELLER_FAVOUR`, `RESOLVED_WITH_PAYOUT`, `CANCELED_BY_BUYER`: `CLOSED`
   - `NONE`, `DENIED`: `CLOSED`
   - 결과 코드 부재 또는 `ACCEPTED`(패소자 미기재): `REVIEW`(`DISPUTE_OUTCOME_UNKNOWN`)
   - 패소인데 금액, 통화 읽기 실패: `REVIEW`(`DISPUTE_LOSS_AMOUNT_UNKNOWN`)
   - 위 세 갈래 모두 보류 해제
5. capture 남은 금액 합(`refundedTotalsForAttempt`)에 차감 분쟁 포함
   - 우리 환불, 대시보드 환불: 패소 분쟁 뒤 capture 남은 금액 이내
6. 웹훅 순서 무관(PayPal 순서 보장 0건)
   - (A) 역전, 분쟁 생성, 패소 순서
   - (B) 분쟁 생성, 패소, 역전 순서
   - (C) 분쟁 생성, 역전, 패소 순서
   - 세 순서 모두 판매자 차감 1회(`disputeLossAndReversalOfTheSameMoneyDebitOnceInEveryDeliveryOrder`)
     - 일부 금액: capture 남은 금액 검사가 막지 못하는 경우 포함
   - (A), (C): 결정 4의 역전 제외
   - (B): 차감 뒤 역전 검토
7. 분쟁 사건 잠금 순서: 결제 시도 행, 그다음 adjustment 행(환불, 역전 사건과 동일)
   - 웹훅 재시도 queue: 분쟁 결과 필드 0건
   - 분쟁 경로 재시도: 자원 id 부재 시만

### 1.4 대안과 기각 이유

| 안 | 근거 | 결정 |
|---|---|---|
| 지금처럼 보류 없이 역전 사건만 대기(ADR-0111) | PayPal 문서의 분쟁 금액 묶음 명시, 그 사이 송금 몫의 패소 때 회수처 0건 | ✗ 기각 |
| 분쟁이 열린 판매자의 송금 전부 보류 | 분쟁 1건(예: 1만 원)의 판매자 정산금 전체 차단, 원장 잔존 금액 기준이면 같은 위험 차단 | ✗ 기각 |
| 분쟁 생성 때 분쟁 금액의 `SELLER_RESERVE` 분개 | 승소 때 되돌리는 분개 1건 추가, V7 원장에 분쟁마다 두 쌍 누적, 보류 계약의 분개 없는 동일 역할 | ✗ 기각 |
| 결과 코드를 보지 않고 `amount_refunded`가 있으면 차감 | `amount_refunded`의 "merchant or PayPal" 반환 금액, `RESOLVED_WITH_PAYOUT`은 PayPal 돈 | ✗ 기각 |
| 패소 차감 없이 역전 사건만 대기 | 패소 뒤 역전 필수 문장 0건(ADR-0111 재검토 조건), 미도착 시 판매자 몫 잔존 | ✗ 기각 |
| 위 1~7 | 회귀 시험 6건의 수정 전 실패, 수정 뒤 통과, 변이 6건 검출 | ✓ 채택 |

### 1.5 변이 시험

| 없앤 것 | 결과 |
|---|---|
| 차감한 분쟁 뒤 역전을 검토로 보내는 검사 | ✓ 잡힘, 일부 금액의 같은 돈 두 번 차감(4,993원 두 건, 생성-패소-역전 순서 포함) |
| 패소 차감에서 이미 넣은 역전을 빼는 식 | ✓ 잡힘, 기대 375원에 525원, 역전-생성-패소 순서의 같은 돈 두 번 차감(4,993원 두 건) |
| 보류 판정의 미확정 지급 제외 지급 가능액 사용 | ✓ 잡힘, 몫 전부 지급 요청에도 보류 0건 |
| 진행 중(`HOLD`)일 때만 상태를 바꾸는 조건 | ✓ 잡힘, 끝난 분쟁의 `HOLD` 복귀, 패소 결과 재전송의 추가 차감(1만 원 두 건) |
| `RESOLVED_WITH_PAYOUT`의 무차감 결과 제외 | ✓ 잡힘, `CLOSED` 대신 `REVIEW` |
| 패소 코드의 `RESOLVED_WITH_PAYOUT` 변경 | ✓ 잡힘, 패소 분쟁 차감 0건 |

## 2. 30일 넘은 결과 불명 환불의 운영자 종료

### 2.1 문제

- ADR-0108 이후: 첫 요청 뒤 30일 경과 결과 불명 환불은 PayPal 재전송 0건, 복구 job `NEEDS_REVIEW`
- 그 환불의 종료 경로: 0건
- 정산 환불 예약: 잔존, 판매자 지급 가능액 계속 감소
- 주문 환불 상태: 미종료
- 운영 가이드: "운영자 API는 없다" 기록

### 2.2 결정

1. `POST /api/internal/payment/refunds/{refundOperationId}/resolve-expired`
   - 본문: `{"outcome":"COMPLETED","providerRefundId":"..."}` 또는 `{"outcome":"FAILED","providerRefundNotFound":true}`
   - PayPal 대시보드에서 그 capture의 환불 확인: refund id 증거
   - '없음' 증거: PayPal 대시보드 확인 결과로만 성립
   - 증거 부재 또는 결과 불일치: 400
2. 인증: 지급 운영자 경계 그대로 사용
   - `SettlementPayoutOperatorSecurityConfiguration` 경로 목록
   - 계정 JWT, `payout_operator_account` 권한, MFA 세션 검사(ADR-0092)
   - `atlas.settlement.payout.operator.enabled`로 활성화, 경계 없는 경로 개방 구성 0건
   - 공용 Basic 로그인(결제 복구, 계정 정지) 기각: 사람 식별, MFA 부재
3. 대상: 정말 멈춘 환불만
   - 조건: 미종료 작업(PENDING, UNKNOWN), 첫 요청 뒤 30일 경과
   - 30일 판정: PayPal 어댑터 `REFUND_REQUEST_ID_REUSE_LIMIT` 하나를 `PaymentProvider.refundRetryExpired`로 노출, 재전송 거절과 공용
   - 그 밖: 409
4. 같은 돈의 이중 계산 0건
   - refund id가 다른 환불 작업, provider 발 환불, 역전(`payment_provider_adjustment`)에 존재: 409
   - refund id 보유 작업: 같은 id의 COMPLETED만 허용
5. 원장: 기존 경로로 정합
   - 결과 기록: 기존 `updateResult`, 복구 job APPLY 단계 이관
   - 마무리: `OrderRefundService.reconcilePayPalRefund`(웹훅, 복구와 동일)
   - COMPLETED: `settlement.recordRefund`로 환불 분개
   - FAILED: 주문 환불 실패 유지, `releaseRefundReservation`으로 예약 해제
   - 두 번째 단계 실패: job APPLY 잔존, 복구 worker 마무리
6. 감사 행 1건
   - 같은 트랜잭션, `domain_audit_event`에 `PAYMENT_REFUND_RESOLVED_BY_OPERATOR`
   - 필드: actor = 운영자 계정 id, payload `refund_operation_id`, `attempt_id`, `outcome`
     - `evidence`(refund id 또는 `NOT_FOUND`), `amount_won`
   - 자유 텍스트 0건(V9 규약)
   - 같은 결과, 증거 반복: 200 재응답, 재반영 0건
   - 다른 결과의 두 번째 표시: 409

### 2.3 대안과 기각 이유

| 안 | 근거 | 결정 |
|---|---|---|
| 운영자 SQL로 수동 정리(현행) | 정산 예약 해제와 분개 수동 정합, 감사 0건 | ✗ 기각 |
| 공용 Basic 운영자 경계(결제 복구) | 사람 식별, MFA 부재, 돈 이동 운영자 조치(지급)는 계정, MFA 경계 | ✗ 기각 |
| maker-checker 승인 두 단계 | 대기 조치 표(스키마) 필요, `resolve-provider-review`도 1인이 증거로 종료 | ✗ 기각 |
| 30일 전에도 운영자 종료 허용 | 30일 내 재전송은 PayPal 멱등이 결과 결정(ADR-0108), 사람 판단과 자동 경로 충돌 | ✗ 기각 |
| 위 1~6 | 시험 4건의 수정 전 404 실패, 수정 뒤 통과, 변이 2건 검출 | ✓ 채택 |

### 2.4 변이 시험

| 없앤 것 | 결과 |
|---|---|
| 30일 검사 | ✓ 잡힘, 30일 내 환불 409 대신 200 |
| refund id 중복 검사 | ✓ 잡힘, provider 발 환불의 id가 409 대신 200(판매자 이중 차감) |

## 3. 취소·재checkout 반복

### 3.1 문제

- ADR-0113 결정 6의 SKU 재checkout 쿨다운: 만료(결제 없이 window 초과 hold)만 계산
- 구멍: 재고 5개 SKU 전체 점유, window(10분) 종료 직전 취소, 재checkout 시 쿨다운 없이 재점유
- 회귀 시험 `buyerWhoCancelsWholeStockHoldsJustBeforeTheWindowEndsCannotLoopThem`
  - 설정: 운영 기본값
  - 시나리오: 9분 59초 보유 뒤 취소 4회 반복
  - 수정 전 결과: 거절 0건

### 3.2 결정

1. 취소한 hold의 보유 시간 합으로 차단
   - 조건: 지난 쿨다운 구간(`expired-hold-cooldown`, 기본 30분) 안, Buyer 취소 checkout들의 이 cart SKU 보유 시간(취소 시각 − `created_at`) 합 ≥ `atlas.checkout-buyer-limit.cancelled-hold-budget`(기본 `PT5M`)
   - 결과: 409 `CONFLICT`
   - 검사 시점: 같은 cart 잠금 아래, 재고와 쿠폰 변경 전
   - 같은 Idempotency-Key 재시도: 그보다 먼저 기존 checkout 반환
2. Buyer 취소만 계산
   - `CANCELLED` 생성 경로: Buyer 취소 요청만(만료 `EXPIRED`, 결제 실패 `FAILED`, Seller 정지는 checkout 미취소, `CheckoutPaymentServiceImpl` 상태 기록 전부 확인)
   - 취소 시각: `CANCEL_PENDING` 경유면 `cancellation_requested_at`, 즉시 취소면 `updated_at`
   - 스키마: 변경 0건
3. 구간: 만료 쿨다운과 같은 값
   - 한 SKU 쿨다운의 계기 2개(만료, 취소 시간 합)
   - `expired-hold-cooldown=PT0S`: 둘 다 비활성
   - `cancelled-hold-budget=PT0S`: 취소 1회에 쿨다운
   - 기본값 위치: `CartCheckoutServiceImpl` 생성자 `@Value` 한 곳(ADR-0113 결정 5)
   - Compose 전달: `ATLAS_CHECKOUT_BUYER_LIMIT_CANCELLED_HOLD_BUDGET`

### 3.3 안 비교

- 측정 대상: 한 Buyer의 재고 전부 점유와 1~10분 단위 취소 또는 만료, 허용 시 재점유
- 조건: window 10분, 구간 30분
- 측정값: 가장 오래 잡는 시간

| 안 | 40분 중 최대 보유 | 120분 중 | 정상 "취소 뒤 구매" | 결정 |
|---|---|---|---|---|
| 수정 전 | 40분 | 120분 | 허용 | ✗ |
| (a) 취소 한 번에 30분 쿨다운 | 10분 | 30분 | **막힘**(마음을 바꿔 바로 다시 사는 Buyer가 30분 대기) | ✗ 기각 |
| (b) 30분에 취소 2회면 거절 | 20분 | 60분 | 재checkout 1번만 | ✗ 기각 |
| (b) 30분에 취소 3회면 거절 | 30분 | — | 재checkout 2번 | ✗ 기각 |
| (c) 보유 시간 합 2분 | 11분 | 33분 | 고민 시간이 짧아 거의 막힘 | ✗ 기각 |
| **(c) 보유 시간 합 5분** | **약 15분**(5분 바로 아래 + window 한 번) | **42분** | 합이 5분 미만이면 몇 번이든 허용 | ✓ 채택 |
| (c) 보유 시간 합 10분 | 19분 | — | | ✗ 기각(만료 쿨다운의 10/40보다 두 배 가깝다) |

- 채택안 한도: 만료 쿨다운(40분 중 10분)과 동일 크기
- 횟수 상한(b)의 한계: 짧은 반복 변경 Buyer와 window 끝 점유 Buyer 구분 0건
- 보유 시간의 장점: 독점의 실제 비용(다른 Buyer의 구매 불가 시간) 측정

### 3.4 시험

- 수정 전: 취소 반복 시험 실패(4회 모두 재점유), 정상 흐름 시험 통과
- 수정 뒤: 두 시험 통과(클래스 5건)
- 반복 시험 확인 항목
  - 거절 중 다른 Buyer의 재고 5개 전량 구매
  - 다른 SKU 차단 0건
  - 같은 key 재시도: 409 대신 기존 `CANCELLED` checkout 반환
  - 31분 뒤 재구매 허용
- 정상 흐름(`buyerWhoQuicklyCancelsAndChecksOutTheSameSkuAgainCanStillPay`): 2분 보유 뒤 수량 변경 취소 2회, 재checkout 5개 PayPal 승인 완료, `PAID`
- 변이: 새 검사 호출 삭제 시 반복 시험 실패
- k6 하네스(`buyer-checkout.js`, `coupon-redemption.js`): 취소 호출 0건, 영향 0건

## 결과

- 분쟁 개시 시: 그 판매자는 분쟁 원화를 원장에 남기는 한도까지 자동 송금
  - 보류 지급 표시: `last_error_code = 'OPEN_DISPUTE'`, 지표 `payout.dispatch.outcomes{result=held}`
  - 분쟁 종료 시: 다음 worker 시도에 송금
  - 시도 한도(`max-attempts`) 초과: ADR-0112와 같이 `NEEDS_REVIEW`
- [ADR-0118](ADR-0118-payout-hold-does-not-consume-dispatch-attempts.md) 보정: 보류도 시도로 계산해 승인 뒤 약 151초에 `NEEDS_REVIEW`(PR #758 관측)
  - 현재: 보류의 시도 소비 0건, 보류 나이의 10%(1분~1시간) 간격 재확인
  - PayPal 전달 전 지급: 승인 뒤 60일(`MAX_HOLD_AGE`)에 검토
- 판매자 패소 분쟁: 돌려준 금액만큼 1회 차감
- 판매자 승소, PayPal 보호, 구매자 취소: 원장 변경 0건
- 송금 worker: 지급마다 진행 중 분쟁 전체(부분 인덱스 `payment_provider_adjustment_dispute_hold`) 조회, 분쟁마다 주문 1회 탐색
  - 분쟁 수백 건 초과 시: 판매자별 필터 질의 필요(재검토 조건)
  - 성능: `설계상 제외`(분쟁 수백 건 초과 규모는 재검토 조건)
  - ADR-0116 3절: 10/1,000/10,000건 측정, 분쟁마다 찾던 주문을 한 문장 필터로 변경
- 30일 넘은 결과 불명 환불: 운영자 증거 종료, 정산 예약과 주문 환불 상태가 같은 경로로 종료
- 취소 hold 합 5분 초과 Buyer: 같은 SKU 30분 재점유 불가
  - PayPal 화면 5분 초과 체류 뒤 취소한 Buyer도 해당
  - 만료시킨 Buyer와 동일 대우

## 롤백

- 코드: 이전 jar 복귀 시 분쟁은 `REVIEW`만 누적, 보류와 차감 0건
  - 이전 코드: `HOLD`, `CLOSED` 행을 `ProviderAdjustmentStatus.valueOf`로 읽기 실패
  - 되돌리기 전 선행: `UPDATE payment_provider_adjustment SET status = 'REVIEW', review_reason = 'DISPUTE_NEEDS_OPERATOR' WHERE status IN ('HOLD', 'CLOSED')`
  - 이미 남긴 패소 차감 분개: append-only, 삭제 0건
- V18 CHECK: 새 값 추가만
- 운영자 환불 API: `atlas.settlement.payout.operator.enabled=false`로 비활성
- 취소 쿨다운: `ATLAS_CHECKOUT_BUYER_LIMIT_CANCELLED_HOLD_BUDGET`를 크게(예: `PT24H`) 두면 사실상 비활성
  - 만료 쿨다운까지 비활성: `ATLAS_CHECKOUT_BUYER_LIMIT_EXPIRED_HOLD_COOLDOWN=PT0S`

## 재검토 조건

- 판매자 패소 분쟁 뒤 같은 capture 역전의 `DISPUTE_ALREADY_DEBITED` 검토가 월 1건 초과: 실제 payload로 역전과 분쟁 연결 필드 탐색, 자동 대조
- 차지백 판매자 승소로 PayPal이 역전 금액 반환한 사례 확인: 현재 되돌리는 분개 0건(역전으로 빠진 몫 유지), 재입금 사건 처리 결정
  - ADR-0116 1절: 운영자 검토와 재입금 API로 종결
- 진행 중 분쟁 100건 초과 또는 송금 worker 1회 1초 초과: 보류 질의의 판매자별 필터용 판매자 열 추가
  - ADR-0116 3절: 1,000건 4.3 s 측정, 주인 판매자 필터를 한 문장으로 변경
  - 판매자 열: 여러 판매자 checkout 때문에 미도입
- 30일 넘은 환불 운영자 종료 월 1건 초과: ADR-0108 작업 식별자(`custom_id`) 안 조기 적용
- 취소 쿨다운 409 민원 또는 409(취소 쿨다운)가 일일 checkout 시도 0.5% 초과: 합 상한 확대, 결제 화면 체류 시간 제외 안 측정
