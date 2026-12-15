# ADR-0116: 차지백 재입금과 환불 잠금 순서, 분쟁 조회 비용

- 상태: Accepted(사용자 지시 "막힌 돈 경계 셋을 닫고 스스로 고른다"에 따른 에이전트 결정. 사용자 승인 여부는 확인하지 못함)
- 날짜: 2026-11-29
- 관련 결정
  - [ADR-0111](ADR-0111-provider-originated-refunds-and-disputes.md)(provider 발 환불, 역전)
  - [ADR-0115](ADR-0115-dispute-payout-hold-expired-refund-operator-and-cancel-cooldown.md)(분쟁 보류, 운영자 환불 종료)
  - [ADR-0112](ADR-0112-seller-suspension-stops-sales-and-holds-payouts.md)(단일 보류 계약 `PayoutHoldCheck`)
  - [ADR-0100](ADR-0100-settlement-ledger-guards.md)(V7 균형, 추가 전용)
  - [ADR-0104](ADR-0104-seller-balance-checkpoint-and-bounded-statement-reads.md)(V10 잔액 마감)
  - [ADR-0092](ADR-0092-payout-operator-person-identity-and-maker-checker.md)(지급 운영자 계정, MFA)
- 근거
  - 이슈 [#766](https://github.com/Neo1228/ATLAS/issues/766)
  - 회귀 시험 `ProviderOriginatedMoneyEventIntegrationTest.sellerWonChargebackGoesToOperatorReviewAndOneCreditBackRestoresTheReversedShare`
  - `ExpiredRefundOperatorIntegrationTest.operatorResolutionAndRefundWebhookQueueOnTheRefundOperationRow`
  - `ExpiredRefundOperatorIntegrationTest.refundApplicationHoldsTheRefundOperationRowBeforeTheRefundRequestRow`
  - CI [run 46252568574](https://github.com/Neo1228/ATLAS/actions/runs/46252568574)의 교착, D-198

## 문제

- 세 경계: 차지백 판매자 승소의 운영자 확인 재입금, 운영자 환불 종료와 웹훅의 동일 잠금 순서, 송금 worker 분쟁 보류 판정의 한 문장 필터

## 1. 차지백 판매자 승소 뒤 재입금

### 1.1 문제

- `PAYMENT.CAPTURE.REVERSED`: 판매자 몫을 환불 분개로 차감(ADR-0111)
- 카드사 차지백 판매자 승소: 돈은 반환, 원장 복원 경로 0건
- 신호: 0건
- 차지백 특성: 역전이 먼저 판매자 몫 차감, 분쟁 생성 때 보류할 몫 0건, 분쟁 행 `CLOSED` 시작
- 판매자 승소 결과: 끝난 행 변경 0건
- 재현 환경: main(a9fb4183), PostgreSQL 18.6, 실제 웹훅 경로
- 재현 순서: 전액 역전, 분쟁 생성, `RESOLVED_SELLER_FAVOUR` 해결
- 재현 결과: 판매자 몫은 capture 원화만큼 차감 유지, 분쟁 행 `status = CLOSED`, `review_reason = null`
  - 회귀 시험: `REVIEW` 기대에서 실패

### 1.2 PayPal 문서로 확인한 사실

- 확인 수단: `.omp/scripts/fetch-doc.py`(2026-11-29)
- 웹훅 사건 이름 문서: `.md` 404, 읽기 전용 프록시 사용
- disputes overview: `.md` 원문
- 명세: GitHub 원본

| 확인한 것 | 내용 | 출처 |
|---|---|---|
| 역전 사건 | `PAYMENT.CAPTURE.REVERSED` | [Webhook event names](https://developer.paypal.com/api/rest/webhooks/event-names/) |
| 역전 취소 REST 사건 | 0건 | 같은 문서 |
| 차지백 판매자 승소 | 은행 역전과 PayPal 통지 | [PayPal disputes overview](https://developer.paypal.com/disputes/overview) |
| 분쟁 결과 코드 | `RESOLVED_SELLER_FAVOUR` 등 | [customer_disputes_v1.json](https://raw.githubusercontent.com/paypal/paypal-rest-api-specifications/main/openapi/customer_disputes_v1.json) |
| 분쟁 돈 이동 필드 | `fund_movements[]` | 같은 명세 |
| 예전 IPN 표시 | `payment_status = Canceled_Reversal` | [IPN and PDT variables](https://developer.paypal.com/api/nvp-soap/ipn/IPNandPDTVariables/) |

- 역전 사건 `PAYMENT.CAPTURE.REVERSED`: "PayPal reverses a payment capture."
- 역전 취소 REST 사건: 0건
  - 검색어 1: `CANCEL`, `REVERS`, `RELEAS`
  - 검색어 2: `REINSTAT`, `RETURN`, `ADJUST`
  - 검색 결과: `PAYMENT.CAPTURE.REVERSED`, `PAYMENT.SALE.REVERSED`, `CHECKOUT.PAYMENT-APPROVAL.REVERSED`
    - 그 밖에 구독, 청구서, 주문, 지급 항목 취소
- 차지백 판매자 승소(외부 분쟁) 원문
  "If resolved in the merchant's favor, the bank or card issuer reverses the
  transaction amount."
- 같은 문서의 다음 동작: "Updates dispute status and notifies the merchant."
- 분쟁 결과 코드 5개
  - `RESOLVED_SELLER_FAVOUR`("resolved in the merchant's favor"), `RESOLVED_WITH_PAYOUT`
  - `CANCELED_BY_BUYER`, `NONE`, 폐기 예정 `DENIED`
- 분쟁 돈 이동 필드 `fund_movements[]`: "The movements of fund due to the dispute."
  - `party`: SELLER, BUYER, PAYMENT_PROCESSOR
  - `type`: DEBIT, CREDIT
  - `reason`: `DISPUTE_SETTLEMENT`, `REVERSED_TRANSACTION_FEE` 등
  - `CUSTOMER.DISPUTE.RESOLVED` 웹훅 본문 실림 근거: 명세의 예시와 문장 0건
- 예전 IPN 표시 `payment_status = Canceled_Reversal`
  "A reversal has been canceled. For example, you won a dispute with the
  customer, and the funds for the transaction that was reversed have been
  returned to you."
- ATLAS 수신 경로: IPN 미수신, REST 웹훅(`/v1/notifications/verify-webhook-signature`)만(`git grep -i ipn` 0건)

- 판단: REST 웹훅에 역전 취소와 반환 사건 0건
- 판매자 승소 결과: 돈 반환 가능성 신호
- 미확정 3가지: 어느 역전의 돈인지(같은 capture의 은행 역전 별도 가능), 금액(수수료 처리), 시점
- 결론: 자동 반영 0건, 운영자 검토 이관
- 운영자: PayPal 거래 내역에서 반환 거래 id 확인, 그 id로 재입금

### 1.3 결정

1. 판매자 승소 결과의 검토 개시
   - 대상 결과: `RESOLVED_SELLER_FAVOUR`, `RESOLVED_WITH_PAYOUT`, `CANCELED_BY_BUYER`, `DENIED`
   - 조건: 그 capture의 미복원 역전 1건 이상
   - 동작: 분쟁 행 `REVIEW`(`REVERSAL_CREDIT_BACK_CHECK`)
   - `CLOSED` 시작 차지백 분쟁: 이 결과로만 `REVIEW`
   - 그 밖의 늦은 사건: 끝난 행 부활 0건(ADR-0115 결정 2)
   - `NONE` 제외: 같은 거래의 새 분쟁으로 결정 없이 종료
2. 재입금: 운영자 API 하나
   - 경로: `POST /api/internal/payment/provider-adjustments/{reversalAdjustmentId}/credit-back`
   - 본문: `{"providerTransactionId":"<돌아온 돈의 PayPal 거래 id>"}`
   - 인증: 지급 운영자 경계(계정 JWT, `payout_operator_account`, MFA 세션), `atlas.settlement.payout.operator.enabled`(ADR-0115 2.2절과 동일 경계)
   - 대상: 원장 반영(`POSTED`) 역전만
3. 원장: 역전 분개의 반대 사본(V19)
   - `payment_provider_adjustment`: 재입금 행(`kind = CREDIT_BACK`, `credited_adjustment_id` = 역전 행)
   - `settlement_journal`: 다섯째 모양(`source_order_id` + `source_credit_back_id`)
   - 항목: 역전 환불 분개 항목의 계정, 금액 유지, 차변과 대변 교환
   - 효과: 보류금에서 뺀 몫은 보류금으로, 지급 가능액에서 뺀 몫은 지급 가능액으로 복원, 분개 균형(V7 지연 트리거가 커밋 때 확인)
   - 원래 분개: 변경 0건(V7 추가 전용)
   - 잔액 읽기: 새 항목을 V10 마감 꼬리로 추가
   - 시험: 역전 항목을 마감 아래로 접은 뒤 재입금, 마감 행 + 꼬리 판독 지급 가능액과 보류금이 역전 전과 동일
4. 멱등 키: provider id 하나와 역전 하나
   - 같은 거래 id 재요청: 같은 재입금 반환(`(kind, provider_resource_id)` 유일 인덱스)
   - 409: 다른 역전에 사용한 거래 id, 다른 거래로 복원한 역전(부분 유일 인덱스 `payment_provider_adjustment_credit_back_once`와 코드 검사)
   - 원장 분개: `source_credit_back_id` 유일 인덱스로 1회
   - 트랜잭션: 기록, 감사 행, 원장 반영을 주문 계층 한 트랜잭션으로
   - 잠금 순서: 웹훅과 동일(결제 시도, 그다음 adjustment)
5. capture 남은 금액에서 재입금 차감
   - `refundedTotalsForAttempt`와 분쟁 패소 차감의 "이미 넣은 역전"(`reversedMinorForAttempt`): 재입금 차감 순 역전 사용
   - 반환 capture: 우리 환불 대상 재편입
6. 재입금: 역전 전액
   - 일부 반환: 미수용
   - 그 경우: 운영 가이드 원장 정정 절차(재검토 조건)
7. 감사 행 `PAYMENT_REVERSAL_CREDITED_BACK_BY_OPERATOR`
   - 필드: actor = 운영자 계정 id, payload `credit_back_adjustment_id`, `reversal_adjustment_id`, `attempt_id`
     - `evidence`(거래 id), `amount_won`
   - 정산서: `CREDIT_BACK` 행(양수) 생성, 기간 환불 합(`refundReversalAmountWon`)은 재입금만큼 감소
   - 종료: 미복원 역전 0건이면 그 capture의 `REVERSAL_CREDIT_BACK_CHECK` 검토 `CLOSED`

### 1.4 대안과 기각 이유

| 안 | 근거 | 결정 |
|---|---|---|
| 판매자 승소 결과의 같은 capture 역전 자동 복원 | 역전-분쟁 연결과 반환 금액 근거 0건, 미반환 돈 입금 시 플랫폼 손실 | ✗ 기각 |
| 분쟁 자원 `fund_movements` CREDIT의 자동 재입금 | 웹훅 본문 실림 근거 0건, 부재 시 동작 결정 전 | ✗ 기각 |
| IPN `Canceled_Reversal` 수신 | REST 웹훅과 다른 검증 방식의 예전 경로 신설, 현재 IPN 미수신 | ✗ 기각(재검토 조건) |
| 역전 분개 수정 또는 삭제 | V7 추가 전용 트리거 거절, 감사 이력 소실 | ✗ 기각 |
| 음수 환불 분개 복원 | `gross_amount_won > 0` 제약, 정산서와 원장 점검의 환불 의미 훼손 | ✗ 기각 |
| 검토만 개시, 재입금은 원장 정정 SQL | 균형과 감사 수동 정합, 멱등 0건 | ✗ 기각 |
| 위 1~7 | 회귀 시험의 수정 전 실패, 수정 뒤 통과, 변이 시험 | ✓ 채택 |

- 첫 안의 잠금 순서: 결제 시도 행, 환불 작업, 주문 환불 요청, 주문 행
- 첫 안의 순환 근거: 결제 시도 행 보유 채 공통 첫 잠금 시 같은 주문 capture 재반영(`PAYMENT.CAPTURE.COMPLETED` 중복, 복구 worker)과 새 순환

### 1.5 변이 시험

- 방식: 변이 1개씩 적용, 회귀 시험 실행(실행 기록 미커밋)

| 없앤 것 | 결과 |
|---|---|
| 판매자 승소 + 미복원 역전의 `REVIEW` 분기 | ✓ 잡힘, 분쟁 행 `CLOSED`, 검토 사유 0건(수정 전과 동일) |
| `CLOSED` 시작 차지백 분쟁의 `REVIEW` 이관 갱신 | ✓ 잡힘, 같은 결과 |
| capture 남은 금액 합의 재입금 차감 식 | ✓ 잡힘, 재입금 뒤 우리 환불 거절 |
| 재입금 항목의 차변, 대변 교환 | ✓ 잡힘, 정산서 재입금 행이 10,000원 대신 −10,000원 |
| 같은 거래 id 재요청의 같은 재입금 반환 분기 | ✓ 잡힘, 재요청 409 |
| 역전 하나에 재입금 하나 코드 검사만 | 살아남음, V19 부분 유일 인덱스의 두 번째 행 차단, 409 |
| 코드 검사와 V19 유일 인덱스 모두 | ✓ 잡힘, 다른 거래 id로 같은 역전 2회 재입금(예외 0건) |
| 정산서 capture 갈래의 재입금 분개 제외 | ✓ 잡힘, 재입금이 `ORDER_CAPTURE` 행으로도 출력 |
| 분쟁 보류 필터 문장의 checkout 주인 조건(3절) | ✓ 잡힘, 분쟁 개시 판매자 몫 전부 지급 요청에도 보류 0건 |

- 재입금 뒤 우리 환불 거절 문구: "Refund exceeds the captured payment amount"

## 2. 운영자 `resolve-expired`와 환불 웹훅의 경합

### 2.1 CI에서 난 503

- CI: [run 46252568574](https://github.com/Neo1228/ATLAS/actions/runs/46252568574), `Application tests (2/4)`
- 실패 시험: 50회차 latch `operatorResolutionAndRefundWebhookRacingOnOneRefundPostOnceAndEndInOneState`
- 실패 시점: 8회차, 운영자 응답 503
- 로컬: 50회차 통과
- 503 출처: `GlobalExceptionHandler.capacityUnavailable`의 `PessimisticLockingFailureException` 응답
- 같은 시험 결과 XML 원인: PostgreSQL 교착(40P01)
- 운영자 쪽(롤백됨): `OrderRefundRepository.updatePaymentStatus`의 `UPDATE order_refund_request SET payment_refund_status = ...`
  - 대기 지점: FK 검사의 `payment_refund_operation` 행 `FOR KEY SHARE`
- 웹훅 쪽: 주문 계층 반영 첫 문장 `SELECT refund_id FROM order_refund_request ... FOR UPDATE` 대기

### 2.2 결정적 재현과 수정 전 잠금 순서

- 방식: 시험 전용 연결 3개로 행 보유, 두 경로 단계별 대기(일회성 시험, 미커밋)
- 잠금 문장 출처: `log_statement=all` 서버 로그
- 보유 행 확인: `pgrowlocks`

- 운영자 1단계(`PaymentRefundWorkflow.resolveExpiredRefund`)
  - ① 환불 작업 `FOR UPDATE` → 커밋
  - ② 결제 시도 `FOR NO KEY UPDATE` → 환불 작업 `FOR UPDATE`
    - 이후: 환불 작업 갱신, 복구 job 갱신, 감사 행, 커밋
- 운영자 2단계(`OrderRefundServiceImpl.reconcilePayPalRefund`)
  - ③ 주문 환불 요청 `FOR UPDATE` → 커밋
  - ④ 환불 작업 `FOR UPDATE` → 커밋
  - ⑤ 주문 환불 요청 갱신(작업 연결)
    - 두 번째 갱신: 상태 변경, FK 검사의 주문과 환불 작업 `FOR KEY SHARE`
    - 이어서: 주문 `FOR NO KEY UPDATE`, 재고, 원장
    - 마지막: 환불 작업 `FOR UPDATE`, 복구 job
- 웹훅(짝 있음, 한 트랜잭션)
  - 환불 작업 `FOR UPDATE` → 웹훅 사건
  - 이어서: 환불 작업 갱신, 복구 job 갱신
  - 그다음: 주문 환불 요청 `FOR UPDATE`, ⑤와 같은 순서

- ⑤: 주문 환불 요청, 그다음 환불 작업
- 웹훅: 환불 작업, 그다음 주문 환불 요청
- ⑤의 두 번째 갱신: 키 동일에도 FK 검사, 같은 트랜잭션이 직전 문장에서 그 행 수정
- 이유: 수정한 행 버전이 현재 트랜잭션 소유면 PostgreSQL은 키 비교 없이 FK 검사
  - 출처: REL_18_STABLE [`ri_triggers.c`](https://github.com/postgres/postgres/blob/REL_18_STABLE/src/backend/utils/adt/ri_triggers.c)의 `RI_FKey_fk_upd_check_required`
  - 원문
    "If the original row was inserted by our own transaction, we must fire the
    trigger whether or not the keys are equal"

- 재현 단계

1. 주문 환불 요청 행 보유, 운영자 요청 전송 → 1단계 커밋, 운영자 ③ 대기
2. 환불 작업 행 보유, 1의 행 해제 → 운영자 ③ 완료, ④ 대기
   - 이어서: 주문 환불 요청 행과 복구 job 행 재보유
3. 웹훅 전송 → 웹훅은 환불 작업 행에서 운영자 뒤 대기
4. 환불 작업 행 해제 → 운영자 ④ 완료, ⑤ 첫 갱신 대기
   - 웹훅: 환불 작업 행 보유 채 복구 job 대기
5. 주문 환불 요청 행 해제 → 운영자가 그 행 보유(`No Key Update`)
   - 운영자: 환불 작업 FK 검사에서 웹훅 대기
6. 복구 job 행 해제 → 웹훅의 주문 환불 요청 행 대기, 교착

- `deadlock_timeout` 1초 뒤 운영자 트랜잭션 40P01 롤백, HTTP 503
  - 웹훅: 반영 완료, 분개 1건
- 서버 로그의 두 대기 문장: CI와 동일
- 실제 경합 빈도: 낮음, ④ 완료 뒤 ⑤의 FK 검사 전에 웹훅이 환불 작업 행을 잡아야 성립
  - 측정: 로컬 50회차 0건, CI 50회차 중 1건

### 2.3 결정: 환불 작업 행, 주문 환불 요청 행, 주문 행 순서

1. 주문 계층 반영: 환불 작업 행 선잠금
   - `OrderRefundServiceImpl.finalizeRefund` 대상: 운영자 2단계, 복구 worker, 판매자 환불 마무리, 웹훅 반영
   - 순서: `PaymentService.findRefundOperation`(환불 작업 `FOR UPDATE`), 그다음 주문 환불 요청 행
   - 웹훅: 환불 작업 행 보유 채 같은 트랜잭션 진입, 두 경로 순서 일치
   - 예전 ③, ④, ⑤: 이 트랜잭션 하나로 통합
2. 웹훅 짝짓기: 잠그는 한 문장
   - `PaymentRefundRepository.lockRefundsMatchingEvent`: 그 refund id 작업과 같은 capture의 id 미저장 작업(FAILED 제외)을 `FOR UPDATE`로 동시 잠금
   - 다른 트랜잭션 보유 시: 대기 후 커밋된 새 행으로 조건 재평가(READ COMMITTED)
   - 짝 존재: 짝짓기
   - id 미저장 작업만: 재시도
   - 둘 다 0건: PayPal 쪽 환불로 기록
   - ADR-0111 결정 2 판정 순서: 유지
   - 제거: 잠그지 않은 첫 조회 뒤 결제 시도 잠금 아래 refund id 재조회 문장
3. 운영자 1단계: 환불 작업 행 잠금 뒤 판단, 결제 시도 행 미잠금
   - 이유: 웹훅과의 대기 지점이 환불 작업 행(2의 문장이 운영자가 닫는 작업도 잠금)
   - 결제 시도 잠금: 역할 0건
   - 예전 ①: 제거
   - PayPal 응답 기록(`executeRefundOperation`): 원래 환불 작업 행만 잠금
4. 환불 행 잠금 경로: 결제 시도 행의 주문 행 선행 금지
   - 결제 반영(`OrderServiceImpl.applyPayment`): 주문 행, 그다음 결제 시도 행(`markOwnerApplied`)(2.4 첫 줄)

### 2.4 대안과 기각 이유

| 안 | 근거 | 결정 |
|---|---|---|
| 결제 시도 행을 공통 첫 잠금으로 | 웹훅과 반영의 결제 시도 행 보유 중 주문 행 잠금, `applyPayment`의 주문 행 선잠금과 순환 | ✗ 기각 |
| 반영 순서만 수정, 웹훅 재확인 유지 | CI 교착 해소, 미잠금 첫 조회와 재확인 2회 의존 잔존, 이전 판 재확인 제거에도 50회차 통과 | ✗ 기각 |
| 웹훅의 주문 계층 반영을 결제 트랜잭션 밖으로 | 웹훅 실패 의미(롤백 뒤 PayPal 재전송)의 복구 worker 적용 전환, 순서 정합이면 불필요 | ✗ 기각 |
| 40P01 수신 후 재시도 | 503은 재시도 안전 응답, 교착 자체 잔존 | ✗ 기각 |
| 2.3 | 결정적 재현의 잠금 순서 소멸, 아래 변이 전부 검출 | ✓ 채택 |

- 첫 안의 잠금 순서: 결제 시도 행, 환불 작업, 주문 환불 요청, 주문 행

### 2.5 시험과 변이

- 결정적 시험 2건: 시험 전용 연결로 한 행 보유, 경합 경로를 그 행 앞에 1개씩 대기
- 대기 확인: 그 연결 뒤 대기 연결 수(`pg_blocking_pids`)
- 실패 조건: 대기 전 경로 종료
- 행 해제 후: 먼저 선 경로 우선 진행(PostgreSQL 행 잠금 queue)

- `operatorResolutionAndRefundWebhookQueueOnTheRefundOperationRow`
  - 환불 작업 행 보유
  - id 확인 전 환불, 운영자 대기 뒤 웹훅: 운영자 대기 시점 작업 `UNKNOWN`
  - 행 해제: 운영자 200, 웹훅은 운영자 저장 id로 짝 탐색
  - id 확인 환불, 웹훅 대기 뒤 운영자: 운영자 409, 운영자 종료 감사 행 0건
- `refundApplicationHoldsTheRefundOperationRowBeforeTheRefundRequestRow`
  - 조건: 운영자 1단계만 커밋(CI 교착 시점)
  - 절차: 주문 환불 요청 행 보유, 주문 계층 반영 대기
  - 확인: 반영의 환불 작업 행 보유(다른 연결의 `FOR UPDATE NOWAIT`가 55P03)
  - 웹훅: 환불 작업 행에서 반영 뒤 대기
- 공통 확인: 분개 1건, 판매자 몫 1회 감소, 같은 refund id의 PayPal 쪽 adjustment 0건
  - 작업과 주문 환불: `COMPLETED`
- 50회차 latch 시험: 보조 유지

| 코드 | 결과 |
|---|---|
| 수정 전(0bffb033) | 결정적 시험 2건 실패, 반영의 환불 작업 행 미보유(CI 교착 순서), id 확인 전 웹훅의 대기 0건 |
| 수정 뒤 | 2건 통과, 클래스(7개) 10회 연속 통과, latch 500회차, 다른 스택 load1 12~19 |

- 수정 뒤 시험: 결정적 시험 각 10회, 클래스 10회 연속, latch 500회차
- 방식: 수정 뒤 코드에 변이 1개씩 적용
- 실행: 결정적 시험, ADR-0111 순차 시험 `refundWebhookForOurOwnUnpricedRefundIsNotPostedAsProviderOriginated`
- 실행 기록: 미커밋

| 없앤 것 | 결과 |
|---|---|
| 웹훅 짝짓기 문장의 "같은 capture의 id 미저장 작업" 조건 | ✓ 잡힘, 웹훅의 대기 0건, 순차 시험의 우리 환불 PayPal 쪽 기록 1건 |
| 웹훅의 id 미저장 작업 재시도 분기 | ✓ 잡힘, 순차 시험의 PayPal 쪽 환불 1건(결정적 시험 통과) |
| 운영자의 환불 작업 행 잠금 뒤 판단 | ✓ 잡힘, 웹훅이 먼저 닫은 환불에 운영자 200(기대 409) |
| 주문 계층 반영의 잠금 순서(주문 환불 요청 행 선잠금) | ✓ 잡힘, 반영의 주문 환불 요청 행 대기 중 환불 작업 행 미보유 |

- 이전 판 생존 변이 2건의 종결
  - 웹훅 재확인: 구조에서 제거, 같은 window 재개 변이(첫 줄) 검출
  - 운영자 결제 시도 잠금: 역할 0건으로 제거, 웹훅 대기 잠금 제거 변이(셋째 줄) 검출

## 3. 송금 worker의 진행 중 분쟁 읽기 비용

### 3.1 측정

- 하네스: 일회성(미커밋), 실제 결제 1건 복제
- 데이터: 진행 중 분쟁(`HOLD`) 10건 / 1,000건 / 10,000건
- 대상 호출: 분쟁 1건 보유 다른 판매자의 `PayoutHolds.holdReason`(당시 `DisputePayoutHold.holdReason`)
- 시간: 예열 3회 뒤 9회 중앙값
- 문장 수: `pg_stat_statements`
- 계획: `EXPLAIN (ANALYZE, BUFFERS)`
- 호스트 잠금: `measure-lock.sh`
- 동시 부하: 같은 호스트 다른 에이전트 스택(라벨 컨테이너 8~10개), load1 17~29
- 해석: 시간은 오염 값, 맥락 참고, 결론은 문장 수와 버퍼 수

| 진행 중 분쟁 | 수정 전 주문 조회 문장 수 | 수정 전 중앙값 | 수정 뒤 문장 수(보류 판정 전체) | 수정 뒤 중앙값 | 수정 뒤 주인 거르기 문장의 버퍼 |
|---|---|---|---|---|---|
| 10 | 10 | 113 ms | 7 | 22 ms | 2 |
| 1,000 | 1,000 | 4,305 ms | 7 | 41 ms | 35 |
| 10,000 | 10,000 | 27,720 ms | 7 | 97 ms | 20,001 |

- 수정 전: 분쟁마다 주문 JPA 조회 1회(`findAllByCheckoutIdOrderBySellerIdAsc`)
  - 1회 조회: `purchase_order_checkout_seller_unique` 인덱스 0.04 ms, 버퍼 3
  - 비용 원천: 인덱스가 아니라 분쟁 수만큼의 왕복
- 진행 중 분쟁 읽기(`heldDisputes`): 10,000건에서 실행 14~29 ms, 버퍼 960
  - 측정 데이터: 전 adjustment `HOLD`, 순차 읽기 적합 계획
  - 운영(HOLD 일부): V18 부분 인덱스 `payment_provider_adjustment_dispute_hold` 사용
- 수정 뒤 주인 거르기: 한 문장
  - 10,000건 버퍼 20,001: 분쟁마다 기본 키 또는 `(checkout_id, seller_id)` 인덱스 1회 탐색(일반 계획)
  - 판매자 리터럴 `EXPLAIN`: 판매자 인덱스로 그 판매자 주문만 읽어 버퍼 6

### 3.2 결정

1. `OrderRefundServiceImpl.disputeHoldWon`: 진행 중 분쟁 1회 조회, 주인(주문 또는 checkout) 중 이 판매자 소유는 `OrderRefundRepository.heldWonOwnedBySeller` 한 문장(`unnest` 배열 + `EXISTS` 2개)으로 필터
   - 결과(보류 원화 합, 여러 판매자 checkout은 담긴 판매자 모두 계산): 변경 0건
   - 기존 분쟁 보류 시험: 통과
   - checkout 주인 조건 파괴 변이: 검출(1.5절 표)
2. V19 색인 추가 0건
   - 근거: 각 조회의 인덱스 사용 완료, 증가 항목은 왕복 수
   - 판매자 필터 색인: `payment_provider_adjustment`의 판매자 열 부재(여러 판매자 checkout 분쟁은 판매자 여럿), 생성 불가

## 결과

- 판매자 승소 차지백: `REVIEW`(`REVERSAL_CREDIT_BACK_CHECK`) 표시
  - 운영자 PayPal 거래 id 재입금: 판매자 몫의 역전 전 복원
  - 같은 id 재요청: 같은 결과
  - 다른 id 또는 다른 역전: 409
- 잠금 순서 통일: 운영자 환불 종료, 복구 worker, 판매자 환불 마무리, 웹훅 공통
  - 순서: 환불 작업 행, 주문 환불 요청 행, 주문 행
  - 동시 종료 시 상대 행 보유 대기 0건(CI의 40P01, 503)
  - 결정적 시험 2건: 순서, 분개 1건, 끝 상태 하나 확인
  - 50회차 latch 시험: 그 밖의 엇갈림 확인
- 송금 worker 1회의 분쟁 보류 판정: 진행 중 분쟁 수 무관 7문장
  - 진행 중 분쟁 읽기 1회: 여전히 분쟁 수 비례(10,000건에서 14~29 ms)

## 롤백

- 코드: 이전 jar 복귀 시 V19 열은 nullable이라 읽기와 쓰기 허용
  - 이전 코드: `CREDIT_BACK` 행을 `ProviderAdjustmentKind.valueOf`로 읽기 실패
  - 이전 코드의 adjustment 행 읽기 경로(환불, 역전 id 조회, 분쟁 id 조회, 웹훅 결과 id): 재입금 행 미접촉
  - 이전 정산서 질의: 재입금 분개를 `ORDER_CAPTURE`로 오표시(잔액 계산은 항목 합이라 정합)
  - 되돌린 동안의 재입금: 원장 정정 절차
  - 이미 남긴 재입금 분개: V7 추가 전용, 삭제 0건
- V19: `credited_adjustment_id`, `source_credit_back_id` 열과 유일 인덱스 2개 추가, 분쟁 전용 상태 CHECK 확장
  - `kind`, `owner_xor` 확장 포함
  - `owner_xor` 재생성 시 `settlement_journal` 전체 1회 검사(시간 측정 0건)

## 재검토 조건

- PayPal 문서의 역전 취소 REST 사건 신설 또는 `CUSTOMER.DISPUTE.RESOLVED` 본문 `fund_movements` 실림을 실제 payload로 확인: 그 사건으로 재입금 자동화
- `REVERSAL_CREDIT_BACK_CHECK` 검토 월 5건 초과: IPN `Canceled_Reversal` 수신 또는 PayPal 거래 검색 API 대조 재측정
- 역전 일부 반환 사례 1건 이상 확인: 부분 재입금(금액 증거) 수용
- 환불 작업 행 또는 주문 환불 요청 행 잠금 경로 신설: 2.3 순서를 2.5 방식(시험 연결의 행 보유와 경로 대기)으로 시험
  - 2.3 순서: 환불 작업, 주문 환불 요청, 주문, 결제 시도 행은 주문 행보다 먼저 미보유
  - 40P01 재발 1회 이상: 그 두 문장을 2.2처럼 결정적 재현
- 진행 중 분쟁 10,000건 초과 또는 `heldDisputes` 1회 100 ms 초과: 진행 중 분쟁의 판매자 소유 별도 기록 표 측정

## 검증 상태

- `측정`: 결정적 재현 2건, 클래스 7개 10회 연속 통과, latch 500회차
- `계산`: `owner_xor` 재생성 시 `settlement_journal` 전체 1회 검사
- `설계상 제외`: `settlement_journal` 전체 검사 시간(측정 0건), id 확인 전 웹훅 대기
- `운영 게이트`: 실제 PayPal 역전 취소 payload 확인, 분쟁 10,000건 초과 조건 재측정
