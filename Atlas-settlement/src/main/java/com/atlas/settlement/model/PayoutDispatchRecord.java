package com.atlas.settlement.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Snapshot leased to a worker. Recipient ciphertext is never suitable for logs. {@code providerHandoffAt} is null
 * until the worker is about to send the create request, so null means PayPal never saw the sender_batch_id.
 */
public record PayoutDispatchRecord(
        UUID payoutId, int profileVersion, String recipientEmailCiphertext, String recipientCountryCode,
        String payoutCurrency, long requestedAmountWon, long providerAmountMinor,
        BigDecimal fxRateWonPerUsd, String fxSource, LocalDate fxAsOfDate,
        long providerDebitBookValueWon, long payoutFxRoundingExpenseWon,
        Long providerFeeMinor, String providerFeeCurrency, Long providerFeeWon,
        String senderBatchId, String senderItemId, String paypalRequestId, String requestPayloadSha256,
        String providerBatchId, String providerItemId, String providerBatchStatus, String providerItemStatus,
        PayoutDispatchState status, Instant availableAt, Instant firstEnqueuedAt, int attemptCount,
        Instant lastAttemptAt, String lastErrorCode, UUID leaseToken, Instant leaseUntil,
        Instant providerHandoffAt) {
    /** PayPal이 이 지급의 생성 요청을 받았을 수 있다(배치가 있거나 생성 요청 직전 시각이 남음). */
    public boolean mayHaveReachedProvider() {
        return providerBatchId != null || providerHandoffAt != null;
    }

    @Override
    public String toString() {
        return "PayoutDispatchRecord[payoutId=" + payoutId + ", status=" + status
                + ", attemptCount=" + attemptCount + ", recipientEmailCiphertext=[REDACTED]"
                + ", providerBatchId=[REDACTED], providerItemId=[REDACTED]]";
    }
}
