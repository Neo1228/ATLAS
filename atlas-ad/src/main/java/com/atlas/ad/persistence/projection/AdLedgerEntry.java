package com.atlas.ad.persistence.projection;

import com.atlas.ad.model.AdLedgerEntryType;
import java.time.Instant;

public record AdLedgerEntry(String entryId, String bidId, String eventId, AdLedgerEntryType type,
        long amountMicros, Instant createdAt) {
}
