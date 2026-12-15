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



    private static PayoutResponse.SellerPayout payout(UUID payoutId, SettlementPayoutState state) {
        Instant now = Instant.parse("2026-11-22T00:00:00Z");
        return new PayoutResponse.SellerPayout(payoutId, UUID.randomUUID(), now, now.plusSeconds(60),
                10_000, 0, state, now, null, null, null);
    }





    private static PayoutDispatchRecord dispatchRecord(UUID payoutId) {
        Instant now = Instant.parse("2026-11-22T00:00:00Z");
        return new PayoutDispatchRecord(payoutId, 3, "cipher", "US", "USD", 10_000, 730,
                new BigDecimal("1371.25"), "BOK_ECOS", LocalDate.parse("2026-11-21"), 10_011, 11,
                null, null, null, "batch", "item", "request", "a".repeat(64),
                null, null, null, null, PayoutDispatchState.PENDING, now, now,
                1, null, null, null, null, null);
    }















}