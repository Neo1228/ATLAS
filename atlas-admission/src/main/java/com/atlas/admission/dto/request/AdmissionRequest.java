package com.atlas.admission.dto.request;

import java.time.Duration;
import java.util.UUID;

public final class AdmissionRequest {
    private AdmissionRequest() {
    }

    public record ConfigureSellerSkuPolicy(
            UUID sellerId,
            String skuId,
            Integer maxActiveCheckouts) {
    }

    public record CreateCampaign(UUID sellerId, String skuId, Duration queueTicketTtl) {
    }

    /** 판매자가 Seller-SKU를 핫으로 표시한다. policy가 이미 있어야 한다(ADR-0124). */
    public record MarkHotSku(boolean hotSku) {
    }

    /** Campaign 없이 Seller-SKU 범위로 대기열에 들어간다. */
    public record JoinSellerSkuQueue(
            UUID sellerId,
            String skuId,
            String buyerRef,
            String idempotencyKey) {
    }

    public record JoinQueue(
            UUID campaignId,
            String skuId,
            String buyerRef,
            String idempotencyKey) {
    }
}
