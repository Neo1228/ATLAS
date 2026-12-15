package com.atlas.admission.dto.response;

import com.atlas.admission.model.CampaignStatus;
import com.atlas.admission.model.TicketStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

public final class AdmissionResponse {
    private AdmissionResponse() {
    }

    public record Campaign(UUID campaignId, UUID sellerId, String skuId, CampaignStatus status,
            Duration queueTicketTtl) {
    }

    public record QueueTicket(
            UUID ticketId,
            UUID campaignId,
            UUID sellerId,
            String skuId,
            String buyerRef,
            long sequence,
            TicketStatus status,
            Instant expiresAt,
            boolean checkoutSlotHeld) {
    }

    /**
     * Seller-SKU 범위(Campaign 없음) hot queue ticket과 대기 상태.
     *
     * <p>{@code position}은 1부터 시작하는 대기 순번이고, slot을 이미 쥐었거나 종료된 ticket은 0이다.
     * {@code estimatedWaitSeconds}는 현재 K와 ticket TTL로 계산한 추정이며 확정 시간이 아니다:
     * {@code ceil(position / K) × TTL}. {@code retryAfterSeconds}보다 자주 조회하지 않는 것이 계약이다.
     */
    public record SellerSkuQueueTicket(
            UUID ticketId,
            UUID sellerId,
            String skuId,
            String buyerRef,
            long sequence,
            TicketStatus status,
            Instant expiresAt,
            boolean checkoutSlotHeld,
            long position,
            long waitingAhead,
            long estimatedWaitSeconds,
            long retryAfterSeconds) {
    }

    public record FairnessSnapshot(double worstJainIndex, double maxRepeatShare, double waiterExpiredRatio) {
    }
}
