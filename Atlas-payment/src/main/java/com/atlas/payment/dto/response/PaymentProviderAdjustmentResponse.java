package com.atlas.payment.dto.response;

import com.atlas.payment.model.ProviderAdjustmentKind;
import com.atlas.payment.model.ProviderAdjustmentStatus;
import java.util.UUID;

/**
 * 판매자 원장에 반영할 provider 발 사건. 결제 시도의 주인(order 또는 checkout)을 함께 준다.
 * {@code creditedAdjustmentId}는 재입금이 되돌리는 역전(그 역전의 환불 분개 id)이고, 다른 종류는 null 이다.
 */
public record PaymentProviderAdjustmentResponse(
        UUID adjustmentId,
        ProviderAdjustmentKind kind,
        ProviderAdjustmentStatus status,
        UUID orderId,
        UUID checkoutId,
        Long amountWon,
        UUID creditedAdjustmentId) {
}
