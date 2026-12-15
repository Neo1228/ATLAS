package com.atlas.ad.persistence.projection;

import java.time.LocalDate;
import java.util.UUID;

public record AdBudgetBucket(UUID campaignId, LocalDate date, long limitWon,
        long reservedMicros, long spentMicros) {
}
