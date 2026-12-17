package com.atlas.payment.dto.response;

import com.atlas.payment.model.PaymentRefundResultStatus;
import java.util.UUID;

public final class PaymentReconciliationResponse {
    private PaymentReconciliationResponse() {
    }

    /** 결과 event 전달 완료로 표시된 환불 결과 대사용 사실. */
    public record RefundResultDelivery(UUID refundOperationId, long amountWon, PaymentRefundResultStatus resultStatus) {
    }
}
