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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class PayPalWebhookService {
    private final PaymentService payments;
    private final OrderService orders;
    private final CheckoutPaymentService checkoutPayments;
    private final OrderRefundService refunds;
    private final PayPalWebhookRetryService retries;
    private final TransactionTemplate transactions;

    public PayPalWebhookService(PlatformTransactionManager transactionManager, PaymentService payments,
            OrderService orders, CheckoutPaymentService checkoutPayments, OrderRefundService refunds,
            PayPalWebhookRetryService retries) {
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager));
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
        PaymentWebhookResponse result = payments.withPayPalWebhookOwnerLock(event,
                () -> transactions.execute(status -> {
                    PaymentWebhookResponse webhookResult = payments.processVerifiedPayPalWebhook(event);
                    if (webhookResult.duplicate() || !webhookResult.accepted()) return webhookResult;
                    // PayPal 쪽에서 시작된 환불·역전은 기록과 판매자 원장 차감을 한 트랜잭션에 묶는다(ADR-0111).
                    if (webhookResult.providerAdjustmentId() != null)
                        refunds.applyProviderAdjustment(webhookResult.providerAdjustmentId());
                    return webhookResult;
                }));
        if (result.refundOperationId() != null) {
            // 환불 반영은 주문·환불 process manager의 자기 transaction에서 실행해야 한다.
            // payment webhook transaction 안에서 부르면 REQUIRED 전파로 같은 transaction에 합쳐져
            // 정산 실패가 결제 webhook commit까지 rollback한다(ADR-0209).
            refunds.reconcilePayPalRefund(result.refundOperationId());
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
