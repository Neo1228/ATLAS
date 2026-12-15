package com.atlas.payment.persistence.projection;

import com.atlas.payment.model.ProviderAdjustmentKind;
import com.atlas.payment.model.ProviderAdjustmentStatus;
import java.util.UUID;

/** {@code creditedAdjustmentId}는 재입금({@code CREDIT_BACK}) 행이 되돌리는 역전 행이고, 다른 종류는 null 이다. */
public record ProviderAdjustment(
        UUID adjustmentId,
        ProviderAdjustmentKind kind,
        String providerResourceId,
        UUID attemptId,
        Long amountWon,
        ProviderAdjustmentStatus status,
        String reviewReason,
        UUID creditedAdjustmentId) {

    /** 진행 중인 분쟁 한 건과 그 결제 시도의 주인. 주문 하나면 orderId, checkout 이면 checkoutId 다. */
    public record DisputeHold(UUID adjustmentId, UUID orderId, UUID checkoutId, long amountWon) {
    }
}
