package com.atlas.payment.dto.response;

import java.util.UUID;

public final class PayPalReportMatchResponse {
    private PayPalReportMatchResponse() {
    }

    /** Exact provider facts; ledgerSourceId is internal and never projected to the operator response. */
    public record Candidate(String recordId, Kind kind, boolean confirmed, String captureId,
            Long providerAmountMinor, String providerCurrency, UUID ledgerSourceId) {
        public Candidate(String recordId, Kind kind, boolean confirmed, String captureId,
                Long providerAmountMinor, String providerCurrency) {
            this(recordId, kind, confirmed, captureId, providerAmountMinor, providerCurrency, null);
        }
    }

    public enum Kind {
        CAPTURE,
        REFUND
    }
}
