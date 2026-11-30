package com.atlas.payment.service;

import com.atlas.payment.model.PaymentRefundState;
import com.atlas.payment.provider.paypal.PayPalDisputeSnapshot;
import com.atlas.payment.provider.paypal.PayPalRefundSnapshot;
import java.util.List;
import java.util.UUID;

/** Applies provider pull observations through payment domain validation with pull-only idempotency keys. */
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
