package com.atlas.payment.service;

import com.atlas.payment.model.PaymentRefundState;
import com.atlas.payment.provider.paypal.PayPalDisputeSnapshot;
import com.atlas.payment.provider.paypal.PayPalRefundSnapshot;
import java.util.List;
import java.util.UUID;

/** pull 전용 idempotency key로 provider pull 관측을 payment 도메인 검증을 거쳐 적용한다. */
public interface PayPalPullReconciliationService {
    List<RefundCandidate> pendingRefunds(UUID afterOperationId, int limit);

    PullResult applyRefund(UUID operationId, PayPalRefundSnapshot snapshot, String factsHash);

    PullResult applyDispute(PayPalDisputeSnapshot snapshot, String factsHash);

    record RefundCandidate(UUID operationId, String providerRefundId, Long providerAmountMinor,
            String providerCurrency, PaymentRefundState state) { }

    record PullResult(boolean duplicate, UUID refundOperationId, UUID providerAdjustmentId) {
        public static PullResult duplicateResult() {
            return new PullResult(true, null, null);
        }

        public static PullResult ignored() {
            return new PullResult(false, null, null);
        }
    }
}
