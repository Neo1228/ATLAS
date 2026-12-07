package com.atlas.catalog.service;

import com.atlas.catalog.dto.response.CatalogResponse;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface SellerCouponService {
    CatalogResponse.SellerCoupon create(UUID sellerId, String code, long discountAmountWon,
                                Instant startsAt, Instant endsAt, Long maxRedemptions);

    CatalogResponse.SellerCoupon create(UUID sellerId, String code, long discountAmountWon,
            Instant startsAt, Instant endsAt, Long maxRedemptions, long minOrderAmountWon,
            String skuId, int priority, boolean autoApply);

    /** seller의 cart 금액·SKU에 적용 가능한 auto promotion 중 우선순위가 가장 높은 하나. */
    Optional<CatalogResponse.SellerCoupon> findBestAutoApply(
            UUID sellerId, long subtotalWon, List<String> skuIds, Instant at);

    CatalogResponse.SellerCoupon findActive(UUID sellerId, String code, Instant at);
    CatalogResponse.SellerCoupon find(UUID sellerId, String code);

    CatalogResponse.SellerCoupon deactivate(UUID sellerId, String code);

    void reserveRedemption(UUID sellerId, UUID couponId, UUID orderId, Instant at);
    void redeemRedemption(UUID sellerId, UUID couponId, UUID orderId, Instant at);
    void releaseRedemption(UUID sellerId, UUID couponId, UUID orderId, Instant at);
}
