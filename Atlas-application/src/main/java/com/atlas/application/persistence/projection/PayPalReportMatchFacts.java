package com.atlas.application.persistence.projection;

import java.util.UUID;

/** PayPal report 대사에 필요한 payment provider 거래 사실. 조립 계층 read model이다. */
public record PayPalReportMatchFacts(String recordId, String matchKind, boolean confirmed, String captureId,
        Long providerAmountMinor, String providerCurrency, UUID ledgerSourceId) {
}
