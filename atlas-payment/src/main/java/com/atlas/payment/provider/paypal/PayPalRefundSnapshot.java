package com.atlas.payment.provider.paypal;

import java.math.BigDecimal;

/** Read-only status facts for a refund whose provider resource ID is already known locally. */
public record PayPalRefundSnapshot(String refundId, String status, BigDecimal amount, String currency) { }
