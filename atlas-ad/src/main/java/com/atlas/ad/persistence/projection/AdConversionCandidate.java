package com.atlas.ad.persistence.projection;

import java.time.Instant;

public record AdConversionCandidate(String bidId, String campaignId, String creativeId, String attributionToken,
        String sellerId, String productId, String landingSkuId, Instant clickAt) {
}
