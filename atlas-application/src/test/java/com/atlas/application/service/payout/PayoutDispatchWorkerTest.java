package com.atlas.application.service.payout;

import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.application.security.PayoutRecipientCipher;
import com.atlas.payment.dto.response.PayPalPayoutBatchResponse;
import com.atlas.payment.provider.paypal.payouts.PayPalPayoutException;
import com.atlas.payment.provider.paypal.payouts.PayPalPayoutsProvider;
import com.atlas.settlement.model.PayoutDispatchMetrics;
import com.atlas.settlement.model.PayoutDispatchRecord;
import com.atlas.settlement.model.PayoutDispatchState;
import com.atlas.settlement.service.PayoutDispatchAgePolicyService;
import com.atlas.settlement.service.PayoutDispatchOutcomeService;
import com.atlas.settlement.service.PayoutDispatchStore;
import com.atlas.settlement.service.impl.PayoutDispatchAgePolicyServiceImpl;
import com.atlas.settlement.service.impl.PayoutDispatchResultServiceImpl;
import com.atlas.settlement.service.impl.PayoutFxServiceImpl;
import com.atlas.settlement.service.PayoutHoldCheck;
import com.atlas.settlement.service.SettlementPayoutService;
import com.atlas.settlement.dto.response.PayoutResponse;
import com.atlas.settlement.model.SettlementPayoutState;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PayoutDispatchWorkerTest {
    private static final Instant NOW = Instant.parse("2026-11-22T00:00:00Z");
    private static final String KEY = Base64.getEncoder().encodeToString(new byte[32]);
    private final PayoutDispatchStore repository = mock(PayoutDispatchStore.class);
    private final PayoutDispatchOutcomeService outcomes = mock(PayoutDispatchOutcomeService.class);
    private final SettlementPayoutService payouts = mock(SettlementPayoutService.class);
    private final PayPalPayoutsProvider provider = mock(PayPalPayoutsProvider.class);
    private final PayoutRecipientCipher cipher = new PayoutRecipientCipher(KEY);
    private final AtomicBoolean sellerDisabled = new AtomicBoolean(false);
    private final PayoutHoldCheck hold = seller -> sellerDisabled.get()
            ? Optional.of("SELLER_ACCOUNT_DISABLED") : Optional.empty();
    private final PayoutDispatchWorker worker = new PayoutDispatchWorker(repository, outcomes,
            new PayoutDispatchResultServiceImpl(outcomes, new PayoutFxServiceImpl()), payouts, provider,
            cipher, new PayoutFxServiceImpl(), List.of(hold),
            new PayoutDispatchAgePolicyServiceImpl(Duration.ofDays(29), Duration.ofDays(60), Duration.ofDays(60)),
            Clock.fixed(NOW, ZoneOffset.UTC), new SimpleMeterRegistry(), 1, Duration.ofSeconds(60), 8,
            Duration.ofHours(1));
    private final UUID payoutId = UUID.randomUUID();

    @BeforeEach
    void payoutBelongsToSeller() {
        payoutIn(SettlementPayoutState.APPROVED);
    }

    /**
     * PayPal에 한 번도 넘기지 않은 지급은 보류가 sender_batch_id 창(29일)보다 길어도 검토로 가지 않고, 시도 횟수와 무관한
     * 재확인 간격(보류 나이의 10%, 최대 1시간)으로 미뤄진다(ADR-0118).
     */
    @Test
    void disabledSellerPayoutIsHeldPastTheSenderBatchWindowWithoutReachingProviderOrChangingPayoutState() {
        PayoutDispatchRecord record = leasedRecord(NOW.minus(Duration.ofDays(40)));
        when(repository.claim(1, Duration.ofSeconds(60))).thenReturn(List.of(record));
        when(repository.metricsSnapshot()).thenReturn(new PayoutDispatchMetrics(1, 0, 0, 0, 0, 0));
        sellerDisabled.set(true);

        worker.dispatchDue();

        // 40일 된 보류는 간격 상한(1시간, 지급마다 80~120%)으로 다시 본다.
        verify(outcomes).held(eq(record), argThat(delay -> delay.compareTo(Duration.ofMinutes(48)) >= 0
                && delay.compareTo(Duration.ofMinutes(72)) <= 0), eq("SELLER_ACCOUNT_DISABLED"));
        verify(outcomes, never()).retry(any(), any(), any());
        verify(outcomes, never()).review(any(), any());
        verify(payouts, never()).beginDispatch(any());
        verify(provider, never()).createBatch(any());
    }

    /**
     * PayPal 생성 요청 직전 시각(provider_handoff_at)이 없는 지급은 max-hold-age에서, 그 시각이 있는 지급은 보류 중이어도
     * sender_batch_id 창(max-unknown-age)에서 검토로 간다. 지급 상태는 판단에 쓰지 않는다(ADR-0118 결정 3, 7).
     */
    @ParameterizedTest
    @CsvSource({
            "APPROVED, false, 60, MAX_HOLD_AGE",
            "NEEDS_REVIEW, false, 60, MAX_HOLD_AGE",
            "UNKNOWN, true, 29, MAX_ATTEMPTS_OR_AGE",
            "NEEDS_REVIEW, true, 29, MAX_ATTEMPTS_OR_AGE"})
    void heldPayoutIsReviewedAtTheAgeLimitThatMatchesWhetherPayPalMayHaveSeenIt(SettlementPayoutState state,
            boolean handedOff, long ageDays, String code) {
        payoutIn(state);
        PayoutDispatchRecord record = leasedRecord(NOW.minus(Duration.ofDays(ageDays)),
                handedOff ? NOW.minus(Duration.ofDays(ageDays)) : null);
        when(repository.claim(1, Duration.ofSeconds(60))).thenReturn(List.of(record));
        when(repository.metricsSnapshot()).thenReturn(new PayoutDispatchMetrics(1, 0, 0, 0, 0, 0));
        when(payouts.beginDispatch(payoutId)).thenReturn(true);
        when(outcomes.review(record, code)).thenReturn(true);
        sellerDisabled.set(true);

        worker.dispatchDue();

        verify(outcomes).review(record, code);
        verify(outcomes, never()).held(any(), any(), any());
        verify(provider, never()).createBatch(any());
    }

    /**
     * 나이로 검토에 갔다가 운영자가 다시 넣은 지급은 지급 상태가 NEEDS_REVIEW로 남는다. PayPal에 넘긴 적이 없으면 보류가
     * 29일을 넘어도 검토로 돌아가지 않고 미뤄진다(이슈 #787).
     */
    @Test
    void requeuedPayoutThatNeverReachedPayPalKeepsTheHoldAgeLimitWhileItsPayoutIsInReview() {
        payoutIn(SettlementPayoutState.NEEDS_REVIEW);
        PayoutDispatchRecord record = leasedRecord(NOW.minus(Duration.ofDays(40)));
        when(repository.claim(1, Duration.ofSeconds(60))).thenReturn(List.of(record));
        when(repository.metricsSnapshot()).thenReturn(new PayoutDispatchMetrics(1, 0, 0, 0, 0, 0));
        sellerDisabled.set(true);

        worker.dispatchDue();

        verify(outcomes).held(eq(record), any(Duration.class), eq("SELLER_ACCOUNT_DISABLED"));
        verify(outcomes, never()).review(any(), any());
        verify(provider, never()).createBatch(any());
    }

    @Test
    void cancelledPayoutIsNotHeldButClosedEvenWhileTheSellerIsSuspended() {
        payoutIn(SettlementPayoutState.CANCELLED);
        PayoutDispatchRecord record = leasedRecord();
        when(repository.claim(1, Duration.ofSeconds(60))).thenReturn(List.of(record));
        when(repository.metricsSnapshot()).thenReturn(new PayoutDispatchMetrics(0, 0, 0, 0, 0, 0));
        when(payouts.beginDispatch(payoutId)).thenReturn(false);
        sellerDisabled.set(true);

        worker.dispatchDue();

        verify(outcomes).cancel(record);
        verify(outcomes, never()).held(any(), any(), any());
        verify(provider, never()).createBatch(any());
    }

    @Test
    void createsBatchOnlyAfterFenceAndUsesEncryptedRecipientSnapshot() {
        PayoutDispatchRecord record = leasedRecord();
        when(repository.claim(1, Duration.ofSeconds(60))).thenReturn(List.of(record));
        when(repository.metricsSnapshot()).thenReturn(new PayoutDispatchMetrics(1, 0, 0, 0, 0, 0));
        when(payouts.beginDispatch(payoutId)).thenReturn(true);
        when(provider.createBatch(any())).thenReturn(batch("PENDING", List.of()));
        when(outcomes.accepted(eq(record), eq("provider-batch"), eq("PENDING"), isNull(), isNull(),
                isNull(), isNull(), any(Duration.class))).thenReturn(true);

        worker.dispatchDue();

        verify(provider).createBatch(argThat(request ->
                "seller@example.test".equals(request.recipientEmail())
                        && request.senderBatchId().equals("sender-batch")
                        && request.senderItemId().equals("sender-item")
                        && request.requestId().equals("request-id")));
        verify(outcomes).accepted(eq(record), eq("provider-batch"), eq("PENDING"), isNull(), isNull(),
                isNull(), isNull(), any(Duration.class));
        // PayPal이 sender_batch_id를 보기 전에 handoff 시각이 커밋돼야 requeue가 나이를 새로 쓰지 않는다(ADR-0118 결정 7).
        var order = inOrder(payouts, repository, provider);
        order.verify(payouts).beginDispatch(payoutId);
        order.verify(repository).recordProviderHandoff(payoutId);
        order.verify(provider).createBatch(any());
    }

    @Test
    void handoffIsNotRecordedForHeldOrCancelledPayouts() {
        PayoutDispatchRecord record = leasedRecord();
        when(repository.claim(1, Duration.ofSeconds(60))).thenReturn(List.of(record));
        when(repository.metricsSnapshot()).thenReturn(new PayoutDispatchMetrics(1, 0, 0, 0, 0, 0));
        when(payouts.beginDispatch(payoutId)).thenReturn(false);

        sellerDisabled.set(true);
        worker.dispatchDue();
        sellerDisabled.set(false);
        worker.dispatchDue();

        verify(outcomes).cancel(record);
        verify(repository, never()).recordProviderHandoff(any());
    }

    @Test
    void cancelledPayoutNeverReachesProvider() {
        PayoutDispatchRecord record = leasedRecord();
        when(repository.claim(1, Duration.ofSeconds(60))).thenReturn(List.of(record));
        when(repository.metricsSnapshot()).thenReturn(new PayoutDispatchMetrics(0, 0, 0, 0, 0, 0));
        when(payouts.beginDispatch(payoutId)).thenReturn(false);

        worker.dispatchDue();

        verify(provider, never()).createBatch(any());
        verify(outcomes).cancel(record);
    }

    @Test
    void duplicateBatchWithOriginalIdWaitsAndPollsTheExistingBatch() {
        PayoutDispatchRecord record = leasedRecord();
        when(repository.claim(1, Duration.ofSeconds(60))).thenReturn(List.of(record));
        when(repository.metricsSnapshot()).thenReturn(new PayoutDispatchMetrics(0, 0, 0, 0, 0, 0));
        when(payouts.beginDispatch(payoutId)).thenReturn(true);
        when(provider.createBatch(any())).thenThrow(new PayPalPayoutException(
                "duplicate", null, PayPalPayoutException.Classification.DUPLICATE_BATCH, "sender-batch", "ORIGINAL-1"));

        worker.dispatchDue();

        verify(outcomes).accepted(eq(record), eq("ORIGINAL-1"), eq("UNKNOWN"), isNull(), isNull(), isNull(), isNull(),
                any(Duration.class));
        verify(outcomes, never()).review(any(), any());
        verify(outcomes, never()).fail(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void duplicateBatchWithoutOriginalIdEscalatesToReviewInsteadOfFailing() {
        PayoutDispatchRecord record = leasedRecord();
        when(repository.claim(1, Duration.ofSeconds(60))).thenReturn(List.of(record));
        when(repository.metricsSnapshot()).thenReturn(new PayoutDispatchMetrics(0, 0, 0, 0, 0, 0));
        when(payouts.beginDispatch(payoutId)).thenReturn(true);
        when(provider.createBatch(any())).thenThrow(new PayPalPayoutException(
                "duplicate", null, PayPalPayoutException.Classification.DUPLICATE_BATCH, "sender-batch", null));

        worker.dispatchDue();

        verify(outcomes).review(eq(record), eq("DUPLICATE_WITHOUT_BATCH_ID"));
        verify(outcomes, never()).accepted(any(), any(), any(), any(), any(), any(), any(), any());
        verify(outcomes, never()).fail(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void batchSuccessDoesNotOverrideUnclaimedItemStatus() {
        PayoutDispatchRecord record = leasedRecord();
        PayPalPayoutBatchResponse.Item item = item("UNCLAIMED", null, null);
        when(repository.claim(1, Duration.ofSeconds(60))).thenReturn(List.of(record));
        when(repository.metricsSnapshot()).thenReturn(new PayoutDispatchMetrics(0, 0, 0, 0, 0, 0));
        when(payouts.beginDispatch(payoutId)).thenReturn(true);
        when(provider.createBatch(any())).thenReturn(batch("SUCCESS", List.of(item)));

        worker.dispatchDue();

        verify(outcomes).unclaimed(eq(record), eq("provider-batch"), eq("SUCCESS"), eq("provider-item"),
                eq("UNCLAIMED"), isNull(), isNull(), any(Duration.class));
        verify(outcomes, never()).complete(any(), any(), any(), any(), any(), anyLong(), anyLong());
    }

    @Test
    void successfulItemPostsFeeUsingTheStoredFxRate() {
        PayoutDispatchRecord record = leasedRecord();
        PayPalPayoutBatchResponse.Item item = item("SUCCESS", new BigDecimal("0.25"), "USD");
        when(repository.claim(1, Duration.ofSeconds(60))).thenReturn(List.of(record));
        when(repository.metricsSnapshot()).thenReturn(new PayoutDispatchMetrics(0, 0, 0, 0, 0, 0));
        when(payouts.beginDispatch(payoutId)).thenReturn(true);
        when(provider.createBatch(any())).thenReturn(batch("SUCCESS", List.of(item)));
        when(outcomes.complete(eq(record), eq("provider-batch"), eq("SUCCESS"), eq("provider-item"),
                eq("SUCCESS"), eq(25L), eq(343L))).thenReturn(true);

        worker.dispatchDue();

        verify(outcomes).complete(record, "provider-batch", "SUCCESS", "provider-item", "SUCCESS", 25, 343);
        verify(outcomes, never()).fail(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void successfulItemWithNonUsdRecipientConversionIsHeldForReview() {
        PayoutDispatchRecord record = leasedRecord();
        PayPalPayoutBatchResponse.Item item = new PayPalPayoutBatchResponse.Item("provider-item", "sender-item", "SUCCESS",
                new BigDecimal("7.30"), "USD", new BigDecimal("0.25"), "USD",
                new BigDecimal("7.30"), "USD", new BigDecimal("10.00"), "CAD", new BigDecimal("1.3698"), true);
        when(repository.claim(1, Duration.ofSeconds(60))).thenReturn(List.of(record));
        when(repository.metricsSnapshot()).thenReturn(new PayoutDispatchMetrics(0, 0, 0, 0, 0, 0));
        when(payouts.beginDispatch(payoutId)).thenReturn(true);
        when(provider.createBatch(any())).thenReturn(batch("SUCCESS", List.of(item)));

        worker.dispatchDue();

        verify(outcomes).reviewWithEvidence(record, "provider-batch", "SUCCESS", "provider-item",
                "SUCCESS", "RECIPIENT_CURRENCY_CONVERSION");
        verify(outcomes, never()).complete(any(), any(), any(), any(), any(), anyLong(), anyLong());
    }

    @Test
    void successfulItemWithEmptyRecipientConversionObjectIsHeldForReview() {
        PayoutDispatchRecord record = leasedRecord();
        PayPalPayoutBatchResponse.Item item = new PayPalPayoutBatchResponse.Item("provider-item", "sender-item", "SUCCESS",
                new BigDecimal("7.30"), "USD", new BigDecimal("0.25"), "USD",
                null, null, null, null, null, true);
        when(repository.claim(1, Duration.ofSeconds(60))).thenReturn(List.of(record));
        when(repository.metricsSnapshot()).thenReturn(new PayoutDispatchMetrics(0, 0, 0, 0, 0, 0));
        when(payouts.beginDispatch(payoutId)).thenReturn(true);
        when(provider.createBatch(any())).thenReturn(batch("SUCCESS", List.of(item)));

        worker.dispatchDue();

        verify(outcomes).reviewWithEvidence(record, "provider-batch", "SUCCESS", "provider-item",
                "SUCCESS", "RECIPIENT_CURRENCY_CONVERSION");
        verify(outcomes, never()).complete(any(), any(), any(), any(), any(), anyLong(), anyLong());
    }

    @Test
    void returnedItemMovesToReviewInsteadOfReleasingTheReservation() {
        PayoutDispatchRecord record = leasedRecord();
        PayPalPayoutBatchResponse.Item item = item("RETURNED", new BigDecimal("0.25"), "USD");
        when(repository.claim(1, Duration.ofSeconds(60))).thenReturn(List.of(record));
        when(repository.metricsSnapshot()).thenReturn(new PayoutDispatchMetrics(0, 0, 0, 0, 0, 0));
        when(payouts.beginDispatch(payoutId)).thenReturn(true);
        when(provider.createBatch(any())).thenReturn(batch("SUCCESS", List.of(item)));

        worker.dispatchDue();

        verify(outcomes).reviewWithEvidence(record, "provider-batch", "SUCCESS", "provider-item",
                "RETURNED", "UNKNOWN_PROVIDER_STATUS");
        verify(outcomes, never()).fail(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void failedItemWithNonzeroProviderFeeRequiresReviewBeforeReleasingPayout() {
        PayoutDispatchRecord record = leasedRecord();
        PayPalPayoutBatchResponse.Item item = item("FAILED", new BigDecimal("0.25"), "USD");
        when(repository.claim(1, Duration.ofSeconds(60))).thenReturn(List.of(record));
        when(repository.metricsSnapshot()).thenReturn(new PayoutDispatchMetrics(0, 0, 0, 0, 0, 0));
        when(payouts.beginDispatch(payoutId)).thenReturn(true);
        when(provider.createBatch(any())).thenReturn(batch("FAILED", List.of(item)));

        worker.dispatchDue();

        verify(outcomes).reviewWithEvidence(record, "provider-batch", "FAILED", "provider-item",
                "FAILED", "FAILED_FEE_UNCONFIRMED");
        verify(outcomes, never()).fail(any(), any(), any(), any(), any(), any(), any(), any());
    }

    /**
     * PayPal item 상태는 대소문자와 무관하게 분류하고, 처리 대상이 아닌 값(문서에 있지만 다루지 않는
     * ONHOLD, 새로 생길 값, 누락)은 검토로 보낸다. 증거로 저장하는 값은 대문자로 정규화한 원문이다.
     */
    @ParameterizedTest
    @CsvSource(nullValues = "NULL", value = {
            "pending, PENDING, waiting",
            "PROCESSING, PROCESSING, waiting",
            "denied, DENIED, failed",
            "ONHOLD, ONHOLD, review",
            "NEW_ITEM_STATUS, NEW_ITEM_STATUS, review",
            "NULL, UNKNOWN, review"})
    void itemStatusDecidesTheOutcomeAndUnknownValuesGoToReview(String providerStatus, String evidence,
            String expected) {
        PayoutDispatchRecord record = leasedRecord();
        PayPalPayoutBatchResponse.Item item = item(providerStatus, BigDecimal.ZERO, "USD");
        when(repository.claim(1, Duration.ofSeconds(60))).thenReturn(List.of(record));
        when(repository.metricsSnapshot()).thenReturn(new PayoutDispatchMetrics(0, 0, 0, 0, 0, 0));
        when(payouts.beginDispatch(payoutId)).thenReturn(true);
        when(provider.createBatch(any())).thenReturn(batch("PROCESSING", List.of(item)));

        worker.dispatchDue();

        switch (expected) {
            case "waiting" -> verify(outcomes).accepted(eq(record), eq("provider-batch"), eq("PROCESSING"),
                    eq("provider-item"), eq(evidence), isNull(), isNull(), any(Duration.class));
            case "failed" -> verify(outcomes).fail(record, "provider-batch", "PROCESSING", "provider-item",
                    evidence, "PROVIDER_ITEM_FAILED", 0L, 0L);
            default -> verify(outcomes).reviewWithEvidence(record, "provider-batch", "PROCESSING",
                    "provider-item", evidence, "UNKNOWN_PROVIDER_STATUS");
        }
    }

    @ParameterizedTest
    @CsvSource({
            "canceled, CANCELED, review",
            "DENIED, DENIED, review",
            "NEW_BATCH_STATUS, NEW_BATCH_STATUS, waiting"})
    void batchWithoutMatchingItemIsReviewedOnlyForTerminalFailure(String providerStatus, String evidence,
            String expected) {
        PayoutDispatchRecord record = leasedRecord();
        when(repository.claim(1, Duration.ofSeconds(60))).thenReturn(List.of(record));
        when(repository.metricsSnapshot()).thenReturn(new PayoutDispatchMetrics(0, 0, 0, 0, 0, 0));
        when(payouts.beginDispatch(payoutId)).thenReturn(true);
        when(provider.createBatch(any())).thenReturn(batch(providerStatus, List.of()));

        worker.dispatchDue();

        if ("review".equals(expected)) {
            verify(outcomes).reviewWithEvidence(record, "provider-batch", evidence, null, null,
                    "BATCH_FAILED_WITHOUT_ITEM");
        } else {
            verify(outcomes).accepted(eq(record), eq("provider-batch"), eq(evidence), isNull(), isNull(),
                    isNull(), isNull(), any(Duration.class));
        }
    }

    private void payoutIn(SettlementPayoutState state) {
        when(payouts.find(payoutId)).thenReturn(new PayoutResponse.SellerPayout(payoutId, UUID.randomUUID(), NOW, NOW,
                1_000, 0, state, NOW, null, null, null));
    }

    private PayoutDispatchRecord leasedRecord() {
        return leasedRecord(NOW);
    }

    private PayoutDispatchRecord leasedRecord(Instant firstEnqueuedAt) {
        return leasedRecord(firstEnqueuedAt, null);
    }

    private PayoutDispatchRecord leasedRecord(Instant firstEnqueuedAt, Instant providerHandoffAt) {
        return new PayoutDispatchRecord(payoutId, 1, cipher.encrypt("seller@example.test"), "US", "USD",
                10_000, 730, new BigDecimal("1371.25000000"), "BOK_ECOS", LocalDate.parse("2026-11-21"),
                10_011, 11, null, null, null, "sender-batch", "sender-item", "request-id", "0".repeat(64),
                null, null, null, null, PayoutDispatchState.LEASED, NOW, firstEnqueuedAt, 1, NOW, null,
                UUID.randomUUID(), NOW.plusSeconds(60), providerHandoffAt);
    }

    private static PayPalPayoutBatchResponse batch(String batchStatus, List<PayPalPayoutBatchResponse.Item> items) {
        return new PayPalPayoutBatchResponse("provider-batch", "sender-batch", batchStatus,
                new BigDecimal("7.30"), "USD", null, null, items);
    }

    private static PayPalPayoutBatchResponse.Item item(String status, BigDecimal fee, String feeCurrency) {
        return new PayPalPayoutBatchResponse.Item("provider-item", "sender-item", status,
                new BigDecimal("7.30"), "USD", fee, feeCurrency, null, null, null, null, null, false);
    }
}
