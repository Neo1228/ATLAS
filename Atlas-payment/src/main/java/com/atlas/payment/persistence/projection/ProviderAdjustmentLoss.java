package com.atlas.payment.persistence.projection;

import com.atlas.payment.model.ProviderAdjustmentKind;
import java.time.Instant;
import java.util.UUID;

/** 판매자 원장에 차감 완료된(POSTED) provider 분쟁·역전과 그 주인 주문·checkout. */
public record ProviderAdjustmentLoss(
        UUID adjustmentId,
        ProviderAdjustmentKind kind,
        UUID orderId,
        UUID checkoutId,
        long amountWon,
        Instant occurredAt) {
}
