package com.atlas.ad.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("atlas.ad")
public record AdProperties(long reservationTtlMillis, long internalDeadlineMillis,
        int expiryBatchSize, long expiryIntervalMillis, int budgetShards,
        long attributionWindowMillis, int conversionBatchSize, String attributionMode) {
    public AdProperties {
        if (reservationTtlMillis <= 0) reservationTtlMillis = 300_000;
        if (internalDeadlineMillis <= 0) internalDeadlineMillis = 25;
        if (expiryBatchSize <= 0) expiryBatchSize = 200;
        if (expiryIntervalMillis <= 0) expiryIntervalMillis = 30_000;
        if (budgetShards <= 0) budgetShards = 8;
        if (attributionWindowMillis <= 0) attributionWindowMillis = 604_800_000L;
        if (conversionBatchSize <= 0) conversionBatchSize = 200;
        if (attributionMode == null) attributionMode = "legacy";
        if (!"legacy".equals(attributionMode) && !"single-order".equals(attributionMode)
                && !"pause".equals(attributionMode)) {
            throw new IllegalArgumentException("atlas.ad.attribution-mode must be legacy, single-order or pause");
        }
    }

    public boolean singleOrder() {
        return "single-order".equals(attributionMode);
    }

    public boolean attributionPaused() {
        return "pause".equals(attributionMode);
    }
}
