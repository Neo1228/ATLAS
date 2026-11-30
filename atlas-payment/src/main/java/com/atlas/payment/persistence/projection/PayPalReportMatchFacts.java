package com.atlas.payment.persistence.projection;

import java.util.UUID;

public record PayPalReportMatchFacts(String recordId, String matchKind, boolean confirmed, String captureId,
        Long providerAmountMinor, String providerCurrency, UUID ledgerSourceId) {
    public PayPalReportMatchFacts(String recordId, String matchKind, boolean confirmed, String captureId,
            Long providerAmountMinor, String providerCurrency) {
        this(recordId, matchKind, confirmed, captureId, providerAmountMinor, providerCurrency, null);
    }
}
