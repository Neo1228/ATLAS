package com.atlas.ad.persistence.projection;

import com.atlas.ad.model.AdCampaignStatus;
import com.atlas.ad.model.AdReservationStatus;
import java.time.Instant;

public record AdBidReservation(String bidId,String requestId,String impId,String campaignId,String budgetDate,long amountMicros,AdReservationStatus status,Instant expiresAt,Instant createdAt) {
}
