package com.atlas.settlement.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.settlement.exception.SettlementException;
import com.atlas.settlement.model.SellerPayoutProfile.ConfigureDecision;
import com.atlas.settlement.model.SellerPayoutProfile.State;
import com.atlas.settlement.model.SellerPayoutProfile.VerifyDecision;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SellerPayoutProfileTest {
    private static final UUID SELLER = UUID.randomUUID();
    private static final UUID ACCOUNT = UUID.randomUUID();

    @Test
    void submitsWhenNoProfileExists() {
        assertThat(SellerPayoutProfile.decideConfigure(Optional.empty(), ACCOUNT, "US", "USD"))
                .isEqualTo(ConfigureDecision.SUBMIT);
    }

    @Test
    void confirmsOnlyWhenAccountCountryAndCurrencyMatch() {
        SellerPayoutProfile active = profile(State.ACTIVE, 3, ACCOUNT, "US");

        assertThat(SellerPayoutProfile.decideConfigure(Optional.of(active), ACCOUNT, "US", "USD"))
                .isEqualTo(ConfigureDecision.CONFIRM);
        assertThat(SellerPayoutProfile.decideConfigure(Optional.of(active), UUID.randomUUID(), "US", "USD"))
                .isEqualTo(ConfigureDecision.SUBMIT);
        assertThat(SellerPayoutProfile.decideConfigure(Optional.of(active), ACCOUNT, "CA", "USD"))
                .isEqualTo(ConfigureDecision.SUBMIT);
    }

    @Test
    void refusesToConfirmSuspendedProfile() {
        SellerPayoutProfile suspended = profile(State.SUSPENDED, 2, ACCOUNT, "US");

        assertThatThrownBy(() -> SellerPayoutProfile.decideConfigure(Optional.of(suspended), ACCOUNT, "US", "USD"))
                .isInstanceOf(SettlementException.class)
                .hasMessageContaining("Suspended");
    }

    @Test
    void verifyDecisionSeparatesNoOpPendingAndStale() {
        assertThat(profile(State.ACTIVE, 2, ACCOUNT, "US").decideVerify(2))
                .isEqualTo(VerifyDecision.ALREADY_ACTIVE);
        assertThat(profile(State.PENDING_REVIEW, 2, ACCOUNT, "US").decideVerify(2))
                .isEqualTo(VerifyDecision.VERIFY);
        assertThatThrownBy(() -> profile(State.PENDING_REVIEW, 2, ACCOUNT, "US").decideVerify(1))
                .isInstanceOf(SettlementException.class);
        assertThatThrownBy(() -> profile(State.SUSPENDED, 2, ACCOUNT, "US").decideVerify(2))
                .isInstanceOf(SettlementException.class);
    }

    @Test
    void dispatchRequiresActiveState() {
        profile(State.ACTIVE, 1, ACCOUNT, "US").requireDispatchable();
        assertThatThrownBy(() -> profile(State.PENDING_REVIEW, 1, ACCOUNT, "US").requireDispatchable())
                .isInstanceOf(SettlementException.class);
    }

    private static SellerPayoutProfile profile(State state, int version, UUID accountId, String country) {
        return new SellerPayoutProfile(SELLER, accountId, country, "USD", state, version,
                Instant.parse("2026-11-22T00:00:00Z"), null, null);
    }
}
