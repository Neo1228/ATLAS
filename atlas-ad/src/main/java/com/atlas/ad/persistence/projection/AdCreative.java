package com.atlas.ad.persistence.projection;

import com.atlas.ad.model.AdCreativeStatus;

public record AdCreative(String creativeId, String campaignId, String name, String headline, String imageUrl,
        String landingSkuId, String productId, int width, int height, AdCreativeStatus status) {
}
