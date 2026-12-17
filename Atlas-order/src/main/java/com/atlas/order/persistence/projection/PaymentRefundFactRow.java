package com.atlas.order.persistence.projection;

import java.util.UUID;

public record PaymentRefundFactRow(UUID paymentOperationId, UUID refundId, long amountWon, String paymentStatus) {
}
