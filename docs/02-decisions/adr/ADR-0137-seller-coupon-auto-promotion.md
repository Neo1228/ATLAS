# ADR-0137: seller coupon 자동 promotion

- 상태: Accepted
- 날짜: 2026-12-07
- 관련:
  - [ADR-0038](ADR-0038-seller-coupon-redemption-cap.md)
  - [Issue #1076](https://github.com/Neo1228/ATLAS/issues/1076)

## 배경

- 기존 seller coupon의 buyer code 직접 선택 방식
- 자동 할인, 최소 금액, SKU 범위, 우선순위 필드 부재
- promotion 전용 table의 coupon redemption, 한도, 감사 흐름 중복 위험

## 결정

**기존 `seller_coupon`을 자동 promotion까지 확장한다. 별도 promotion table은 만들지 않는다.**

1. `min_order_amount_won` 기본 0
2. `sku_id` nullable, null이면 Seller 전체 cart, 값이 있으면 그 SKU line만 대상
3. `priority` 0~1000, 높을수록 우선
4. `auto_apply` true인 coupon만 buyer code 없이 선택
5. buyer code coupon이 있으면 자동 coupon보다 우선
6. 자동 선택 순서: priority desc, discount desc
7. 적용 조건: active, starts_at <= now < ends_at, subtotal >= min, SKU 범위 일치, discount < eligible subtotal
8. sale price SKU와 자동 coupon은 양립 불가: 자동 coupon을 건너뛰고 explicit coupon만 CONFLICT
9. redemption, 한도, purchase_order snapshot은 기존 coupon 경로 재사용

## 결과

- coupon과 promotion이 하나의 redemption·감사 모델을 공유
- 자동 할인의 purchase_order coupon snapshot 기록
- SKU 범위 coupon의 할인은 해당 SKU line에만 배분
- 기존 explicit coupon API와 동작은 유지

## 검증

- `SellerCouponRedemptionIntegrationTest.autoApplyCouponDiscountsCheckoutWithoutABuyerCode`
- explicit coupon 기존 integration test
- `./gradlew check`

## 남은 범위

- 정률 할인, stacking, priority tie-breaker의 운영 정책
- promotion usage limit 별도 예산
- buyer group별 promotion
