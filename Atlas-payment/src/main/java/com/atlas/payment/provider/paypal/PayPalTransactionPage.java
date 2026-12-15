package com.atlas.payment.provider.paypal;

import java.math.BigDecimal;
import java.util.List;

/** PayPal Transaction Search 사실의 한정된 한 페이지. */
public record PayPalTransactionPage(List<PayPalTransactionRecord> transactions, int page, int pageSize,
        boolean hasMore) {
    public PayPalTransactionPage {
        transactions = List.copyOf(transactions);
    }

    public record PayPalTransactionRecord(String transactionId, String status, String eventCode,
            BigDecimal amount, String currency) { }
}
