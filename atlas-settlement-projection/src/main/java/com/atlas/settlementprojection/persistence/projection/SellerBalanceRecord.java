package com.atlas.settlementprojection.persistence.projection;

import java.time.Instant;
import java.util.UUID;

public record SellerBalanceRecord(UUID sellerId, long payableWon, long reserveWon, long feeWon, long lastEventSeq,
        Instant lastRecordedAt) { }
