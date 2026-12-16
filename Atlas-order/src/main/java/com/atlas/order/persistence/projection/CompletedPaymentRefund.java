package com.atlas.order.persistence.projection;

import java.util.UUID;

public record CompletedPaymentRefund(UUID refundId, UUID sellerId, long amountWon, UUID paymentRefundOperationId) {
}
