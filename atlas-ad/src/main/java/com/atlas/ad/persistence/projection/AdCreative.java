package com.atlas.ad.persistence.projection;

import com.atlas.ad.model.AdCampaignStatus;
import com.atlas.ad.model.AdReservationStatus;
import java.time.Instant;

public record AdCreative(String creativeId,String campaignId,String name,String headline,String imageUrl,String landingSkuId,int width,int height,String status) {
}
