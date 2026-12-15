package com.atlas.ad.persistence.projection;

import com.atlas.ad.model.AdCampaignStatus;
import com.atlas.ad.model.AdReservationStatus;
import java.time.Instant;

public record AdStats(String campaignId, String date, long impressions, long clicks, long conversions,
        long spendMicros, long conversionValueMicros) {
}
