package com.atlas.application.service.payout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.application.dto.response.SettlementHttpResponse;
import com.atlas.application.security.PayoutRecipientCipher;
import com.atlas.payment.dto.response.FxResponse;
import com.atlas.payment.exception.PaymentException;
import com.atlas.payment.provider.exchange.ExchangeRateProvider;
import com.atlas.settlement.dto.response.PayoutResponse;
import com.atlas.settlement.exception.SettlementException;
import com.atlas.settlement.model.PayoutDispatchPlan;
import com.atlas.settlement.model.PayoutDispatchRecord;
import com.atlas.settlement.model.PayoutDispatchState;
import com.atlas.settlement.model.PayoutDispatchRecord;
import com.atlas.settlement.model.SettlementPayoutState;
import com.atlas.settlement.service.PayoutDispatchStore;
import com.atlas.settlement.service.impl.PayoutFxServiceImpl;
import com.atlas.settlement.service.SettlementPayoutService;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class PayoutDispatchApprovalServiceTest {
    private static final String KEY = Base64.getEncoder().encodeToString(new byte[32]);
    private final SettlementPayoutService payouts = mock(SettlementPayoutService.class);
    private final SellerPayoutProfileService profiles = mock(SellerPayoutProfileService.class);
    private final ExchangeRateProvider exchangeRates = mock(ExchangeRateProvider.class);
    private final PayoutDispatchStore dispatches = mock(PayoutDispatchStore.class);
    private final PayoutDispatchApprovalCommitService committer = mock(PayoutDispatchApprovalCommitService.class);
    private final PayoutRecipientCipher cipher = new PayoutRecipientCipher(KEY);
    private final PayoutDispatchApprovalService service = new PayoutDispatchApprovalService(
            payouts, profiles, exchangeRates, new PayoutFxServiceImpl(), cipher, dispatches, committer);

    @BeforeEach
    void requestedDispatchValidationDelegatesToPayoutFacts() {
        when(payouts.requireRequestedForDispatch(any())).thenAnswer(invocation -> {
            PayoutResponse.SellerPayout payout = payouts.find(invocation.getArgument(0));
            if (payout == null) throw new SettlementException(SettlementException.Code.NOT_FOUND, "Payout not found");
            if (payout.state() == SettlementPayoutState.APPROVED) {
                throw new SettlementException(SettlementException.Code.CONFLICT,
                        "Approved payout has no durable provider intent and requires operator review");
            }
            if (payout.state() != SettlementPayoutState.REQUESTED) {
                throw new SettlementException(SettlementException.Code.CONFLICT,
                        "Only a requested payout can be approved for provider dispatch");
            }
            return payout;
        });
    }

    @Test
    void freezesVerifiedRecipientFxAndStableProviderIdentifiersInOutboxPlan() {
        UUID payoutId = UUID.randomUUID();
        UUID sellerId = UUID.randomUUID();
        Instant requestedAt = Instant.parse("2026-11-22T00:00:00Z");
        PayoutResponse.SellerPayout requested = new PayoutResponse.SellerPayout(payoutId, sellerId, requestedAt,
                requestedAt.plusSeconds(60), 10_000, 0, SettlementPayoutState.REQUESTED,
                requestedAt, null, null, null);
        var recipient = new SellerPayoutProfileService.ActiveRecipient(
                sellerId, UUID.randomUUID(), 3, "US", "USD", "seller@example.test");
        when(dispatches.find(payoutId)).thenReturn(Optional.empty());
        when(payouts.find(payoutId)).thenReturn(requested);
        when(profiles.requireActiveRecipient(sellerId)).thenReturn(recipient);
        when(exchangeRates.latestUsdKrwRate()).thenReturn(new FxResponse.ExchangeRateQuote(
                new BigDecimal("1371.25"), "BOK_ECOS", LocalDate.parse("2026-11-21")));
        PayoutResponse.SellerPayout approved = new PayoutResponse.SellerPayout(payoutId, sellerId, requestedAt,
                requestedAt.plusSeconds(60), 10_000, 0, SettlementPayoutState.APPROVED,
                requestedAt, null, null, null);
        when(committer.approve(eq(payoutId), any(PayoutDispatchPlan.class), eq(recipient),
                eq("approval-1"), eq("operator-1"), eq("verified recipient and country"))).thenReturn(approved);

        PayoutResponse.SellerPayout result = service.approve(
                payoutId, "approval-1", "operator-1", "verified recipient and country");

        ArgumentCaptor<PayoutDispatchPlan> plan = ArgumentCaptor.forClass(PayoutDispatchPlan.class);
        verify(committer).approve(eq(payoutId), plan.capture(), eq(recipient), eq("approval-1"),
                eq("operator-1"), eq("verified recipient and country"));
        assertThat(result.state()).isEqualTo(SettlementPayoutState.APPROVED);
        assertThat(plan.getValue().recipientEmailCiphertext()).startsWith("v2:active:")
                .doesNotContain("seller@example.test");
        assertThat(cipher.decrypt(plan.getValue().recipientEmailCiphertext())).isEqualTo("seller@example.test");
        assertThat(plan.getValue().providerAmountMinor()).isEqualTo(730);
        assertThat(plan.getValue().providerDebitBookValueWon()).isEqualTo(10_011);
        assertThat(plan.getValue().payoutFxRoundingExpenseWon()).isEqualTo(11);
        assertThat(plan.getValue().senderBatchId()).isEqualTo(UUID.nameUUIDFromBytes(
                ("atlas-paypal-payout:batch:" + payoutId).getBytes(StandardCharsets.UTF_8)).toString());
        assertThat(plan.getValue().requestPayloadSha256()).hasSize(64);
    }

    @Test
    void refusesPayoutWhoseCentRoundingWouldExceedThePlatformCostLimit() {
        UUID payoutId = UUID.randomUUID();
        UUID sellerId = UUID.randomUUID();
        Instant now = Instant.parse("2026-11-22T00:00:00Z");
        when(dispatches.find(payoutId)).thenReturn(Optional.empty());
        when(payouts.find(payoutId)).thenReturn(new PayoutResponse.SellerPayout(payoutId, sellerId, now,
                now.plusSeconds(60), 1, 0, SettlementPayoutState.REQUESTED, now, null, null, null));
        when(profiles.requireActiveRecipient(sellerId)).thenReturn(new SellerPayoutProfileService.ActiveRecipient(
                sellerId, UUID.randomUUID(), 1, "US", "USD", "seller@example.test"));
        when(exchangeRates.latestUsdKrwRate()).thenReturn(new FxResponse.ExchangeRateQuote(
                new BigDecimal("1371.25"), "BOK_ECOS", LocalDate.parse("2026-11-21")));

        assertThatThrownBy(() -> service.approve(payoutId, "approval-2", "operator-1", "manual small amount"))
                .isInstanceOf(SettlementException.class)
                .hasMessageContaining("not eligible");
        verify(committer, never()).approve(any(), any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void dispatchStatusReportsNoDispatchStateWhenPayoutHasNoProviderOutbox() {
        UUID payoutId = UUID.randomUUID();
        Instant requestedAt = Instant.parse("2026-11-22T00:00:00Z");
        when(payouts.find(payoutId)).thenReturn(new PayoutResponse.SellerPayout(payoutId, UUID.randomUUID(),
                requestedAt, requestedAt.plusSeconds(60), 10_000, 0, SettlementPayoutState.APPROVED,
                requestedAt, null, null, null));
        when(dispatches.find(payoutId)).thenReturn(Optional.empty());

        SettlementHttpResponse.PayoutDispatchStatus status = service.dispatchStatus(payoutId);

        assertThat(status.payoutState()).isEqualTo(SettlementPayoutState.APPROVED);
        assertThat(status.dispatchStatus()).isNull();
        assertThat(status.requestedAmountWon()).isEqualTo(10_000);
        assertThat(status.attemptCount()).isZero();
    }

    @Test
    void replayReturnsExistingDispatchWithoutPreparingNewProviderFacts() {
        UUID payoutId = UUID.randomUUID();
        PayoutResponse.SellerPayout approved = new PayoutResponse.SellerPayout(payoutId, UUID.randomUUID(),
                Instant.parse("2026-11-22T00:00:00Z"), Instant.parse("2026-11-22T00:01:00Z"),
                10_000, 0, SettlementPayoutState.APPROVED, Instant.parse("2026-11-22T00:00:00Z"),
                null, null, null);
        when(dispatches.find(payoutId)).thenReturn(Optional.of(mock(PayoutDispatchRecord.class)));
        when(committer.replay(payoutId, "approval-replay", "operator-1", "manual decision"))
                .thenReturn(approved);

        PayoutResponse.SellerPayout result = service.approve(payoutId, "approval-replay", "operator-1", "manual decision");

        assertThat(result).isSameAs(approved);
        verify(exchangeRates, never()).latestUsdKrwRate();
        verify(committer, never()).approve(any(), any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void rejectsPayoutInTerminalStateBeforeLookingUpRecipientOrFx() {
        UUID payoutId = UUID.randomUUID();
        when(dispatches.find(payoutId)).thenReturn(Optional.empty());
        when(payouts.find(payoutId)).thenReturn(payout(payoutId, SettlementPayoutState.CONFIRMED));

        assertThatThrownBy(() -> service.approve(payoutId, "approval-terminal", "operator-1", "manual decision"))
                .isInstanceOf(SettlementException.class)
                .hasMessageContaining("Only a requested payout");
        verify(profiles, never()).requireActiveRecipient(any());
        verify(exchangeRates, never()).latestUsdKrwRate();
    }

    @Test
    void rejectsApprovedPayoutWithoutDurableProviderIntent() {
        UUID payoutId = UUID.randomUUID();
        when(dispatches.find(payoutId)).thenReturn(Optional.empty());
        when(payouts.find(payoutId)).thenReturn(payout(payoutId, SettlementPayoutState.APPROVED));

        assertThatThrownBy(() -> service.approve(payoutId, "approval-approved", "operator-1", "manual decision"))
                .isInstanceOf(SettlementException.class)
                .hasMessageContaining("no durable provider intent");
        verify(profiles, never()).requireActiveRecipient(any());
        verify(committer, never()).approve(any(), any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void rejectsUnavailableFxQuoteBeforeCreatingPlan() {
        UUID payoutId = UUID.randomUUID();
        when(dispatches.find(payoutId)).thenReturn(Optional.empty());
        when(payouts.find(payoutId)).thenReturn(payout(payoutId, SettlementPayoutState.REQUESTED));
        when(profiles.requireActiveRecipient(any())).thenReturn(new SellerPayoutProfileService.ActiveRecipient(
                UUID.randomUUID(), UUID.randomUUID(), 1, "US", "USD", "seller@example.test"));
        when(exchangeRates.latestUsdKrwRate()).thenReturn(null);

        assertThatThrownBy(() -> service.approve(payoutId, "approval-fx", "operator-1", "manual decision"))
                .isInstanceOf(PaymentException.class)
                .hasMessageContaining("FX quote is unavailable");
        verify(committer, never()).approve(any(), any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void rejectsNonUsdRecipientProfileBeforeFxLookup() {
        UUID payoutId = UUID.randomUUID();
        when(dispatches.find(payoutId)).thenReturn(Optional.empty());
        when(payouts.find(payoutId)).thenReturn(payout(payoutId, SettlementPayoutState.REQUESTED));
        when(profiles.requireActiveRecipient(any())).thenReturn(new SellerPayoutProfileService.ActiveRecipient(
                UUID.randomUUID(), UUID.randomUUID(), 1, "CA", "CAD", "seller@example.test"));

        assertThatThrownBy(() -> service.approve(payoutId, "approval-cad", "operator-1", "manual decision"))
                .isInstanceOf(SettlementException.class)
                .hasMessageContaining("Only USD payout profiles");
        verify(exchangeRates, never()).latestUsdKrwRate();
    }

    @Test
    void rejectsBlankOperatorFactsBeforeCallingStores() {
        assertThatThrownBy(() -> service.approve(null, "approval", "operator-1", "manual decision"))
                .isInstanceOf(SettlementException.class);
        assertThatThrownBy(() -> service.approve(UUID.randomUUID(), " ", "operator-1", "manual decision"))
                .isInstanceOf(SettlementException.class);
        assertThatThrownBy(() -> service.approve(UUID.randomUUID(), "approval", null, "manual decision"))
                .isInstanceOf(SettlementException.class);
        verify(dispatches, never()).find(any());
        verify(payouts, never()).find(any());
    }

    @Test
    void cancelAndRequeueDelegateToSettlementApprovalWithTrimmedReason() {
        UUID payoutId = UUID.randomUUID();
        PayoutResponse.SellerPayout cancelled = payout(payoutId, SettlementPayoutState.CANCELLED);
        when(committer.cancel(payoutId, "cancel-1", "operator-1", "operator cancel")).thenReturn(cancelled);
        when(committer.requeueNeedsReview(payoutId, "requeue-1", "operator-1", "operator requeue"))
                .thenReturn(cancelled);

        assertThat(service.cancelBeforeDispatch(payoutId, "cancel-1", "operator-1", " operator cancel "))
                .isSameAs(cancelled);
        assertThat(service.requeueNeedsReview(payoutId, "requeue-1", "operator-1", " operator requeue "))
                .isSameAs(cancelled);
        verify(committer).cancel(payoutId, "cancel-1", "operator-1", "operator cancel");
        verify(committer).requeueNeedsReview(payoutId, "requeue-1", "operator-1", "operator requeue");
    }

    private static PayoutResponse.SellerPayout payout(UUID payoutId, SettlementPayoutState state) {
        Instant now = Instant.parse("2026-11-22T00:00:00Z");
        return new PayoutResponse.SellerPayout(payoutId, UUID.randomUUID(), now, now.plusSeconds(60),
                10_000, 0, state, now, null, null, null);
    }

    @Test
    void dispatchStatusMapsProviderFactsAndFxSnapshot() {
        UUID payoutId = UUID.randomUUID();
        PayoutDispatchRecord record = dispatchRecord(payoutId);
        when(payouts.find(payoutId)).thenReturn(payout(payoutId, SettlementPayoutState.APPROVED));
        when(dispatches.find(payoutId)).thenReturn(Optional.of(record));

        SettlementHttpResponse.PayoutDispatchStatus status = service.dispatchStatus(payoutId);

        assertThat(status.dispatchStatus()).isEqualTo(PayoutDispatchState.PENDING);
        assertThat(status.senderBatchId()).isEqualTo("batch");
        assertThat(status.providerAmountMinor()).isEqualTo(730);
        assertThat(status.fxRateWonPerUsd()).isEqualByComparingTo("1371.25");
        assertThat(status.fxSource()).isEqualTo("BOK_ECOS");
        assertThat(status.attemptCount()).isEqualTo(1);
    }

    @Test
    void needsReviewBoundsRequestedLimitAndReportsMoreRows() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        when(dispatches.findNeedsReview(2, 0))
                .thenReturn(List.of(dispatchRecord(first), dispatchRecord(second)));
        when(payouts.find(first)).thenReturn(payout(first, SettlementPayoutState.NEEDS_REVIEW));
        when(payouts.find(second)).thenReturn(payout(second, SettlementPayoutState.NEEDS_REVIEW));

        SettlementHttpResponse.PayoutDispatchReviewPage page = service.needsReview(1, 0);

        assertThat(page.limit()).isEqualTo(1);
        assertThat(page.items()).hasSize(1);
        assertThat(page.hasMore()).isTrue();
    }

    @Test
    void needsReviewRejectsNegativeOffset() {
        assertThatThrownBy(() -> service.needsReview(20, -1))
                .isInstanceOf(SettlementException.class)
                .hasMessageContaining("offset");
        verify(dispatches, never()).findNeedsReview(any(Integer.class), any(Integer.class));
    }

    @Test
    void cancelRejectsOversizedReasonBeforeCallingCommitter() {
        assertThatThrownBy(() -> service.cancelBeforeDispatch(UUID.randomUUID(), "cancel", "operator-1",
                "r".repeat(501)))
                .isInstanceOf(SettlementException.class);
        verify(committer, never()).cancel(any(), anyString(), anyString(), anyString());
    }

    private static PayoutDispatchRecord dispatchRecord(UUID payoutId) {
        Instant now = Instant.parse("2026-11-22T00:00:00Z");
        return new PayoutDispatchRecord(payoutId, 3, "cipher", "US", "USD", 10_000, 730,
                new BigDecimal("1371.25"), "BOK_ECOS", LocalDate.parse("2026-11-21"), 10_011, 11,
                null, null, null, "batch", "item", "request", "a".repeat(64),
                null, null, null, null, PayoutDispatchState.PENDING, now, now,
                1, null, null, null, null, null);
    }

    @Test
    void needsReviewReturnsEmptyPageAndKeepsBoundedLimitWhenNoRows() {
        when(dispatches.findNeedsReview(21, 0)).thenReturn(List.of());

        SettlementHttpResponse.PayoutDispatchReviewPage page = service.needsReview(20, 0);

        assertThat(page.limit()).isEqualTo(20);
        assertThat(page.offset()).isZero();
        assertThat(page.hasMore()).isFalse();
        assertThat(page.items()).isEmpty();
    }

    @Test
    void needsReviewCapsLimitAboveOneHundred() {
        when(dispatches.findNeedsReview(101, 0)).thenReturn(List.of());

        SettlementHttpResponse.PayoutDispatchReviewPage page = service.needsReview(1_000, 0);

        assertThat(page.limit()).isEqualTo(100);
    }

    @Test
    void approvalAndCancelRejectMalformedOperatorFacts() {
        UUID payoutId = UUID.randomUUID();
        assertThatThrownBy(() -> service.approve(payoutId, "approval", "operator-1", "bad!reason"))
                .isInstanceOf(SettlementException.class);
        assertThatThrownBy(() -> service.cancelBeforeDispatch(payoutId, "approval", " ", "manual decision"))
                .isInstanceOf(SettlementException.class);
        assertThatThrownBy(() -> service.requeueNeedsReview(payoutId, "k".repeat(129), "operator-1", "manual decision"))
                .isInstanceOf(SettlementException.class);
        verify(committer, never()).approve(any(), any(), any(), anyString(), anyString(), anyString());
        verify(committer, never()).cancel(any(), anyString(), anyString(), anyString());
        verify(committer, never()).requeueNeedsReview(any(), anyString(), anyString(), anyString());
    }

    @Test
    void dispatchStatusForManualPayoutLeavesProviderColumnsNull() {
        UUID payoutId = UUID.randomUUID();
        when(payouts.find(payoutId)).thenReturn(payout(payoutId, SettlementPayoutState.APPROVED));
        when(dispatches.find(payoutId)).thenReturn(Optional.empty());

        SettlementHttpResponse.PayoutDispatchStatus status = service.dispatchStatus(payoutId);

        assertThat(status.dispatchStatus()).isNull();
        assertThat(status.senderBatchId()).isNull();
        assertThat(status.providerAmountMinor()).isZero();
        assertThat(status.payoutCurrency()).isEqualTo("KRW");
    }

    @Test
    void needsReviewRejectsOffsetAboveSupportedRange() {
        assertThatThrownBy(() -> service.needsReview(20, 100_001))
                .isInstanceOf(SettlementException.class)
                .hasMessageContaining("offset");
        verify(dispatches, never()).findNeedsReview(any(Integer.class), any(Integer.class));
    }

    @Test
    void approveRejectsOversizedActor() {
        assertThatThrownBy(() -> service.approve(UUID.randomUUID(), "approval", "o".repeat(129), "manual decision"))
                .isInstanceOf(SettlementException.class);
        verify(committer, never()).approve(any(), any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void cancelRejectsBlankReason() {
        assertThatThrownBy(() -> service.cancelBeforeDispatch(UUID.randomUUID(), "cancel", "operator-1", " "))
                .isInstanceOf(SettlementException.class);
        verify(committer, never()).cancel(any(), anyString(), anyString(), anyString());
    }

    @Test
    void cancelRejectsOversizedIdempotencyKeyBeforeCommitter() {
        assertThatThrownBy(() -> service.cancelBeforeDispatch(UUID.randomUUID(), "k".repeat(129),
                "operator-1", "manual decision"))
                .isInstanceOf(SettlementException.class);
        verify(committer, never()).cancel(any(), anyString(), anyString(), anyString());
    }

    @Test
    void requeueRejectsOversizedActorBeforeCommitter() {
        assertThatThrownBy(() -> service.requeueNeedsReview(UUID.randomUUID(), "requeue-1",
                "o".repeat(129), "manual decision"))
                .isInstanceOf(SettlementException.class);
        verify(committer, never()).requeueNeedsReview(any(), anyString(), anyString(), anyString());
    }

    @Test
    void cancelRejectsNullPayoutBeforeCommitter() {
        assertThatThrownBy(() -> service.cancelBeforeDispatch(null, "cancel-1", "operator-1", "manual decision"))
                .isInstanceOf(SettlementException.class);
        verify(committer, never()).cancel(any(), anyString(), anyString(), anyString());
    }

    @Test
    void requeueRejectsBlankReasonBeforeCommitter() {
        assertThatThrownBy(() -> service.requeueNeedsReview(UUID.randomUUID(), "requeue-1", "operator-1", " "))
                .isInstanceOf(SettlementException.class);
        verify(committer, never()).requeueNeedsReview(any(), anyString(), anyString(), anyString());
    }

    @Test
    void approveRejectsNullPayoutBeforeStoreLookup() {
        assertThatThrownBy(() -> service.approve(null, "approval", "operator-1", "manual decision"))
                .isInstanceOf(SettlementException.class);
        verify(committer, never()).approve(any(), any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void approveRejectsOversizedIdempotencyKeyBeforeStoreLookup() {
        assertThatThrownBy(() -> service.approve(UUID.randomUUID(), "k".repeat(129), "operator-1", "manual decision"))
                .isInstanceOf(SettlementException.class);
        verify(committer, never()).approve(any(), any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void approveRejectsBlankReasonBeforeStoreLookup() {
        assertThatThrownBy(() -> service.approve(UUID.randomUUID(), "approval", "operator-1", " "))
                .isInstanceOf(SettlementException.class);
        verify(committer, never()).approve(any(), any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void needsReviewUsesDefaultLimitWhenRequestedLimitIsZero() {
        when(dispatches.findNeedsReview(21, 0)).thenReturn(List.of());

        SettlementHttpResponse.PayoutDispatchReviewPage page = service.needsReview(0, 0);

        assertThat(page.limit()).isEqualTo(20);
    }
}