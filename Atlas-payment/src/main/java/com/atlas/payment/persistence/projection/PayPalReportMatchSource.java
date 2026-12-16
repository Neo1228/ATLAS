package com.atlas.payment.persistence.projection;

import java.util.UUID;

public record PayPalReportMatchSource(String recordId, String matchKind, boolean confirmed, String captureId,
        Long providerAmountMinor, String providerCurrency, UUID ledgerSourceId, UUID refundOperationId) {
}
