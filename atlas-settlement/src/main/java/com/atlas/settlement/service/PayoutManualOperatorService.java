package com.atlas.settlement.service;

import com.atlas.settlement.dto.response.PayoutResponse;
import java.util.UUID;

/** Provider를 호출하지 않는 legacy·예외 지급의 운영자 수동 경로. */
public interface PayoutManualOperatorService {
    PayoutResponse.SellerPayout approve(UUID payoutId, String idempotencyKey, String actor, String reason);

    PayoutResponse.SellerPayout markSent(UUID payoutId, String idempotencyKey, String actor, String evidenceReference);

    PayoutResponse.SellerPayout confirm(UUID payoutId, String idempotencyKey, String actor, String evidenceReference);

    PayoutResponse.SellerPayout failBeforeDispatch(UUID payoutId, String idempotencyKey, String actor, String reason);

    PayoutResponse.SellerPayout reconcileNoTransfer(UUID payoutId, String idempotencyKey,
            String actor, String evidenceReference);

    PayoutResponse.SellerPayout resolveProviderReview(UUID payoutId, String idempotencyKey,
            String actor, ProviderResolution request);

    record ProviderResolution(Outcome outcome, String evidenceReference, String providerBatchId,
            String providerItemId, Long providerAmountMinor, String providerCurrency, Long providerFeeMinor) {
        public enum Outcome { PAID, NOT_PAID }
    }
}
