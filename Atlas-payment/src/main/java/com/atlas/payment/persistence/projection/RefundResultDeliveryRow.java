package com.atlas.payment.persistence.projection;

import java.util.UUID;

public record RefundResultDeliveryRow(UUID refundOperationId, long amountWon, String resultStatus) {
}
