package com.atlas.application.service.payout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.atlas.application.security.PayoutRecipientCipher;
import com.atlas.payment.provider.exchange.ExchangeRateProvider;
import com.atlas.settlement.dto.response.PayoutResponse;
import com.atlas.settlement.exception.SettlementException;
import com.atlas.settlement.model.PayoutOperatorActionType;
import com.atlas.settlement.model.SettlementPayoutState;
import com.atlas.settlement.service.PayoutDispatchAgePolicyService;
import com.atlas.settlement.service.PayoutDispatchStore;
import com.atlas.settlement.service.PayoutOperatorActionStore;
import com.atlas.settlement.service.SettlementPayoutService;
import com.atlas.settlement.service.impl.PayoutFxServiceImpl;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class PayoutApprovalStateDelegationTest {
    private static final Instant NOW = Instant.parse("2026-12-08T00:00:00Z");
    private final SettlementPayoutService payouts = mock(SettlementPayoutService.class);
    private final SellerPayoutProfileService profiles = mock(SellerPayoutProfileService.class);
    private final ExchangeRateProvider exchangeRates = mock(ExchangeRateProvider.class);
    private final PayoutDispatchStore dispatches = mock(PayoutDispatchStore.class);
    private final PayoutOperatorActionStore actions = mock(PayoutOperatorActionStore.class);
    private final PayoutDispatchApprovalCommitService committer = mock(PayoutDispatchApprovalCommitService.class);
    private final PayoutRecipientCipher cipher = mock(PayoutRecipientCipher.class);
    private final PayoutDispatchApprovalService approval = new PayoutDispatchApprovalService(
            payouts, profiles, exchangeRates, new PayoutFxServiceImpl(), cipher, dispatches, committer);
    private final PayoutDispatchApprovalCommitService commit = new PayoutDispatchApprovalCommitService(
            payouts, profiles, cipher, dispatches, actions,
            mock(PayoutDispatchAgePolicyService.class), Clock.fixed(NOW, ZoneOffset.UTC));
    private final UUID payoutId = UUID.randomUUID();

    @ParameterizedTest
    @EnumSource(value = SettlementPayoutState.class, names = {"APPROVED", "CONFIRMED", "FAILED", "CANCELLED"})
    void approvalDelegatesRejectedStateToSettlementWithoutProfileLookup(SettlementPayoutState state) {
        when(payouts.requireRequestedForDispatch(payoutId))
                .thenThrow(new SettlementException(SettlementException.Code.CONFLICT, "state " + state));

        assertThatThrownBy(() -> approval.approve(payoutId, "approval", "operator-1", "manual decision"))
                .isInstanceOf(SettlementException.class);
        verifyNoInteractions(profiles, exchangeRates);
        verify(committer, never()).approve(any(), any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void approvalDoesNotAskForProviderQuoteWhenSettlementGuardRejectsPayout() {
        when(payouts.requireRequestedForDispatch(payoutId))
                .thenThrow(new SettlementException(SettlementException.Code.CONFLICT, "terminal"));

        assertThatThrownBy(() -> approval.approve(payoutId, "approval", "operator-1", "manual decision"))
                .isInstanceOf(SettlementException.class);
        verify(exchangeRates, never()).latestUsdKrwRate();
    }

    @ParameterizedTest
    @EnumSource(value = SettlementPayoutState.class,
            names = {"REQUESTED", "CONFIRMED", "FAILED", "CANCELLED", "SENT", "NEEDS_REVIEW"})
    void replayDelegatesRejectedStateToSettlementBeforeAudit(SettlementPayoutState state) {
        PayoutResponse.SellerPayout payout = payout(state);
        when(payouts.find(payoutId)).thenReturn(payout);
        when(actions.matches(payoutId, "replay", PayoutOperatorActionType.PAYOUT_APPROVED,
                "operator-1", "manual decision")).thenReturn(false);
        when(payouts.requireApprovedForReplay(payoutId))
                .thenThrow(new SettlementException(SettlementException.Code.CONFLICT, "state " + state));

        assertThatThrownBy(() -> commit.replay(payoutId, "replay", "operator-1", "manual decision"))
                .isInstanceOf(SettlementException.class);
        verify(actions, never()).record(any(), anyString(), any(), anyString(), anyString(), any());
    }

    @Test
    void replayOfApprovedPayoutDelegatesGuardAndRecordsReplayAction() {
        PayoutResponse.SellerPayout approved = payout(SettlementPayoutState.APPROVED);
        when(payouts.find(payoutId)).thenReturn(approved);
        when(actions.matches(payoutId, "replay", PayoutOperatorActionType.PAYOUT_APPROVED,
                "operator-1", "manual decision")).thenReturn(false);
        when(payouts.requireApprovedForReplay(payoutId)).thenReturn(approved);
        when(actions.record(payoutId, "replay", PayoutOperatorActionType.PAYOUT_APPROVAL_REPLAYED,
                "operator-1", "manual decision", NOW)).thenReturn(true);

        assertThat(commit.replay(payoutId, "replay", "operator-1", "manual decision")).isSameAs(approved);
        verify(payouts).requireApprovedForReplay(payoutId);
        verify(actions).record(payoutId, "replay", PayoutOperatorActionType.PAYOUT_APPROVAL_REPLAYED,
                "operator-1", "manual decision", NOW);
    }

    @Test
    void replayMatchingApprovalActionSkipsStateGuard() {
        PayoutResponse.SellerPayout approved = payout(SettlementPayoutState.APPROVED);
        when(payouts.find(payoutId)).thenReturn(approved);
        when(actions.matches(payoutId, "replay", PayoutOperatorActionType.PAYOUT_APPROVED,
                "operator-1", "manual decision")).thenReturn(true);

        assertThat(commit.replay(payoutId, "replay", "operator-1", "manual decision")).isSameAs(approved);
        verify(payouts, never()).requireApprovedForReplay(any());
        verify(actions, never()).record(any(), anyString(), any(), anyString(), anyString(), any());
    }

    private PayoutResponse.SellerPayout payout(SettlementPayoutState state) {
        return new PayoutResponse.SellerPayout(payoutId, UUID.randomUUID(), NOW, NOW.plusSeconds(60),
                10_000, 0, state, NOW, null, null, null);
    }
}
