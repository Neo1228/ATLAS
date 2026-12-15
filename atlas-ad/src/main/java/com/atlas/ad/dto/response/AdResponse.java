package com.atlas.ad.dto.response;

import com.atlas.ad.model.AdCampaignStatus;
import com.atlas.ad.model.AdPacing;
import com.atlas.ad.model.AdReservationStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public final class AdResponse {
    private AdResponse() {
    }

    public record Campaign(String campaignId, String sellerId, String name, AdCampaignStatus status,
            long dailyBudgetWon, String bidCpm, Instant startsAt, Instant endsAt,
            List<String> siteIds, List<Integer> widths, List<Integer> heights, AdPacing pacing,
            int frequencyCapLimit, int frequencyCapWindowSeconds) {
    }

    public record Creative(String creativeId, String campaignId, String name, String headline, String imageUrl,
            String landingSkuId, String productId, int width, int height, String status) {
    }

    public record OpenRtbBid(String id, List<SeatBid> seatbid, String cur, String bidid) {
        public record SeatBid(List<Bid> bid, String seat) {
        }

        public record Bid(String id, String impid, BigDecimal price, String adid, String crid, String cid,
                String adm, int w, int h) {
        }
    }

    public record BidOutcome(String bidId, String campaignId, String reservationStatus, long reservedMicros) {
    }

    public record EventResult(String eventId, String type, boolean duplicate, boolean charged, long chargedMicros) {
    }

    public record Stats(String campaignId, String date, long impressions, long clicks, long conversions,
            long spendMicros, long conversionValueMicros, BigDecimal roas) {
    }

    public record LedgerEntry(String entryId, String bidId, String eventId, String type, long amountMicros,
            Instant createdAt) {
    }

    public record Reservation(String bidId, String campaignId, AdReservationStatus status, long amountMicros,
            Instant expiresAt) {
    }

    public record Reconciliation(String campaignId, String date, long spentMicros, long chargeLedgerMicros,
            long reservedMicros, long activeReservationMicros, boolean matched) {
    }
}
