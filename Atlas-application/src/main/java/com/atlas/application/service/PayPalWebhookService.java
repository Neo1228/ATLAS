package com.atlas.application.service;

import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.order.service.OrderRefundService;
import com.atlas.order.service.OrderService;
import com.atlas.payment.dto.request.PaymentWebhookSignatureRequest;
import com.atlas.payment.dto.response.PaymentResponse;
import com.atlas.payment.dto.response.PaymentWebhookEventResponse;
import com.atlas.payment.dto.response.PaymentWebhookResponse;
import com.atlas.payment.exception.PaymentException;
import com.atlas.payment.service.PayPalWebhookRetryService;
import com.atlas.payment.service.PaymentService;
import java.util.Objects;
import org.springframework.stereotype.Service;

@Service
public class PayPalWebhookService {
    private final PaymentService payments;
    private final OrderService orders;
    private final CheckoutPaymentService checkoutPayments;
    private final OrderRefundService refunds;
    private final PayPalWebhookRetryService retries;

    public PayPalWebhookService(PaymentService payments,
            OrderService orders, CheckoutPaymentService checkoutPayments, OrderRefundService refunds,
            PayPalWebhookRetryService retries) {
        this.payments = Objects.requireNonNull(payments);
        this.orders = Objects.requireNonNull(orders);
        this.checkoutPayments = Objects.requireNonNull(checkoutPayments);
        this.refunds = Objects.requireNonNull(refunds);
        this.retries = Objects.requireNonNull(retries);
    }

    public void handle(PaymentWebhookSignatureRequest signature, String rawBody) {
        PaymentWebhookEventResponse event = payments.verifyPayPalWebhook(signature, rawBody);
        if (event == null) throw new PaymentException(PaymentException.Code.INVALID_REQUEST,
                "PayPal webhook verification returned no event");
        PaymentWebhookResponse result = processVerified(event);
        if (result.retryable()) {
            // 최소한의 재시도 레코드를 commit한 뒤에만 성공 응답을 반환한다.
            retries.enqueue(event);
        }
    }

    PaymentWebhookResponse processVerified(PaymentWebhookEventResponse event) {
        // payment 서비스가 webhook 처리 transaction을 소유한다. owner lock은 그 transaction을 감싼다.
        PaymentWebhookResponse result = payments.withPayPalWebhookOwnerLock(event,
                () -> payments.processVerifiedPayPalWebhook(event));
        if (result.providerAdjustmentId() != null) {
            refunds.applyProviderAdjustment(result.providerAdjustmentId());
        }
        if (result.refundOperationId() != null) {
            // 환불 반영은 주문·환불 process manager의 자기 transaction에서 실행해야 한다.
            // payment webhook transaction 안에서 부르면 REQUIRED 전파로 같은 transaction에 합쳐져
            // 정산 실패가 결제 webhook commit까지 rollback한다(ADR-0209).
            refunds.reconcilePayPalRefundResult(result.refundOperationId());
        }
        if (result.captureConfirmed() && result.paymentAttemptId() != null) {
            PaymentResponse payment = payments.findByAttemptId(result.paymentAttemptId());
            if (payment == null) throw new PaymentException(PaymentException.Code.ATTEMPT_NOT_FOUND,
                    "Payment attempt for PayPal webhook was not found");
            if (payment.checkoutId() != null) checkoutPayments.reconcile(payment.checkoutId(), event.eventId());
            if (payment.orderId() != null) orders.reconcilePayment(payment.orderId(), event.eventId());
        }
        return result;
    }

}
