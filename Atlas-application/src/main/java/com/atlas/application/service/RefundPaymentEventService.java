package com.atlas.application.service;

import com.atlas.order.dto.response.RefundResponse;
import com.atlas.order.service.OrderRefundService;
import com.atlas.order.service.RefundPaymentOutboxService;
import com.atlas.payment.dto.response.PaymentRefundResponse;
import com.atlas.payment.service.PaymentService;
import java.util.Objects;
import org.springframework.stereotype.Service;

/** Kafka 환불 event를 payment provider 실행과 order 환불 반영으로 처리하는 멱등 서비스. */
@Service
public class RefundPaymentEventService {
    private final PaymentService payments;
    private final OrderRefundService refunds;
    private final RefundPaymentOutboxService outbox;

    public RefundPaymentEventService(PaymentService payments, OrderRefundService refunds,
            RefundPaymentOutboxService outbox) {
        this.payments = Objects.requireNonNull(payments);
        this.refunds = Objects.requireNonNull(refunds);
        this.outbox = Objects.requireNonNull(outbox);
    }

    public PaymentRefundResponse apply(RefundResponse.RefundEvent event) {
        if (event == null || event.refundId() == null || event.paymentOperationId() == null
                || event.orderId() == null || event.amountWon() <= 0
                || event.paymentIdempotencyKey() == null || event.paymentIdempotencyKey().isBlank()) {
            throw new IllegalArgumentException("Invalid refund payment event");
        }
        PaymentRefundResponse payment = event.checkoutId() == null
                ? payments.refundOrder(event.orderId(), event.paymentIdempotencyKey(), event.amountWon())
                : payments.refundCheckout(event.checkoutId(), event.paymentIdempotencyKey(), event.amountWon());
        if (payment == null || !event.paymentOperationId().equals(payment.refundOperationId())) {
            throw new IllegalStateException("Refund payment operation does not match the event");
        }
        refunds.reconcilePayPalRefundResult(payment.refundOperationId());
        outbox.markDone(event.refundId());
        return payment;
    }
}
