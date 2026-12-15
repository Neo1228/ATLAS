package com.atlas.ad.persistence.projection;

import com.atlas.ad.model.AdCampaignStatus;
import com.atlas.ad.model.AdPacing;
import com.atlas.ad.model.AdReservationStatus;
import java.time.Instant;

public record AdCampaign(String campaignId, String sellerId, String name, AdCampaignStatus status,
        long dailyBudgetWon, long bidCpmMicros, Instant startsAt, Instant endsAt, String siteIds, String widths,
        String heights, Instant createdAt, AdPacing pacing, int frequencyCapLimit, int frequencyCapWindowSeconds) {
}
