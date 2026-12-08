package com.atlas.settlement.service.impl;

import com.atlas.settlement.exception.SettlementException;
import com.atlas.settlement.model.SellerPayoutProfile;
import com.atlas.settlement.service.SellerPayoutProfilePolicy;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** 지급 프로필의 상태 전이 규칙만 계산한다. persistence와 account/provider 호출은 application orchestration이 맡는다. */
@Component
public class SellerPayoutProfilePolicyServiceImpl implements SellerPayoutProfilePolicy {
    @Override
    public ConfigureDecision decideConfigure(Optional<SellerPayoutProfile> prior, UUID accountId,
            String countryCode, String currency) {
        if (prior.isEmpty()) return ConfigureDecision.SUBMIT;
        SellerPayoutProfile profile = prior.get();
        if (!profile.recipientAccountId().equals(accountId)
                || !profile.countryCode().equals(countryCode)
                || !profile.payoutCurrency().equals(currency)) {
            return ConfigureDecision.SUBMIT;
        }
        if (profile.state() == SellerPayoutProfile.State.SUSPENDED) {
            throw conflict("Suspended payout profile requires operator review");
        }
        return ConfigureDecision.CONFIRM;
    }

    @Override
    public VerifyDecision decideVerify(SellerPayoutProfile profile, int expectedVersion) {
        if (profile.profileVersion() != expectedVersion) {
            throw conflict("Payout profile changed; review the latest version");
        }
        if (profile.state() == SellerPayoutProfile.State.ACTIVE) return VerifyDecision.ALREADY_ACTIVE;
        if (profile.state() != SellerPayoutProfile.State.PENDING_REVIEW) {
            throw conflict("Only a payout profile pending review can be verified");
        }
        return VerifyDecision.VERIFY;
    }

    @Override
    public void requireDispatchable(SellerPayoutProfile profile) {
        if (profile.state() != SellerPayoutProfile.State.ACTIVE) {
            throw conflict("Seller payout profile is not active");
        }
    }

    private static SettlementException conflict(String message) {
        return new SettlementException(SettlementException.Code.CONFLICT, message);
    }
}
