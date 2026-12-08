package com.atlas.settlement.model;

import com.atlas.settlement.exception.SettlementException;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Non-secret projection of the recipient account and provider eligibility snapshot. */
public record SellerPayoutProfile(
        UUID sellerId,
        UUID recipientAccountId,
        String countryCode,
        String payoutCurrency,
        State state,
        int profileVersion,
        Instant updatedAt,
        Instant verifiedAt,
        String verifiedBy) {
    public enum State {
        PENDING_REVIEW,
        ACTIVE,
        SUSPENDED
    }

    public enum ConfigureDecision { SUBMIT, CONFIRM }

    public enum VerifyDecision { VERIFY, ALREADY_ACTIVE }

    /** 같은 계정·국가·통화면 재확인, 하나라도 다르면 새 version 제출로 판정한다. */
    public static ConfigureDecision decideConfigure(Optional<SellerPayoutProfile> prior, UUID accountId,
            String countryCode, String currency) {
        if (prior.isEmpty()) return ConfigureDecision.SUBMIT;
        SellerPayoutProfile profile = prior.get();
        if (!profile.recipientAccountId().equals(accountId)
                || !profile.countryCode().equals(countryCode)
                || !profile.payoutCurrency().equals(currency)) {
            return ConfigureDecision.SUBMIT;
        }
        if (profile.state() == State.SUSPENDED) {
            throw conflict("Suspended payout profile requires operator review");
        }
        return ConfigureDecision.CONFIRM;
    }

    /** version이 같아야 검증하고, ACTIVE는 no-op, PENDING_REVIEW만 전이한다. */
    public VerifyDecision decideVerify(int expectedVersion) {
        if (profileVersion != expectedVersion) {
            throw conflict("Payout profile changed; review the latest version");
        }
        if (state == State.ACTIVE) return VerifyDecision.ALREADY_ACTIVE;
        if (state != State.PENDING_REVIEW) {
            throw conflict("Only a payout profile pending review can be verified");
        }
        return VerifyDecision.VERIFY;
    }

    public void requireDispatchable() {
        if (state != State.ACTIVE) {
            throw conflict("Seller payout profile is not active");
        }
    }

    private static SettlementException conflict(String message) {
        return new SettlementException(SettlementException.Code.CONFLICT, message);
    }
}
