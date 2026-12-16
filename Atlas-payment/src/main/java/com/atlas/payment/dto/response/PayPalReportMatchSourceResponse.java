package com.atlas.payment.dto.response;

import java.util.UUID;

public final class PayPalReportMatchSourceResponse {
    private PayPalReportMatchSourceResponse() {
    }

    /**
     * payment 소유 table에서 읽은 provider 거래 사실. {@code refundOperationId}는 우리 환불 작업 행에만 있고,
     * 주문 환불 id로 원장 source를 바꿀 때 쓴다.
     */
    public record Fact(String recordId, PayPalReportMatchResponse.Kind kind, boolean confirmed, String captureId,
            Long providerAmountMinor, String providerCurrency, UUID ledgerSourceId, UUID refundOperationId) {
    }
}
