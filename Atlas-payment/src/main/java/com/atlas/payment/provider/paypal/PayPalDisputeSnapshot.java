package com.atlas.payment.provider.paypal;

import java.math.BigDecimal;
import java.time.Instant;

/** 분쟁 하나의 provider 사실. seller transaction ID는 정확한 PayPal capture 식별자일 뿐이다. */
public record PayPalDisputeSnapshot(String disputeId, String status, String state, Instant updateTime,
        String sellerTransactionId, BigDecimal sellerTransactionAmount, String sellerTransactionCurrency,
        BigDecimal disputeAmount, String disputeCurrency, String outcomeCode, BigDecimal amountRefunded,
        String refundedCurrency) { }
