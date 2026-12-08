package com.atlas.settlement.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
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

class SettlementPayoutStateGuardTest {
    private static final Instant NOW = Instant.parse("2026-12-08T00:00:00Z");
    private final SettlementJournalRepository journals = mock(SettlementJournalRepository.class);
    private final SettlementPayoutRepository payouts = mock(SettlementPayoutRepository.class);
    private final SettlementRefundReservationRepository refunds = mock(SettlementRefundReservationRepository.class);
    private final SettlementPayoutServiceImpl service = new SettlementPayoutServiceImpl(
            journals, payouts, refunds, Clock.fixed(NOW, ZoneOffset.UTC));
    private final UUID payoutId = UUID.randomUUID();
    private final UUID sellerId = UUID.randomUUID();

    @Test
    void requestDispatchGuardAcceptsRequestedPayout() {
        when(payouts.find(payoutId)).thenReturn(Optional.of(row(SettlementPayoutState.REQUESTED)));

        PayoutResponse.SellerPayout payout = service.requireRequestedForDispatch(payoutId);

        assertThat(payout.state()).isEqualTo(SettlementPayoutState.REQUESTED);
    }

    @Test
    void requestDispatchGuardExplainsApprovedPayoutNeedsOperatorReview() {
        when(payouts.find(payoutId)).thenReturn(Optional.of(row(SettlementPayoutState.APPROVED)));

        assertThatThrownBy(() -> service.requireRequestedForDispatch(payoutId))
                .isInstanceOf(SettlementException.class)
                .hasMessageContaining("no durable provider intent");
    }

    @ParameterizedTest
    @EnumSource(value = SettlementPayoutState.class,
            names = {"CONFIRMED", "FAILED", "CANCELLED", "SENT", "NEEDS_REVIEW", "UNKNOWN"})
    void requestDispatchGuardRejectsNonRequestedState(SettlementPayoutState state) {
        when(payouts.find(payoutId)).thenReturn(Optional.of(row(state)));

        assertThatThrownBy(() -> service.requireRequestedForDispatch(payoutId))
                .isInstanceOf(SettlementException.class)
                .hasMessageContaining("Only a requested payout");
    }

    @Test
    void requestDispatchGuardRejectsUnknownPayout() {
        when(payouts.find(payoutId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.requireRequestedForDispatch(payoutId))
                .isInstanceOf(SettlementException.class)
                .hasMessageContaining("not found");
    }

    @Test
    void replayGuardAcceptsApprovedPayout() {
        when(payouts.find(payoutId)).thenReturn(Optional.of(row(SettlementPayoutState.APPROVED)));

        PayoutResponse.SellerPayout payout = service.requireApprovedForReplay(payoutId);

        assertThat(payout.state()).isEqualTo(SettlementPayoutState.APPROVED);
    }

    @ParameterizedTest
    @EnumSource(value = SettlementPayoutState.class,
            names = {"REQUESTED", "CONFIRMED", "FAILED", "CANCELLED", "SENT", "NEEDS_REVIEW", "UNKNOWN"})
    void replayGuardRejectsNonApprovedState(SettlementPayoutState state) {
        when(payouts.find(payoutId)).thenReturn(Optional.of(row(state)));

        assertThatThrownBy(() -> service.requireApprovedForReplay(payoutId))
                .isInstanceOf(SettlementException.class)
                .hasMessageContaining("already terminal");
    }

    @Test
    void replayGuardRejectsUnknownPayout() {
        when(payouts.find(payoutId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.requireApprovedForReplay(payoutId))
                .isInstanceOf(SettlementException.class)
                .hasMessageContaining("not found");
    }

    private SettlementPayoutRow row(SettlementPayoutState state) {
        return new SettlementPayoutRow(payoutId, sellerId, NOW, NOW.plusSeconds(60),
                10_000, 0, state, NOW, null, null, null);
    }
}
