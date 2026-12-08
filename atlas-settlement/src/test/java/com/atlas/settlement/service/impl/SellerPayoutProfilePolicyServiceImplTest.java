package com.atlas.settlement.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.settlement.exception.SettlementException;
import com.atlas.settlement.model.SellerPayoutProfile;
import com.atlas.settlement.service.SellerPayoutProfilePolicy.ConfigureDecision;
import com.atlas.settlement.service.SellerPayoutProfilePolicy.VerifyDecision;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SellerPayoutProfilePolicyServiceImplTest {
    private static final UUID SELLER = UUID.randomUUID();
    private static final UUID ACCOUNT = UUID.randomUUID();
    private final SellerPayoutProfilePolicyServiceImpl policy = new SellerPayoutProfilePolicyServiceImpl();

    @Test
    void submitsWhenNoProfileExists() {
        assertThat(policy.decideConfigure(Optional.empty(), ACCOUNT, "US", "USD"))
                .isEqualTo(ConfigureDecision.SUBMIT);
    }

    @Test
    void confirmsOnlyWhenAccountCountryAndCurrencyMatch() {
        SellerPayoutProfile active = profile(SellerPayoutProfile.State.ACTIVE, 3, ACCOUNT, "US");

        assertThat(policy.decideConfigure(Optional.of(active), ACCOUNT, "US", "USD"))
                .isEqualTo(ConfigureDecision.CONFIRM);
        assertThat(policy.decideConfigure(Optional.of(active), UUID.randomUUID(), "US", "USD"))
                .isEqualTo(ConfigureDecision.SUBMIT);
        assertThat(policy.decideConfigure(Optional.of(active), ACCOUNT, "CA", "USD"))
                .isEqualTo(ConfigureDecision.SUBMIT);
    }

    @Test
    void refusesToConfirmSuspendedProfile() {
        SellerPayoutProfile suspended = profile(SellerPayoutProfile.State.SUSPENDED, 2, ACCOUNT, "US");

        assertThatThrownBy(() -> policy.decideConfigure(Optional.of(suspended), ACCOUNT, "US", "USD"))
                .isInstanceOf(SettlementException.class)
                .hasMessageContaining("Suspended");
    }

    @Test
    void verifyDecisionSeparatesNoOpPendingAndStale() {
        assertThat(policy.decideVerify(profile(SellerPayoutProfile.State.ACTIVE, 2, ACCOUNT, "US"), 2))
                .isEqualTo(VerifyDecision.ALREADY_ACTIVE);
        assertThat(policy.decideVerify(profile(SellerPayoutProfile.State.PENDING_REVIEW, 2, ACCOUNT, "US"), 2))
                .isEqualTo(VerifyDecision.VERIFY);
        assertThatThrownBy(() -> policy.decideVerify(profile(SellerPayoutProfile.State.PENDING_REVIEW, 2, ACCOUNT, "US"), 1))
                .isInstanceOf(SettlementException.class);
        assertThatThrownBy(() -> policy.decideVerify(profile(SellerPayoutProfile.State.SUSPENDED, 2, ACCOUNT, "US"), 2))
                .isInstanceOf(SettlementException.class);
    }

    @Test
    void dispatchRequiresActiveState() {
        policy.requireDispatchable(profile(SellerPayoutProfile.State.ACTIVE, 1, ACCOUNT, "US"));
        assertThatThrownBy(() -> policy.requireDispatchable(
                profile(SellerPayoutProfile.State.PENDING_REVIEW, 1, ACCOUNT, "US")))
                .isInstanceOf(SettlementException.class);
    }

    private static SellerPayoutProfile profile(SellerPayoutProfile.State state, int version, UUID accountId, String country) {
        return new SellerPayoutProfile(SELLER, accountId, country, "USD", state, version,
                Instant.parse("2026-11-22T00:00:00Z"), null, null);
    }
}
