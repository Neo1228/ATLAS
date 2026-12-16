package com.atlas.settlement.dto.response;

import java.util.UUID;

public final class SettlementReconciliationResponse {
    private SettlementReconciliationResponse() {
    }

    /** source_refund_id로 찾은 환불 분개 요약. */
    public record RefundJournal(UUID refundId, long grossAmountWon, UUID sellerId) {
    }

    /** source_attempt_id가 있는 capture 분개의 원장 식별자. */
    public record CaptureJournal(UUID journalId, UUID sourceAttemptId) {
    }
}
