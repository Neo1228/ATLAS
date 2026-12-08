package com.atlas.settlement.service.impl;

import com.atlas.settlement.model.PayoutDispatchRecord;
import com.atlas.settlement.service.PayoutDispatchAgePolicyService;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** ADR-0118의 배치 대기, unknown handoff, 보류 전 나이 한도를 계산한다. */
@Component
public class PayoutDispatchAgePolicyServiceImpl implements PayoutDispatchAgePolicyService {
    private final Duration maxUnknownAge;
    private final Duration maxWaitingAge;
    private final Duration maxHoldAge;

    public PayoutDispatchAgePolicyServiceImpl(
            @Value("${atlas.payment.paypal.payouts.worker.max-unknown-age:P29D}") Duration maxUnknownAge,
            @Value("${atlas.payment.paypal.payouts.worker.max-waiting-age:P60D}") Duration maxWaitingAge,
            @Value("${atlas.payment.paypal.payouts.worker.max-hold-age:P60D}") Duration maxHoldAge) {
        if (!positive(maxUnknownAge) || !positive(maxWaitingAge) || !positive(maxHoldAge)) {
            throw new IllegalArgumentException("Payout dispatch age limits must be positive");
        }
        this.maxUnknownAge = maxUnknownAge;
        this.maxWaitingAge = maxWaitingAge;
        this.maxHoldAge = maxHoldAge;
    }

    @Override
    public boolean exceeded(PayoutDispatchRecord record, boolean beforeHandoff, Instant now) {
        Duration limit = record.providerBatchId() != null ? maxWaitingAge : beforeHandoff ? maxHoldAge : maxUnknownAge;
        return Duration.between(record.firstEnqueuedAt(), now).compareTo(limit) >= 0;
    }

    private static boolean positive(Duration duration) {
        return !duration.isNegative() && !duration.isZero();
    }
}
