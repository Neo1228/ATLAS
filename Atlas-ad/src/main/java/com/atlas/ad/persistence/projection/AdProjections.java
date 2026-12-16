package com.atlas.ad.persistence.projection;

import com.atlas.ad.model.AdCampaignStatus;
import com.atlas.ad.model.AdCreativeStatus;
import com.atlas.ad.model.AdEventType;
import com.atlas.ad.model.AdLedgerEntryType;
import com.atlas.ad.model.AdPacing;
import com.atlas.ad.model.AdReservationStatus;
import java.time.Instant;
import java.util.UUID;

public final class AdProjections {
    private AdProjections() {
    }

    public record AdBidReservation(String bidId, String requestId, String impId, String campaignId, String creativeId,
            String budgetDate, int shardNo, long amountMicros, AdReservationStatus status, Instant expiresAt,
            Instant createdAt, String frequencyKey, String attributionToken, Instant conversionClosedAt) {
    }

    public record AdCampaign(String campaignId, String sellerId, String name, AdCampaignStatus status,
            long dailyBudgetWon, long bidCpmMicros, Instant startsAt, Instant endsAt, String siteIds, String widths,
            String heights, Instant createdAt, AdPacing pacing, int frequencyCapLimit, int frequencyCapWindowSeconds) {
    }

    public record AdConversionCandidate(String bidId, String campaignId, String creativeId, String attributionToken,
            String sellerId, String productId, String landingSkuId, Instant clickAt) {
    }

    public record AdConvertedCandidate(String bidId, String conversionEventId, String campaignId, String creativeId,
            String attributionToken, String sellerId, String productId, String landingSkuId, String orderId,
            long valueMicros, Instant convertedAt) {
    }

    public record AdStoredEvent(AdEventType type, UUID bidId, UUID orderId, Long valueMicros,
            String payloadHash, Instant receivedAt) {
    }

    public record AdPostedAdjustment(String sourceType, String sourceId, long deltaMicros) {
    }

    public record AdConversionItem(UUID orderItemId, long valueMicros) {
    }

    public record AdCreative(String creativeId, String campaignId, String name, String headline, String imageUrl,
            String landingSkuId, String productId, int width, int height, AdCreativeStatus status) {
    }

    public record AdLedgerEntry(String entryId, String bidId, String eventId, AdLedgerEntryType type,
            long amountMicros, Instant createdAt) {
    }

    public record AdStats(String campaignId, String date, long impressions, long clicks, long conversions,
            long spendMicros, long conversionValueMicros) {
    }
}
