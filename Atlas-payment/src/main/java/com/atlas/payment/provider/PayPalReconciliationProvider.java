package com.atlas.payment.provider;

import com.atlas.payment.provider.paypal.PayPalDisputeSnapshot;
import com.atlas.payment.provider.paypal.PayPalRefundSnapshot;
import com.atlas.payment.provider.paypal.PayPalTransactionPage;
import java.time.Instant;
import java.util.List;

/** 대조에 쓰는 읽기 전용 PayPal 사실. 이 메서드들은 자금 이동 작업을 시작하지 않는다. */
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

