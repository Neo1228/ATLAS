package com.atlas.settlement.persistence.projection;

import java.util.UUID;

public record RefundJournalSource(UUID refundId, long grossAmountWon, UUID sellerId) {
}
