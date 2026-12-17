package com.atlas.application.service;

import com.atlas.order.service.OrderRefundService;
import com.atlas.payment.dto.response.PaymentRefundResultResponse;
import com.atlas.payment.service.PaymentRefundResultOutboxService;
import java.util.Objects;
import org.springframework.stereotype.Service;

/** Kafka 환불 결과 event를 주문 환불 반영으로 처리하는 멱등 서비스. */
@Service
public class PaymentRefundResultEventService {
    private final OrderRefundService refunds;
    private final PaymentRefundResultOutboxService outbox;

    public PaymentRefundResultEventService(OrderRefundService refunds, PaymentRefundResultOutboxService outbox) {
        this.refunds = Objects.requireNonNull(refunds);
        this.outbox = Objects.requireNonNull(outbox);
    }

    public void apply(PaymentRefundResultResponse.Event event) {
        if (event == null || event.refundOperationId() == null || event.attemptId() == null
                || event.status() == null || event.amountWon() <= 0 || event.currency() == null
                || event.currency().isBlank() || event.aggregateVersion() < 1 || event.occurredAt() == null) {
            throw new IllegalArgumentException("Invalid payment refund result event");
        }
        refunds.reconcilePayPalRefund(event.refundOperationId());
        outbox.markDone(event.refundOperationId());
    }
}
