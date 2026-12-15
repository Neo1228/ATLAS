# ADR-0113: Buyer 미결 checkout 1건과 50개 상한

- 상태: Accepted(기본값 50은 가정)
  - 요청: "Buyer, cart당 미결 checkout 1건, 설정 가능한 Buyer 예약 수량 상한"
  - 결정 주체: 에이전트
- 날짜: 2026-11-28
- 관련 결정: [ADR-0084](ADR-0084-checkout-ttl-authorize-slo-and-load-contract.md)(checkout window 10분), [ADR-0088](ADR-0088-admission-tombstone-purge-and-live-ticket-limit.md)(캠페인 대기열의 live ticket 상한)
- 근거: 이슈 [#739](https://github.com/Neo1228/ATLAS/issues/739), 회귀 시험 `CheckoutBuyerHoldLimitIntegrationTest`, `RemoteReservationCheckoutIntegrationTest.pendingRemoteCheckoutBlocksASecondCheckoutOfTheSameCartWithANewKey`

## 문제

- 원래 제목: Buyer 1명의 미결 checkout 1건, 예약 수량 합 50개 상한, 서버의 cart 잠금 아래 확인
- 원래 유일성: `(buyer_ref, idempotency_key)`뿐(`V1__baseline.sql` `buyer_checkout_key_unique`)
- 결함 2건의 출처: 이 제약의 공백
- 재현: 수정 전 코드에서 시험 2건 모두 재현

1. **원격 예약 모드의 중복 checkout**
   - 원격 예약: workflow가 RESERVED가 될 때까지 cart 미정리(`CheckoutFinalizationServiceImpl`)
   - 재현: RESERVATION_PENDING 중 새 Idempotency-Key로 재checkout
   - 결과: 같은 cart의 두 번째 checkout과 원격 예약 생성
   - 결제 시: 같은 물건 2회 구매
2. **재고 독점**
   - cart 수량과 checkout 상한: 미적용
   - 재현: 재고 5개 SKU를 Buyer 1명이 5개 담아 checkout
   - 결과: checkout window(10분) 동안 다른 Buyer는 재고 없음 응답
   - 반복: 만료 뒤 같은 동작의 무한 반복 여지
   - ONLINE_STORE 채널: 캠페인 대기열(ADR-0088 live ticket 상한)과 달리 Buyer별 제한 0건

## 결정

1. **미결 checkout 상한(`atlas.checkout-buyer-limit.open-checkouts`, 기본 1)**
   - 미결 기준: 재고를 잡고 있는 checkout
   - 항상 계산하는 상태
     - RESERVATION_PENDING, PAYMENT_PENDING, PAYMENT_UNKNOWN
     - INVENTORY_CLAIM_PENDING, CANCEL_PENDING
   - RESERVED: child order의 checkout window가 남은 것만 계산
     - 근거: 지난 것은 만료 sweep 전이라도 결제 불가
   - 상한 도달: 409 `CONFLICT` 거절
   - 해제: 열린 checkout의 결제나 취소 뒤 재checkout 허용
2. **예약 수량 상한(`atlas.checkout-buyer-limit.reserved-units`, 기본 50)**
   - 계산: 미결 checkout들의 예약 수량 합 + 이번 cart 수량
   - 초과: 400 `INVALID_REQUEST` 거절
   - 거절 시점: 재고, 쿠폰, cart 변경 전
3. **같은 Idempotency-Key 재시도: 상한 검사보다 우선**
   - 기존 checkout 반환 분기: 상한 검사 앞
   - 효과: 응답을 잃은 클라이언트의 재시도 무차단
4. **원자성 근거: Buyer cart 행 잠금**
   - 확인(`BuyerCheckoutRepository.findOpenHold`)과 생성: `carts.lockForCheckout`의 `SELECT ... FOR UPDATE` 아래 같은 transaction
   - 효과: 같은 Buyer의 cart checkout 직렬화
   - 전제 기재 위치: 기대는 코드(`CartCheckoutServiceImpl.HoldLimits.enforce`, ADR-0117에서 `CartCheckoutServiceImpl`에서 분리) 옆
   - 스키마 변경: 0건
5. **기본값 위치: `CartCheckoutServiceImpl` 생성자의 `@Value` 한 곳**
   - 근거: 시험용 `application.yml`이 운영 파일을 가리킴
   - 방식: `atlas.checkout-window`처럼 코드 기본값 사용
   - Compose: Spring 환경 변수 규칙의 이름으로 같은 값 전달
   - 환경 변수: `ATLAS_CHECKOUT_BUYER_LIMIT_OPEN_CHECKOUTS`, `ATLAS_CHECKOUT_BUYER_LIMIT_RESERVED_UNITS`, `ATLAS_CHECKOUT_BUYER_LIMIT_EXPIRED_HOLD_COOLDOWN`
   - k6 하네스(`buyer-checkout.js`, `coupon-redemption.js`): 운영 가이드대로 두 값 상향 후 실행
     - 대상: 한 Buyer로 결제하지 않은 checkout 반복 생성
6. **만료된 hold의 SKU 재checkout 쿨다운(`atlas.checkout-buyer-limit.expired-hold-cooldown`, 기본 30분)**
   - 배경: 수량 합 상한(50)만으로는 재고 50개 이하 SKU의 통째 잡기와 재잡기 반복 차단 불가
   - 거절 조건
     - 결제 없이 window(10분)를 넘긴 checkout(만료 sweep 전 RESERVED, EXPIRED)
     - 지난 30분 안 만료
     - 이번 cart와 같은 SKU
   - 거절 응답: 409 `CONFLICT`
   - 효과: 한 Buyer의 같은 SKU 점유는 40분 중 최대 10분, 그 사이 다른 Buyer 구매 시간 확보
   - 회귀 시험: `buyerWhoLetAWholeStockHoldExpireCannotImmediatelyHoldItAgain`, 운영 기본값으로 실행

### 환불 합(capture 남은 금액)

1. **capture 남은 금액의 단일 계산: `PaymentRefundRepository.refundedTotalsForAttempt`**
   - 구성
     - 실패하지 않은 우리 환불(`payment_refund_operation`)
     - 원장 차감 대상 provider 발 환불
     - 역전(`payment_provider_adjustment`, POSTING, POSTED)의 원화와 센트 합
   - consumer: 우리 환불(`PaymentRefunds`), provider 사건 기록(`ProviderAdjustmentRecorder`)
   - 이전 결함: 우리 환불이 우리 operation만 계산
     - 결과: 대시보드 환불, 역전 뒤 우리 환불의 남은 capture 초과 요청
   - 회귀 시험: `ProviderOriginatedMoneyEventIntegrationTest.ourRefundDashboardRefundAndReversalShareOneRemainingCapture`
     - 수정 전: 실패
     - 변이 2건: 한 경로가 다른 쪽 합을 빼지 않으면 둘 다 실패
2. **환산 방향 2개: 사건의 기준 통화를 따름**
   - 우리 환불: 운영자가 원화로 결정, 센트는 누적 원화 HALF_UP 값에서 이미 보낸 센트를 뺌
     - 근거: ADR-0030, 캡처 센트도 같은 반올림이라 전액 환불 합이 캡처와 동일
   - provider 사건: PayPal이 센트로 결정, 원화는 capture 비율로 내림
     - 근거: 판매자 차감이 실제보다 커지지 않게
   - 마지막 사건: 남은 센트 전부를 받아 남은 원화 전부로 1원 미만 차이 보정
   - 단일 방향 통일 시: 한쪽 사건의 기준 금액이 바뀌어 PayPal 금액이나 운영자 결정 원화와 불일치

## 대안과 기각 이유

| 안 | 근거 | 결정 |
|---|---|---|
| 부분 unique 인덱스 `buyer_checkout(buyer_ref) WHERE state IN (...)` | `RESERVED` 만료는 `child order` 시각이라 조건 불가, `sweep` 전 행이 Buyer 차단, 중복 시 migration 실패, 상한 설정 불가 | ✗ 기각 |
| RESERVATION_PENDING만 차단(결함 1의 최소 수정) | 결함 2(독점) 차단 실패 | ✗ 기각 |
| cart 수량 상한(cart 담기에서 거절) | 예약은 checkout에서 발생, cart만 막으면 합산 불가, checkout 상한이 서버에서 수량 보장 | ✗ 기각 |
| SKU별 수량 상한 | 상품마다 값 필요, catalog 스키마와 Seller 설정 증가, 요청 범위(Buyer 예약 상한) 초과 | ✗ 기각 |
| checkout 요청 속도 제한 | 독점은 요청 수가 아닌 잡은 수량의 문제, 속도 제한은 인프라(게이트웨이) 몫 | ✗ 기각 |
| Buyer별 SKU 몫 상한(팔리지 않은 재고의 50%, 최소 1개) | 재고 2~3개 전량 구매의 정상 시험 14건 400, 재고 1개 SKU 반복 독점도 차단 실패 | ✗ 기각 |
| 위 1~6 채택 | 회귀 시험 3건, 수정 전 실패와 수정 뒤 통과 | ✓ 채택 |

## 결과

- Buyer 1명: 동시 열린 checkout 1건
  - 미결 checkout 존재 시: window(10분) 만료나 취소까지 새 checkout 409
- 한 Buyer의 동시 점유 재고: 기본 50개 이하
  - 상한보다 적은 재고 SKU: 한 Buyer의 전량 점유 여지
  - 대응: 상한 하향 또는 캠페인 대기열(ADR-0088)
- 결제 없이 만료시킨 Buyer: 같은 SKU 30분 재점유 불가(결정 6)
- 남은 노출
  - 취소: 처음 쿨다운 미포함
    - 이유: window 끝 직전 취소 반복 시 계속 점유
    - 보완 조치: [ADR-0115](ADR-0115-dispute-payout-hold-expired-refund-operator-and-cancel-cooldown.md) 3절이 취소한 hold의 보유 시간 합(30분 안 5분 이상)을 같은 쿨다운에 포함
  - Buyer 식별자 다중 사용: 식별자마다 별도 점유
    - 식별자 발급 통제: 이 결정 범위 밖
- SKU 보호: 캠페인 대기열(ADR-0088)
- 비용: checkout마다 미결 checkout 계산 질의 1회 추가
  - 사용 인덱스: `buyer_checkout_key_unique(buyer_ref, ...)`, `purchase_order_checkout_seller_unique(checkout_id, ...)`, `order_item_order_sku_unique(order_id, ...)`

## 롤백

- 스키마 변경: 0건
- 검사 비활성: 두 환경 변수 대폭 상향, 코드 rollback 불필요
- 이전 jar 재배포: 허용
- 되돌린 동안: 위 두 결함 재발

## 재검토 조건

- 409(미결 checkout) 거절이 하루 checkout 시도의 1% 초과 또는 "이전 checkout 때문에 주문할 수 없다" 민원 발생 시
  - 재검토: 미결 상한 2 이상 상향, 새 checkout이 이전 RESERVED checkout을 자동 취소하는 안 측정
- 409(만료 쿨다운) 민원 발생 시
  - 재검토: 쿨다운 축소 또는 `PT0S`로 해제
  - 취소 반복 독점: ADR-0115 3절의 취소 보유 시간 합으로 대응
- 400(수량 상한) 거절이 대량 구매 Buyer에서 발생 시
  - 재검토: 기본값 50 상향 또는 Buyer 등급별 상한 측정
- cart를 거치지 않는 BuyerCheckout 생성 경로 등장 시
  - 이유: 결정 4의 잠금 전제 붕괴
  - 재검토: 그 경로에도 같은 잠금 적용 또는 DB 제약 재측정

## 정정

- 정정: 구 `CartCheckoutServiceImpl.enforceCartCheckoutServiceImpl.HoldLimits`는 현재 `CartCheckoutServiceImpl.HoldLimits.enforce`
