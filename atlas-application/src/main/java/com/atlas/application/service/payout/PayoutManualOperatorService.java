package com.atlas.application.service.payout;

import com.atlas.application.dto.request.SettlementHttpRequest;
import com.atlas.settlement.dto.response.PayoutResponse;
import com.atlas.settlement.service.PayoutManualOperator;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** HTTP request를 settlement의 수동 지급 계약으로 변환한다. */
@Service
public class PayoutManualOperatorService {
    private final PayoutManualOperator payouts;

    public PayoutManualOperatorService(PayoutManualOperator payouts) {
        this.payouts = Objects.requireNonNull(payouts);
    }

    public PayoutResponse.SellerPayout approve(UUID payoutId, String idempotencyKey, String actor, String reason) {
        return payouts.approve(payoutId, idempotencyKey, actor, reason);
    }

    public PayoutResponse.SellerPayout markSent(UUID payoutId, String idempotencyKey, String actor, String evidenceReference) {
        return payouts.markSent(payoutId, idempotencyKey, actor, evidenceReference);
    }

    public PayoutResponse.SellerPayout confirm(UUID payoutId, String idempotencyKey, String actor, String evidenceReference) {
        return payouts.confirm(payoutId, idempotencyKey, actor, evidenceReference);
    }

    public PayoutResponse.SellerPayout failBeforeDispatch(UUID payoutId, String idempotencyKey,
            String actor, String reason) {
        return payouts.failBeforeDispatch(payoutId, idempotencyKey, actor, reason);
    }

    public PayoutResponse.SellerPayout reconcileNoTransfer(UUID payoutId, String idempotencyKey,
            String actor, String evidenceReference) {
        return payouts.reconcileNoTransfer(payoutId, idempotencyKey, actor, evidenceReference);
    }

    public PayoutResponse.SellerPayout resolveProviderReview(UUID payoutId, String idempotencyKey,
            String actor, SettlementHttpRequest.PayoutProviderResolution request) {
        PayoutManualOperator.ProviderResolution.Outcome outcome = request.outcome()
                == SettlementHttpRequest.ProviderOutcome.PAID
                ? PayoutManualOperator.ProviderResolution.Outcome.PAID
                : PayoutManualOperator.ProviderResolution.Outcome.NOT_PAID;
        return payouts.resolveProviderReview(payoutId, idempotencyKey, actor,
                new PayoutManualOperator.ProviderResolution(outcome, request.evidenceReference(),
                        request.providerBatchId(), request.providerItemId(), request.providerAmountMinor(),
                        request.providerCurrency(), request.providerFeeMinor()));
    }
}
