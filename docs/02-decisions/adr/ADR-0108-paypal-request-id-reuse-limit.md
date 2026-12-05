# ADR-0108: PayPal 환불 요청 id 재사용 상한 30일

- 상태: Accepted(에이전트 결정, 30일 값은 가정, 재검토 조건은 아래 절)
- 날짜: 2026-11-28
- 관련 결정: [ADR-0106](ADR-0106-payment-recovery-retry-budget-and-distributed-candidates.md)(결제 복구 24시간 window), [ADR-0107](ADR-0107-multi-instance-shared-state-guards.md)(다중 인스턴스 중복 호출은 PayPal 멱등이 흡수)
- 근거: [EXP-119](../../03-experiments/EXP-119-paypal-request-id-retention.md), 이슈 [#735](https://github.com/Neo1228/ATLAS/issues/735)

## 문제

- 결제 시도: PayPal 요청 id 4개(주문 생성, authorize, capture, void)를 한 번 생성(`PaymentServiceImpl.java:753-756`)
- 환불 작업: 요청 id 1개 생성(`PaymentRefundWorkflow.java:181-183`)
- 재시도: 모두 같은 id 재전송
- PayPal: id를 정해진 기간만 기억
- 문서 공백 1: 보관 기간 경과 뒤 같은 id 재전송의 이중 지급 엔드포인트 여부
- 문서 공백 2: 그런 늦은 재전송 경로의 여부

## PayPal 문서상 보관 기간과 응답 (2026-11-28 확인)

| 엔드포인트(ATLAS 호출) | 보관 기간 | 기간 경과 뒤 문서상 응답 | 이중 지급 |
|---|---|---|---|
| `POST /v2/checkout/orders`(주문 생성) | 6시간, 계정 관리자 요청 시 최대 72시간 | 문서 미기재, 새 주문 취급 | ✗ 구매자 승인 전 돈 이동 0건 |
| `POST /v2/checkout/orders/{id}/authorize` | 6시간 문장(2.32) | `ORDER_ALREADY_AUTHORIZED` | ✗ 주문당 authorization 1개 |
| `POST /v2/checkout/orders/{id}/capture` | 6시간 문장(2.32) | `ORDER_ALREADY_CAPTURED` | ✓ 미해당, `intent=AUTHORIZE` |
| `POST /v2/payments/authorizations/{id}/capture` | 문서 값 미기재(스키마 2.12) | `AUTHORIZATION_ALREADY_CAPTURED` | ✗ 전액 `final_capture: true` |
| `POST /v2/payments/authorizations/{id}/void` | 문서 값 미기재 | `PREVIOUSLY_VOIDED`, `PREVIOUSLY_CAPTURED` | ✗ void 돈 이동 0건 |
| `POST /v2/payments/captures/{id}/refund` | 45일 | 문서 미기재, 잔액 부족 시 거절 | ✓ 부분 환불이 새 환불(EXP-119 H1 3/3) |

- 문서 원문(2026-11-28 확인, 인용 부호 안 그대로)

```text
주문 생성(2.32): "The server stores keys for 6 hours. The API callers can request the times to up to 72 hours by speaking to their Account Manager."
개발자 사이트 2.36: "A unique ID identifying the request header for idempotency purposes."
authorize: "Order already authorized.If 'intent=AUTHORIZE' only one authorization per order is allowed."
authorization capture: "If `final_capture` is set to to `true`, additional captures are not possible against the authorization."
refund: "The user can make the call again with the same ID in the `PayPal-Request-Id` header for up to 45 days."
공통 1: "You can retry idempotent calls that fail with network timeouts or HTTP `5xx` status codes for as long as the server stores the ID."
공통 2: "when you omit the `PayPal-Request-Id` header from a request, PayPal duplicates the request."
```

- 주문 생성: PayPal GitHub OpenAPI `checkout_orders_v2.json` 2.32에 6시간 문장
  - 개발자 사이트 현행 스키마 2.36과 페이지: 위 문장 0건, "A unique ID ..." 문장만
- authorize: 주문당 authorization 1개, ATLAS는 주문 조회 `APPROVED`일 때만 전송(`PayPalPaymentProvider.java` `createOrAuthorize`)
- capture(주문): ATLAS는 `intent=AUTHORIZE`라 이 엔드포인트 호출 0건
- authorization capture: ATLAS는 전액에 `final_capture: true` 전송(`PayPalRestClient.java:121-130`)
- void: 돈 이동 0건, `PREVIOUSLY_VOIDED`는 완료로 간주
- refund: 남은 환불 가능 금액 부족 시 `REFUND_AMOUNT_EXCEEDED`, `CAPTURE_FULLY_REFUNDED`로 거절
  - ATLAS는 금액 명시 전송이라 부분 환불이 남은 금액 안에서 새 환불 성립(EXP-119 H1, 키를 잊는 stub에서 3/3)
- 공통: 출처 [Idempotency](https://developer.paypal.com/api/rest/reference/idempotency/), 2026-08-11 갱신
- 키 만료 뒤 "헤더를 빼고 보낸 요청" 취급 문장: 0건
  - 이 ADR: 그런 취급 가능성을 보수적으로 반영
- 실제 PayPal 45일 뒤 재전송: 미재현(sandbox 45일 대기 필요)
- 출처: [API requests](https://developer.paypal.com/api/rest/requests/#paypal-request-id), [Idempotency](https://developer.paypal.com/api/rest/reference/idempotency/), [Orders v2 schema](https://developer.paypal.com/api/orders/v2/schema.json), [Payments v2 schema](https://developer.paypal.com/api/payments/v2/schema.json)
- 출처: [Orders v2 OpenAPI(GitHub)](https://github.com/paypal/paypal-rest-api-specifications/blob/main/openapi/checkout_orders_v2.json), [Orders v2 error messages](https://developer.paypal.com/api/orders/v2/error-messages), [orders-create](https://developer.paypal.com/api/orders/v2/orders-create/)
- 출처: [authorizations-capture](https://developer.paypal.com/api/payments/v2/authorizations-capture/), [authorizations-void](https://developer.paypal.com/api/payments/v2/authorizations-void/), [captures-refund](https://developer.paypal.com/api/payments/v2/captures-refund/)

## 같은 id 재전송 경로와 최대 나이

| 경로 | 재전송 POST | file:line | 같은 id 최대 나이 |
|---|---|---|---|
| 결제 복구 worker | 주문 생성, authorize, capture, void | `PaymentRecoveryWorker.java:74-78`(202회, `PT24H`), `:232`, `:256`, `:258` | window 24시간, 재큐로 상한 소멸 |
| 구매자 복귀, reconcile, 취소 void | authorize, capture, void | `PaymentServiceImpl.java:164-199`, `:201-265`, `:329` | 상한 0건 |
| 같은 멱등 키 환불 재요청 | refund | `OrderRefundServiceImpl.java:150-155`, `PaymentRefundWorkflow.java:140-150` | 수정 전 0건, 수정 뒤 30일 |
| 환불 복구 worker | refund | `PaymentRecoveryWorker.java:265-277`(`:273`) | 수정 전 0건(재큐), 수정 뒤 30일 |
| PayPal 웹훅 | 상태 반영만 | `PaymentWebhookProcessor.java:126-160` | 미해당 |

- 결제 복구 worker: 주문 생성, authorize, capture, void 재전송
  - 호출: `PaymentRecoveryWorker.java:74-78`(202회 `PT24H`), `:232`, `:256`, `:258`
  - window 검사: `PaymentRecoveryRepository.java:263`
- 구매자 복귀, 클라이언트 reconcile, 취소 void: authorize/capture/void
  - 호출: `PaymentServiceImpl.java:164-199`, `:201-265`, `:329`, 공통 `performPhase` `:622-650`
  - 복구 job 상태: 미참조
- 같은 멱등 키 환불 재요청(판매자 환불, 반품 검수): refund
  - 호출: `OrderRefundServiceImpl.java:150-155`, `PaymentRefundWorkflow.java:140-150` → `:206-217`
  - 상한: 수정 전 0건, 수정 뒤 30일
- 환불 복구 worker: refund
  - 호출: `PaymentRecoveryWorker.java:265-277`(`:273`)
  - 상한: 수정 전 0건(재큐), 수정 뒤 30일
- PayPal 웹훅: 상태 반영만(`PaymentWebhookProcessor.java:126-160`), 상한 미해당
- window 구조: window 하나 24시간
  - 재시작: 운영자 재큐(`PaymentRecoveryRepository.java:410-441`, 최대 3회 `PaymentRecoveryOperatorService.java:22`), 구매자 복귀(`PaymentRecoveryRepository.java:73-90`)
  - 재큐 시점 상한 부재 → 절대 나이 상한 부재
- 이중 지급 엔드포인트(refund)의 상한 없는 경로: 2개

## 결정

1. **`PayPalPaymentProvider.refund`: 첫 요청 30일 경과 시 호출 0건.** 기준은 환불 작업 첫 요청 시각(`payment_refund_operation.created_at`), 상한은 `REFUND_REQUEST_ID_REUSE_LIMIT`
   - 결과: PayPal 호출 없이 결과 불명(`UNKNOWN`) 반환
   - 작업 상태: 유지(`updateResult`의 `COALESCE`)
   - 복구 worker: window 끝에 `NEEDS_REVIEW` 전환
   - 운영자: PayPal에서 capture 환불 확인(운영 가이드)
2. **보관 기간과 상한은 PayPal 어댑터 한 곳에 배치**
   - 환불 workflow: 첫 요청 시각만 전달(`PaymentRefundRequest.firstRequestedAt`)
3. **결제 시도 POST(주문 생성, authorize, capture, void): 상한 0건**
   - 근거: 위 표의 문서상 응답이 돈을 두 번 움직이지 않는 구조
   - capture: `final_capture: true` 전송

## 대안과 기각 이유

- 재전송 전 PayPal 환불 목록 조회: 주문 조회(`GET /v2/checkout/orders/{id}`) 환불 목록에 대조 식별자 0건
  - ATLAS: 환불에 `invoice_id`, `custom_id` 미전송
  - 같은 금액 부분 환불 2건: 구분 불가
  - 판정: ✗ 기각, 환불에 작업 id 탑재 시 재측정
- 상한 44일(45일 근접): 문서의 45일 기산점(첫 요청, 마지막 요청) 미기재 → ✗ 기각
- 상한 24시간(복구 window 동일): 정상 재요청 기간(판매자 재시도, 재큐 3회) 차단 → ✗ 기각
- 문서 기재만: H1 3/3 재현 → ✗ 기각

## 결과

- 첫 요청 뒤 30일 경과 결과 불명 환불: 자동 종료 0건
  - 노출: `NEEDS_REVIEW` 환불 job, WARN 로그 "PayPal refund was not resent"
  - 운영자 확인: PayPal 대시보드 → `POST /api/internal/payment/refunds/{id}/resolve-expired`
  - 종료 방식: 완료(PayPal refund id) 또는 실패('없음')
  - 근거: [ADR-0115](ADR-0115-dispute-payout-hold-expired-refund-operator-and-cancel-cooldown.md) 2절, 초기에는 API 0건으로 수동 대응
  - 이전 동작: 같은 키 재전송의 자동 종료, 45일 뒤 이중 환불 위험과 교환
- 30일 안 재시도: 같은 키 재전송 유지(EXP-119 H3)
- JVM 간 중복 capture(EXP-118: 요청 id 100개에 110~126건): 원 요청 진행 중 같은 키 전송
  - 나이: 보관 기간 미만
  - capture: `final_capture: true`라 이 결정과 무관(ADR-0107 "PayPal 멱등 의존" 절)

## 롤백

- 스키마 변경: 0건
- 이전 jar 복귀: 30일 경과 결과 불명 환불을 같은 키로 재전송

## 재검토 조건

- PayPal 문서의 결제 API 보관 기간 변경·기재(refund 45일, Orders v2 6시간(GitHub 2.32)): 표와 상한 재정합
- 환불 요청에 작업 식별자(`invoice_id`, `custom_id`) 탑재: 30일 뒤에도 조회 대조 가능 → 거절 대신 조회 후 결정 재측정
- 30일 경과 `NEEDS_REVIEW` 환불 월 1건 초과: 운영자 부담 증가 → 위 식별자안 앞당김
- capture를 `final_capture: false`나 부분 금액으로 전송: capture도 이중 지급 엔드포인트 → 같은 상한 적용

## 검증 상태

- `측정`: EXP-119 H1 3/3, 잔액 부족 stub에서 부분 환불이 새 환불로 성립
- `계산`: 상한 30일, 문서 45일보다 짧게 설정하고 첫 요청 시각 기준
- `가정`: 보관 기간 경과 뒤 헤더 생략 요청의 이중 지급 취급, 문서 문장 0건
- `설계상 제외`: 실제 PayPal 45일 대기 재전송, Sandbox 대기로 범위 밖
- `운영 게이트`: 30일 경과 `NEEDS_REVIEW` 환불, 운영자 PayPal 대조와 종료 API
