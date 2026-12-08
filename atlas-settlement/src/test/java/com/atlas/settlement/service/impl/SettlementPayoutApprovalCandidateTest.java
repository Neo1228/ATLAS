package com.atlas.settlement.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.atlas.settlement.dto.response.PayoutResponse;
import com.atlas.settlement.exception.SettlementException;
import com.atlas.settlement.model.SettlementPayoutState;
import com.atlas.settlement.persistence.projection.SettlementPayoutRow;
import com.atlas.settlement.repository.SettlementJournalRepository;
import com.atlas.settlement.repository.SettlementPayoutRepository;
import com.atlas.settlement.repository.SettlementRefundReservationRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class SettlementPayoutApprovalCandidateTest {
    private static final Instant NOW = Instant.parse("2026-12-08T00:00:00Z");
    private final SettlementJournalRepository journals = mock(SettlementJournalRepository.class);
    private final SettlementPayoutRepository payouts = mock(SettlementPayoutRepository.class);
    private final SettlementRefundReservationRepository refunds = mock(SettlementRefundReservationRepository.class);
    private final SettlementPayoutServiceImpl service = new SettlementPayoutServiceImpl(
            journals, payouts, refunds, Clock.fixed(NOW, ZoneOffset.UTC));
    private final UUID payoutId = UUID.randomUUID();
    private final UUID sellerId = UUID.randomUUID();

    @ParameterizedTest
    @EnumSource(value = SettlementPayoutState.class, names = {"REQUESTED", "APPROVED"})
    void returnsPayoutEligibleForApproval(SettlementPayoutState state) {
        when(payouts.find(payoutId)).thenReturn(Optional.of(row(state, 10_000, sellerId)));

        PayoutResponse.SellerPayout payout = service.requireApprovalCandidate(payoutId, 10_000, sellerId);

        assertThat(payout.amountWon()).isEqualTo(10_000);
        assertThat(payout.sellerId()).isEqualTo(sellerId);
        assertThat(payout.state()).isEqualTo(state);
    }

    @ParameterizedTest
    @EnumSource(value = SettlementPayoutState.class, names = {"CONFIRMED", "FAILED", "CANCELLED",
            "SENT", "NEEDS_REVIEW", "UNKNOWN"})
    void rejectsTerminalOrProviderActiveState(SettlementPayoutState state) {
        when(payouts.find(payoutId)).thenReturn(Optional.of(row(state, 10_000, sellerId)));

        assertThatThrownBy(() -> service.requireApprovalCandidate(payoutId, 10_000, sellerId))
                .isInstanceOf(SettlementException.class)
                .hasMessageContaining("Only a requested payout");
    }

    @Test
    void rejectsAmountChangeSincePlanWasPrepared() {
        when(payouts.find(payoutId)).thenReturn(Optional.of(row(SettlementPayoutState.REQUESTED, 10_000, sellerId)));

        assertThatThrownBy(() -> service.requireApprovalCandidate(payoutId, 10_001, sellerId))
                .isInstanceOf(SettlementException.class)
                .hasMessageContaining("Payout changed");
    }

    @Test
    void rejectsSellerChangeSincePlanWasPrepared() {
        when(payouts.find(payoutId)).thenReturn(Optional.of(row(SettlementPayoutState.REQUESTED, 10_000, sellerId)));

        assertThatThrownBy(() -> service.requireApprovalCandidate(payoutId, 10_000, UUID.randomUUID()))
                .isInstanceOf(SettlementException.class)
                .hasMessageContaining("Payout changed");
    }

    @Test
    void rejectsMissingPayoutOrSellerWithoutReadingStore() {
        assertThatThrownBy(() -> service.requireApprovalCandidate(null, 10_000, sellerId))
                .isInstanceOf(SettlementException.class);
        assertThatThrownBy(() -> service.requireApprovalCandidate(payoutId, 10_000, null))
                .isInstanceOf(SettlementException.class);
        verifyNoInteractions(payouts);
    }

    @Test
    void rejectsUnknownPayout() {
        when(payouts.find(payoutId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.requireApprovalCandidate(payoutId, 10_000, sellerId))
                .isInstanceOf(SettlementException.class)
                .hasMessageContaining("not found");
        verify(payouts).find(payoutId);
    }

    private static SettlementPayoutRow row(SettlementPayoutState state, long amountWon, UUID sellerId) {
        return new SettlementPayoutRow(UUID.randomUUID(), sellerId, NOW, NOW.plusSeconds(60),
                amountWon, 0, state, NOW, null, null, null);
    }
}
