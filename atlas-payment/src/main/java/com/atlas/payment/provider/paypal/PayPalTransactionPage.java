package com.atlas.payment.provider.paypal;

import java.math.BigDecimal;
import java.util.List;

/** One bounded page of PayPal Transaction Search facts. */
public record PayPalTransactionPage(List<PayPalTransactionRecord> transactions, int page, int pageSize,
        boolean hasMore) {
    public PayPalTransactionPage {
        transactions = List.copyOf(transactions);
    }

    public record PayPalTransactionRecord(String transactionId, String status, String eventCode,
            BigDecimal amount, String currency) { }
}
