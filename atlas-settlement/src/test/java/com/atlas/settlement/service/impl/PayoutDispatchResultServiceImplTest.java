package com.atlas.settlement.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.settlement.model.PayoutDispatchRecord;
import com.atlas.settlement.model.PayoutDispatchState;
import com.atlas.settlement.model.PayoutProviderResult;
import com.atlas.settlement.service.PayoutDispatchOutcomeService;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PayoutDispatchResultServiceImplTest {
    private static final Instant NOW = Instant.parse("2026-11-22T00:00:00Z");
    private static final Duration DELAY = Duration.ofSeconds(7);
    private final PayoutDispatchOutcomeService outcomes = mock(PayoutDispatchOutcomeService.class);
    private final PayoutDispatchResultServiceImpl service =
            new PayoutDispatchResultServiceImpl(outcomes, new PayoutFxServiceImpl());
    private final PayoutDispatchRecord record = record();

    @Test
    void invalidBatchIdIsReviewed() {
        when(outcomes.review(record, "INVALID_BATCH_ID")).thenReturn(true);

        var result = service.handle(record, result("bad id!", "PENDING", List.of()), DELAY);

        assertThat(result).isEqualTo(PayoutDispatchResultServiceImpl.Result.NEEDS_REVIEW);
        verify(outcomes).review(record, "INVALID_BATCH_ID");
    }

    @Test
    void differentProviderBatchIdIsReviewed() {
        PayoutDispatchRecord dispatched = recordWithBatchId("other-batch");
        when(outcomes.review(dispatched, "BATCH_ID_MISMATCH")).thenReturn(true);

        var result = service.handle(dispatched, result("provider-batch", "PENDING", List.of()), DELAY);

        assertThat(result).isEqualTo(PayoutDispatchResultServiceImpl.Result.NEEDS_REVIEW);
        verify(outcomes).review(dispatched, "BATCH_ID_MISMATCH");
    }

    @Test
    void multipleMatchingItemsAreReviewedAsAmbiguous() {
        PayoutProviderResult result = result("provider-batch", "SUCCESS",
                List.of(item("SUCCESS", BigDecimal.ZERO), item("SUCCESS", BigDecimal.ZERO)));
        when(outcomes.reviewWithEvidence(record, "provider-batch", "SUCCESS", null, null, "ITEM_MISMATCH"))
                .thenReturn(true);

        assertThat(service.handle(record, result, DELAY))
                .isEqualTo(PayoutDispatchResultServiceImpl.Result.NEEDS_REVIEW);
    }

    @Test
    void terminalBatchWithoutItemIsReviewed() {
        when(outcomes.reviewWithEvidence(record, "provider-batch", "FAILED", null, null,
                "BATCH_FAILED_WITHOUT_ITEM")).thenReturn(true);

        assertThat(service.handle(record, result("provider-batch", "FAILED", List.of()), DELAY))
                .isEqualTo(PayoutDispatchResultServiceImpl.Result.NEEDS_REVIEW);
    }

    @Test
    void pendingBatchWithoutItemWaits() {
        when(outcomes.accepted(record, "provider-batch", "PENDING", null, null, null, null, DELAY))
                .thenReturn(true);

        assertThat(service.handle(record, result("provider-batch", "PENDING", List.of()), DELAY))
                .isEqualTo(PayoutDispatchResultServiceImpl.Result.WAITING);
    }

    @Test
    void successfulItemCompletesWithProviderFee() {
        when(outcomes.complete(record, "provider-batch", "SUCCESS", "provider-item", "SUCCESS", 25, 343))
                .thenReturn(true);

        assertThat(service.handle(record, result("provider-batch", "SUCCESS",
                List.of(item("SUCCESS", new BigDecimal("0.25")))), DELAY))
                .isEqualTo(PayoutDispatchResultServiceImpl.Result.COMPLETED);
        verify(outcomes).complete(record, "provider-batch", "SUCCESS", "provider-item", "SUCCESS", 25, 343);
    }

    @Test
    void successfulItemWithoutProviderItemIdIsReviewed() {
        PayoutProviderResult.Item item = new PayoutProviderResult.Item(null, "sender-item", "SUCCESS",
                PayoutProviderResult.Status.SUCCESS, "USD", new BigDecimal("7.30"), new BigDecimal("0.25"),
                "USD", PayoutProviderResult.Conversion.none());
        when(outcomes.reviewWithEvidence(record, "provider-batch", "SUCCESS", null, "SUCCESS",
                "FEE_OR_ITEM_ID_MISSING")).thenReturn(true);

        assertThat(service.handle(record, result("provider-batch", "SUCCESS", List.of(item)), DELAY))
                .isEqualTo(PayoutDispatchResultServiceImpl.Result.NEEDS_REVIEW);
    }

    @Test
    void unclaimedItemWaitsForRecipientClaim() {
        when(outcomes.unclaimed(record, "provider-batch", "SUCCESS", "provider-item", "UNCLAIMED",
                null, null, DELAY)).thenReturn(true);

        assertThat(service.handle(record, result("provider-batch", "SUCCESS",
                List.of(item("UNCLAIMED", null))), DELAY))
                .isEqualTo(PayoutDispatchResultServiceImpl.Result.UNCLAIMED);
    }

    @Test
    void pendingItemIsAcceptedWithoutNewSettlementEffect() {
        when(outcomes.accepted(record, "provider-batch", "PROCESSING", "provider-item", "PENDING",
                null, null, DELAY)).thenReturn(true);

        assertThat(service.handle(record, result("provider-batch", "PROCESSING",
                List.of(item("PENDING", null))), DELAY))
                .isEqualTo(PayoutDispatchResultServiceImpl.Result.WAITING);
    }

    @Test
    void definitiveFailureWithZeroFeeFails() {
        when(outcomes.fail(record, "provider-batch", "FAILED", "provider-item", "FAILED",
                "PROVIDER_ITEM_FAILED", 0L, 0L)).thenReturn(true);

        assertThat(service.handle(record, result("provider-batch", "FAILED",
                List.of(item("FAILED", BigDecimal.ZERO))), DELAY))
                .isEqualTo(PayoutDispatchResultServiceImpl.Result.FAILED);
    }

    @Test
    void definitiveFailureWithFeeIsReviewed() {
        when(outcomes.reviewWithEvidence(record, "provider-batch", "FAILED", "provider-item", "FAILED",
                "FAILED_FEE_UNCONFIRMED")).thenReturn(true);

        assertThat(service.handle(record, result("provider-batch", "FAILED",
                List.of(item("FAILED", new BigDecimal("0.25")))), DELAY))
                .isEqualTo(PayoutDispatchResultServiceImpl.Result.NEEDS_REVIEW);
        verify(outcomes, never()).fail(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void unknownStatusIsReviewed() {
        when(outcomes.reviewWithEvidence(record, "provider-batch", "SUCCESS", "provider-item", "ONHOLD",
                "UNKNOWN_PROVIDER_STATUS")).thenReturn(true);

        assertThat(service.handle(record, result("provider-batch", "SUCCESS",
                List.of(item("ONHOLD", null))), DELAY))
                .isEqualTo(PayoutDispatchResultServiceImpl.Result.NEEDS_REVIEW);
    }

    @Test
    void nonUsdRecipientConversionIsReviewed() {
        PayoutProviderResult.Conversion conversion = new PayoutProviderResult.Conversion(true,
                "USD", new BigDecimal("7.30"), "CAD", new BigDecimal("10.00"), new BigDecimal("1.3698"));
        PayoutProviderResult.Item item = new PayoutProviderResult.Item("provider-item", "sender-item", "SUCCESS",
                PayoutProviderResult.Status.SUCCESS, "USD", new BigDecimal("7.30"), new BigDecimal("0.25"), "USD",
                conversion);
        when(outcomes.reviewWithEvidence(record, "provider-batch", "SUCCESS", "provider-item", "SUCCESS",
                "RECIPIENT_CURRENCY_CONVERSION")).thenReturn(true);

        assertThat(service.handle(record, result("provider-batch", "SUCCESS", List.of(item)), DELAY))
                .isEqualTo(PayoutDispatchResultServiceImpl.Result.NEEDS_REVIEW);
    }

    @Test
    void amountMismatchIsReviewed() {
        PayoutProviderResult.Item item = new PayoutProviderResult.Item("provider-item", "sender-item", "SUCCESS",
                PayoutProviderResult.Status.SUCCESS, "USD", new BigDecimal("7.31"), new BigDecimal("0.25"), "USD",
                PayoutProviderResult.Conversion.none());
        when(outcomes.reviewWithEvidence(record, "provider-batch", "SUCCESS", "provider-item", "SUCCESS",
                "AMOUNT_OR_CURRENCY_MISMATCH")).thenReturn(true);

        assertThat(service.handle(record, result("provider-batch", "SUCCESS", List.of(item)), DELAY))
                .isEqualTo(PayoutDispatchResultServiceImpl.Result.NEEDS_REVIEW);
    }

    @Test
    void failedTransitionReturnsNoopWhenOutcomeWasAlreadyRecorded() {
        when(outcomes.complete(any(), any(), any(), any(), any(), anyLong(), anyLong())).thenReturn(false);

        assertThat(service.handle(record, result("provider-batch", "SUCCESS",
                List.of(item("SUCCESS", new BigDecimal("0.25")))), DELAY))
                .isEqualTo(PayoutDispatchResultServiceImpl.Result.NOOP);
    }

    private static PayoutDispatchRecord record() {
        return new PayoutDispatchRecord(UUID.randomUUID(), 1, "ciphertext", "US", "USD", 10_000, 730,
                new BigDecimal("1371.25000000"), "BOK_ECOS", LocalDate.parse("2026-11-21"), 10_011, 11,
                null, null, null, "sender-batch", "sender-item", "request-id", "0".repeat(64), null, null,
                null, null, PayoutDispatchState.LEASED, NOW, NOW, 1, NOW, null, UUID.randomUUID(),
                NOW.plusSeconds(60), null);
    }

    private static PayoutDispatchRecord recordWithBatchId(String batchId) {
        return new PayoutDispatchRecord(UUID.randomUUID(), 1, "ciphertext", "US", "USD", 10_000, 730,
                new BigDecimal("1371.25000000"), "BOK_ECOS", LocalDate.parse("2026-11-21"), 10_011, 11,
                null, null, null, "sender-batch", "sender-item", "request-id", "0".repeat(64), batchId,
                null, null, null, PayoutDispatchState.LEASED, NOW, NOW, 1, NOW, null, UUID.randomUUID(),
                NOW.plusSeconds(60), null);
    }

    private static PayoutProviderResult result(String batchId, String batchStatus,
            List<PayoutProviderResult.Item> items) {
        return new PayoutProviderResult(batchId, "sender-batch", batchStatus,
                PayoutProviderResult.BatchStatus.valueOf(batchStatus), items);
    }

    private static PayoutProviderResult.Item item(String status, BigDecimal fee) {
        return new PayoutProviderResult.Item("provider-item", "sender-item", status,
                PayoutProviderResult.Status.valueOf(status), "USD", new BigDecimal("7.30"), fee, "USD",
                PayoutProviderResult.Conversion.none());
    }
}
