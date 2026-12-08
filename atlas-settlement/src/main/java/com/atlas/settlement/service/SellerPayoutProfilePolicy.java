package com.atlas.settlement.service;

import com.atlas.settlement.model.SellerPayoutProfile;
import java.util.Optional;
import java.util.UUID;

/** 판매자 지급 프로필의 상태 전이 결정을 소유한다. 저장과 외부 계정 확인은 호출자 몫이다. */
public interface SellerPayoutProfilePolicy {
    ConfigureDecision decideConfigure(Optional<SellerPayoutProfile> prior, UUID accountId,
            String countryCode, String currency);

    VerifyDecision decideVerify(SellerPayoutProfile profile, int expectedVersion);

    void requireDispatchable(SellerPayoutProfile profile);

    enum ConfigureDecision { SUBMIT, CONFIRM }

    enum VerifyDecision { VERIFY, ALREADY_ACTIVE }
}
