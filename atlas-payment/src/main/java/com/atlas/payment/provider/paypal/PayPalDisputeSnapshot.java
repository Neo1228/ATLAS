package com.atlas.payment.provider.paypal;

import java.math.BigDecimal;
import java.time.Instant;

/** Provider facts for one dispute; seller transaction ID is an exact PayPal capture identifier only. */
public record PayPalDisputeSnapshot(String disputeId, String status, String state, Instant updateTime,
        String sellerTransactionId, BigDecimal sellerTransactionAmount, String sellerTransactionCurrency,
        BigDecimal disputeAmount, String disputeCurrency, String outcomeCode, BigDecimal amountRefunded,
        String refundedCurrency) { }
