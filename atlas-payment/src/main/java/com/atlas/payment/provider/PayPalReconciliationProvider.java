package com.atlas.payment.provider;

import com.atlas.payment.provider.paypal.PayPalDisputeSnapshot;
import com.atlas.payment.provider.paypal.PayPalRefundSnapshot;
import com.atlas.payment.provider.paypal.PayPalTransactionPage;
import java.time.Instant;
import java.util.List;

/** Read-only PayPal facts used for reconciliation; these methods never initiate a money-moving operation. */
public interface PayPalReconciliationProvider {
    PayPalTransactionPage searchTransactions(Instant start, Instant end, int page);

    PayPalDisputeSnapshot getDispute(String disputeId);

    PayPalDisputePage listDisputes(Instant updatedAfter, Instant updatedBefore, int page);

    PayPalRefundSnapshot getRefundSnapshot(String refundId);

    record PayPalDisputePage(List<String> disputeIds, int page, boolean hasMore) {
        public PayPalDisputePage {
            disputeIds = List.copyOf(disputeIds);
        }
    }
}

