package com.atlas.settlement.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import com.atlas.settlement.dto.response.PayoutResponse;
import com.atlas.settlement.exception.SettlementException;
import com.atlas.settlement.model.SettlementPayoutState;
import com.atlas.settlement.persistence.projection.SettlementProjections.SettlementPayoutRow;
import com.atlas.settlement.repository.SettlementJournalRepository;
import com.atlas.settlement.repository.SettlementPayoutRepository;
import com.atlas.settlement.repository.SettlementRefundReservationRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 수수료·보류 분해의 경계와 반올림 규칙을 고정한다. */
class SettlementPolicyTest {
    @Test
    void splitsGrossIntoFeeReserveAndSellerWithFloorRounding() {
        SettlementPolicy policy = new SettlementPolicy(1000, 1000); // 각 10%

        SettlementPolicy.Split split = policy.split(10_000);

        assertThat(split.feeAmountWon()).isEqualTo(1_000);
        assertThat(split.reserveAmountWon()).isEqualTo(1_000);
        assertThat(split.sellerAmountWon()).isEqualTo(8_000);
    }

    @Test
    void floorRoundingNeverInflatesSellerBeyondGross() {
        SettlementPolicy policy = new SettlementPolicy(333, 333);

        // 1,001 * 333 / 10000 = 33.33 -> floor 33 (반올림이면 34)
        SettlementPolicy.Split split = policy.split(1_001);

        assertThat(split.feeAmountWon()).isEqualTo(33);
        assertThat(split.reserveAmountWon()).isEqualTo(33);
        assertThat(split.feeAmountWon() + split.reserveAmountWon() + split.sellerAmountWon())
                .isEqualTo(1_001);
    }

    @Test
    void zeroRatesKeepEntireAmountWithSeller() {
        SettlementPolicy.Split split = new SettlementPolicy(0, 0).split(5_000);

        assertThat(split.feeAmountWon()).isZero();
        assertThat(split.reserveAmountWon()).isZero();
        assertThat(split.sellerAmountWon()).isEqualTo(5_000);
    }

    /** 요율 경계: 각 요율 0과 10,000 bps, 합계 10,000 bps는 받고 한 칸 바깥은 거절한다. */
    @Test
    void acceptsEveryRateBoundaryAndRejectsOneBeyond() {
        for (int[] invalid : new int[][] {{-1, 0}, {10_001, 0}, {0, -1}, {0, 10_001}, {5_000, 5_001}, {10_000, 1}}) {
            assertThatThrownBy(() -> new SettlementPolicy(invalid[0], invalid[1]))
                    .as("fee=%d reserve=%d", invalid[0], invalid[1])
                    .isInstanceOf(IllegalArgumentException.class);
        }
        SettlementPolicy allFee = new SettlementPolicy(10_000, 0);
        SettlementPolicy allReserve = new SettlementPolicy(0, 10_000);
        SettlementPolicy halves = new SettlementPolicy(5_000, 5_000);
        assertThat(allFee.feeRateBps()).isEqualTo(10_000);
        assertThat(allReserve.reserveRateBps()).isEqualTo(10_000);
        assertThat(halves.split(1_000).sellerAmountWon()).isZero();
    }

    /** 수수료 100%여도 판매자 몫 0원은 정상 분해다(음수만 거절). 합은 항상 gross다. */
    @Test
    void sellerShareMayBeExactlyZeroButTheSplitAlwaysSumsToGross() {
        SettlementPolicy.Split split = new SettlementPolicy(10_000, 0).split(1);

        assertThat(split.feeAmountWon()).isEqualTo(1);
        assertThat(split.sellerAmountWon()).isZero();
        assertThat(split.feeAmountWon() + split.reserveAmountWon() + split.sellerAmountWon())
                .isEqualTo(split.grossAmountWon());
    }

    /** 분해 결과는 직접 만들어도 합이 gross와 다르면 만들어지지 않는다(journal 분개 불변식). */
    @Test
    void splitRecordRefusesAnyBreakdownThatDoesNotSumToGross() {
        assertThatThrownBy(() -> new SettlementPolicy.Split(100, 10, 10, 81, 1000, 1000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SettlementPolicy.Split(100, 10, 10, 79, 1000, 1000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SettlementPolicy.Split(0, 0, 0, 0, 0, 0))
                .isInstanceOf(RuntimeException.class);
        assertThat(new SettlementPolicy.Split(100, 10, 10, 80, 1000, 1000).sellerAmountWon()).isEqualTo(80);
    }

    @Test
    void rejectsNonPositiveGross() {
        SettlementPolicy policy = new SettlementPolicy(100, 100);
        assertThatThrownBy(() -> policy.split(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.split(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Nested
    static class SettlementPayoutApprovalCandidateTest {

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

    @Nested
    static class SettlementPayoutStateGuardTest {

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
}
