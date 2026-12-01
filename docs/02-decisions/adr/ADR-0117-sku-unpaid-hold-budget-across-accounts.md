# ADR-0117: 재고가 적은 SKU의 미결제 보유 시간을 SKU마다 재고 대비 예산으로 세고, 넘으면 그 SKU를 결제하지 않고 놓은 계정의 새 hold를 막는다

- 상태: Accepted(사용자 지시 "남은 한계를 근거가 있으면 닫는다, 스스로 고른다"에 따른 에이전트 결정. 기본값 15분, 2시간은 가정)
- 날짜: 2026-11-30
- 관련 결정: [ADR-0113](ADR-0113-buyer-checkout-hold-limits.md) 결정 6(만료 쿨다운), [ADR-0115](ADR-0115-dispute-payout-hold-expired-refund-operator-and-cancel-cooldown.md) 3절(취소 보유 합), [ADR-0088](ADR-0088-admission-tombstone-purge-and-live-ticket-limit.md)(캠페인 대기열 live ticket 상한)
- 근거: 이슈 [#783](https://github.com/Neo1228/ATLAS/issues/783), [EXP-127](../../03-experiments/EXP-127-multi-account-low-stock-hoarding-mitigations.md), 회귀 시험 `CheckoutBuyerHoldLimitIntegrationTest.accountsTakingTurnsCannotKeepALowStockSkuHeldButOtherBuyersStillCan`, D-203

## 문제

ADR-0113 결정 6(만료 쿨다운 30분)과 ADR-0115 3절(취소 보유 합 5분)은 Buyer 식별자마다 따로 건다. 쿨다운(30분) + window(10분) = 40분이므로, 계정 4개가 window 하나씩 돌아가며 재고 전부를 잡고 결제하지 않으면 네 번째 계정이 놓는 순간 첫 계정의 쿨다운이 끝나 다시 잡는다. #750 관측 근거(main, 시간 1/10 축소)에서 일반 구매자는 6분 동안 hold 11번, `INSUFFICIENT_STOCK` 277번이었다. ADR-0113 "결과"는 이것을 식별자 발급 통제 밖의 남은 노출로 두고 캠페인 대기열을 권했다. 로그인은 이미 이메일 확인을 요구하므로(`AccountRepository.findAccount`) 계정 하나의 비용은 이메일 주소 하나다.

## 결정

1. **SKU마다 결제하지 않고 끝난 hold의 보유량을 모든 Buyer에 걸쳐 센다.** 지난 `atlas.checkout-buyer-limit.sku-hold-budget-window`(기본 `PT2H`) 안에 만료(만료 sweep 전 RESERVED 포함)되거나 취소된 checkout이 그 Seller, SKU를 잡은 `수량 × 보유 초`의 합이다. 보유 시간은 만료면 window 끝까지(`checkout_expires_at − created_at`), 취소면 취소 시각까지다.
2. **예산은 재고 대비다.** 합이 `재고 × atlas.checkout-buyer-limit.sku-hold-budget`(기본 `PT15M`) 이상이면 그 SKU는 예산을 넘은 상태다. 재고는 지금 판매 가능 수량(로컬 `inventory_pool.available`, 원격 예약 모드면 이미 조회한 location별 가용 수량 합)과 checkout이 지금 잡은 수량의 합이다. 재고 5개 SKU는 75 재고, 분, 재고 100개 SKU는 1500 재고, 분이라 같은 계정 돌리기도 재고가 많은 SKU에서는 예산에 닿지 않는다.
3. **예산을 넘은 SKU에서는 그 구간 안에 그 SKU의 hold를 결제하지 않고 놓은 Buyer의 새 hold를 409 `CONFLICT`로 막는다.** 놓았다의 계기는 Buyer별 쿨다운과 같다: 만료 한 번, 또는 취소한 hold들의 보유 합이 `cancelled-hold-budget`(5분) 이상. 처음 사는 Buyer와 짧게 취소한 Buyer는 막지 않는다. 확인은 같은 cart 잠금 아래, 재고, 쿠폰을 바꾸기 전에 하고, 같은 Idempotency-Key 재시도는 그보다 먼저 기존 checkout을 돌려준다.
4. **SKU 합은 놓은 Buyer에게만 계산한다.** 새 질의 `findSkusLeftUnpaidSince`(Buyer 범위, 기존 쿨다운 질의와 같은 인덱스)가 비어 있으면 SKU 질의를 돌리지 않으므로 대부분의 checkout은 질의 하나만 더한다. SKU 질의 `findSkuHoldUsage`는 V20 인덱스 `order_item (seller_id, sku_id, order_id)`를 쓰고, order_id가 생성 시각을 앞 48비트에 담은 UUIDv7(`@UuidGenerator VERSION_7`)이라 하한 `구간 시작 − window`에 해당하는 UUID부터 읽어 오래 팔린 SKU의 이력을 읽지 않는다. 이 전제는 기대는 코드(`BuyerHoldLimits.enforceSkuHoldBudget`) 옆에 적었다.
5. **상한 검사를 `BuyerHoldLimits`(service.impl, package-private)로 옮겼다.** `CartCheckoutServiceImpl`이 631줄로 과집중 기준(600줄, 서로 다른 변경 이유)을 넘었고, 상한 검사는 가격 계산, 원격 예약과 변경 이유가 다르다. cart 잠금, transaction 경계는 그대로 `checkoutLocked` 안이다. 기본값은 여전히 `CartCheckoutServiceImpl` 생성자의 `@Value` 한 곳이고(ADR-0113 결정 5), Compose는 같은 값을 `ATLAS_CHECKOUT_BUYER_LIMIT_SKU_HOLD_BUDGET`, `ATLAS_CHECKOUT_BUYER_LIMIT_SKU_HOLD_BUDGET_WINDOW`로 넘긴다.
6. **끄기.** `expired-hold-cooldown=PT0S`면 만료, 취소 쿨다운과 SKU 예산이 모두 꺼진다(한 Buyer로 결제하지 않은 checkout을 반복하는 k6 하네스가 이 값으로 끈다). SKU 예산만 끄려면 `sku-hold-budget-window`를 쿨다운 구간 이하(예: `PT0S`)로 둔다.

## 대안과 기각 이유

같은 하네스(시간 1/10, hoarder 계정 4개 + 일반 구매자 4명, 780초, EXP-127)로 비교했다.

| 안 | 일반 hold / 재고 없음 | hoarder 보유 몫 | 일반 구매자 오차단 | 판단 |
|---|---|---|---|---|
| 현행(main) | 13 / 599 | 0.985 | 0 | ✗ 남은 노출 그대로 |
| (a) 캠페인 대기열(기존 Seller API, slot = 재고 5) | 618 / 0 | 0.793 | 0 | 운영자 도구로 남김: hoarder가 여전히 재고의 80%를 쥐고, Seller가 SKU마다 미리 상품 `ONLINE_STORE` 채널(상품 단위)을 끄고 Campaign을 열어야 하며 구매자 흐름이 대기열, ticket당 1개로 바뀐다. 재고 적은 SKU를 자동으로 대기열로 보내려면 cart checkout이 그 SKU를 거절하고 ticket을 요구하는 새 코드가 필요하다 |
| (b) SKU 미결제 보유 예산 | 404 / 192 | **0.312** | 0 | ✓ 채택 |
| (c) 계정 나이, 이메일 확인 관문 | 측정하지 않음 | — | — | ✗ 이메일 확인은 이미 로그인 조건이라 효과 없음. 계정 나이는 계정을 묵힌 hoarder를 지나보내고 새 정상 구매자를 막는다. order 모듈이 계정 표를 읽어야 한다(시제품만 만들고 측정 예산이 다해 돌리지 않음) |
| (d) 현행 유지 + 탐지 지표 | 현행과 같음 | 0.985 | 0 | ✗ 독점을 그대로 둔다. 탐지는 운영 가이드의 SKU별 질의로 대신한다 |
| Buyer별 쿨다운을 30분에서 2시간으로 늘림 | 측정하지 않음 | (b)와 같은 산술 | — | ✗ 재고가 많은 SKU의 한 번 놓친 Buyer까지 2시간 막는다. (b)는 예산을 넘은 SKU에서만 늘린다 |

## 결과

- 계정 k개로 번갈아 잡는 hoarder의 정상 상태 몫은 약 `k × window / (구간 + window)` = 계정 4개에서 10/130 × 4 ≈ 31%(측정 0.312)다. 재고를 늘 잡으려면 2시간 10분마다 이메일 확인을 마친 계정 13개가 필요하다(현행 4개). 취소를 섞으면 계정마다 약 15분이라 9개다. 그보다 많은 계정을 쓰는 hoarder는 이 결정으로도 막히지 않으며, 그런 SKU는 캠페인 대기열로 옮긴다(운영 가이드)
- 예산을 넘은 SKU에서 한 번 결제하지 않고 놓은 정상 Buyer는 쿨다운 30분 대신 최대 2시간 기다린다. 처음 사는 Buyer와 5분 안쪽으로 짧게 취소한 Buyer는 막히지 않는다(하네스에서 일반 구매자 409 0건)
- 대부분의 checkout은 Buyer 범위 질의 하나가 더 돈다. SKU 질의는 놓은 Buyer에게만 돌고 V20 인덱스의 최근 범위만 읽는다(1백만 행 임시 표에서 309행, 버퍼 314개 대 하한 없을 때 10만 행, 10,063개)
- 409 사유는 응답, 로그로 구분되지 않는다(`GlobalExceptionHandler`가 모든 409에 같은 `code`, `detail`을 주고 내부 문장을 버린다). 현행 운영 가이드의 "응답 메시지로 구분한다"는 틀린 문장이라 바로잡았다

## 롤백

- `atlas.checkout-buyer-limit.sku-hold-budget-window=PT0S`면 예산 검사가 꺼지고 ADR-0113, ADR-0115의 Buyer별 쿨다운만 남는다. V20 인덱스는 남겨도 된다. 이전 jar로 다시 배포해도 된다

## 재검토 조건

- SKU 예산 409 민원이 생기면: 구간을 줄이거나 예산을 늘린다
- 운영 가이드의 SKU별 질의에서 재고가 많은 SKU가 15 재고, 분을 넘으면: 예산이 정상 이탈까지 막는지 보고 값을 잰다
- 2시간 10분마다 계정 13개 이상으로 독점하는 SKU가 보이면: 그 SKU를 캠페인 대기열로 옮기거나, 재고가 적은 SKU를 자동으로 대기열로 보내는 코드를 잰다
- 원격 예약 모드에서 location 조회 실패로 판매 가능 수량이 0으로 잡히면 재고가 작게 계산돼 예산이 빨리 걸린다. 그런 거절이 보이면 재고 계산을 바꾼다
