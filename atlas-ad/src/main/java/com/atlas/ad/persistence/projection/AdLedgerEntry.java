package com.atlas.ad.persistence.projection;

import com.atlas.ad.model.AdCampaignStatus;
import com.atlas.ad.model.AdReservationStatus;
import java.time.Instant;

public record AdLedgerEntry(String entryId,String bidId,String eventId,String type,long amountMicros,Instant createdAt) {
}
