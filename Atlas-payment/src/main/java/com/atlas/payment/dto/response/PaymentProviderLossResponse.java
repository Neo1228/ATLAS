package com.atlas.payment.dto.response;

import com.atlas.payment.model.ProviderAdjustmentKind;
import java.time.Instant;
import java.util.UUID;

/**
 * 판매자 원장에 차감 완료된 provider 분쟁·역전 한 건. 광고 전환 보정 대조용 읽기 계약이다.
 * {@code occurredAt}은 차감 완료(POSTED)로 바뀐 시각이다.
 */
public record PaymentProviderLossResponse(
        UUID adjustmentId,
        ProviderAdjustmentKind kind,
        UUID orderId,
        UUID checkoutId,
        long amountWon,
        Instant occurredAt) {
}
