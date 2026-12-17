package com.atlas.application.service;

import com.atlas.application.exception.ApplicationException;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.dto.response.ClaimCompensationResponse;
import com.atlas.order.model.BuyerCheckoutState;
import com.atlas.order.service.CheckoutFinalizationService;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.order.service.OrderRefundService;
import com.atlas.payment.dto.response.PaymentRefundResponse;
import com.atlas.payment.model.PaymentRefundState;
import com.atlas.payment.service.PaymentService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** claim 보상 checkout의 운영자 조회와 FAILED 환불 재시도. */
@Service
@ConditionalOnProperty(name = "atlas.order-inventory-reservation.enabled", havingValue = "true")
public class ClaimCompensationOperatorService {
    private static final Logger LOGGER = LoggerFactory.getLogger(ClaimCompensationOperatorService.class);

    private final CheckoutPaymentService checkoutPayments;
    private final CheckoutFinalizationService finalizer;
    private final OrderRefundService orderRefunds;
    private final PaymentService payments;
    private final MeterRegistry meters;

    public ClaimCompensationOperatorService(CheckoutPaymentService checkoutPayments,
            CheckoutFinalizationService finalizer, OrderRefundService orderRefunds, PaymentService payments,
            MeterRegistry meters) {
        this.checkoutPayments = Objects.requireNonNull(checkoutPayments);
        this.finalizer = Objects.requireNonNull(finalizer);
        this.orderRefunds = Objects.requireNonNull(orderRefunds);
        this.payments = Objects.requireNonNull(payments);
        this.meters = Objects.requireNonNull(meters);
    }

    public List<ClaimCompensationResponse> pending(int limit) {
        if (limit < 1 || limit > 100) {
            throw new ApplicationException(ApplicationException.Code.INVALID_REQUEST,
                    "Claim compensation limit must be between 1 and 100");
        }
        return finalizer.pendingClaimCompensations(limit);
    }

    public CheckoutResponse retry(UUID checkoutId, String actor) {
        if (checkoutId == null || actor == null || actor.isBlank() || actor.length() > 128) {
            throw new ApplicationException(ApplicationException.Code.INVALID_REQUEST,
                    "Checkout and operator are required");
        }
        CheckoutResponse current = checkoutPayments.find(checkoutId);
        if (current.state() != BuyerCheckoutState.INVENTORY_CLAIM_PENDING) {
            throw new ApplicationException(ApplicationException.Code.CONFLICT,
                    "Checkout is not awaiting claim compensation");
        }
        List<UUID> operations;
        try {
            operations = orderRefunds.retryClaimRejectedRefunds(checkoutId, actor);
        } catch (RuntimeException failure) {
            retryRequestCounter("failed").increment();
            throw failure;
        }
        retryRequestCounter(operations.isEmpty() ? "noop" : "started").increment();
        for (UUID operationId : operations) {
            try {
                payments.retryRefundOperation(operationId);
                orderRefunds.reconcilePayPalRefundResult(operationId);
                PaymentRefundResponse result = payments.findRefundOperation(operationId);
                retryOperationCounter(result == null ? "pending" : resultLabel(result.status())).increment();
            } catch (RuntimeException failure) {
                retryOperationCounter("failed").increment();
                LOGGER.warn("Claim compensation retry failed operationId={} failureType={}",
                        operationId, failure.getClass().getSimpleName());
            }
        }
        return checkoutPayments.find(checkoutId);
    }

    private Counter retryRequestCounter(String result) {
        return Counter.builder("atlas.order.inventory.claim_compensation.retry.requests")
                .tag("result", result).register(meters);
    }

    private Counter retryOperationCounter(String result) {
        return Counter.builder("atlas.order.inventory.claim_compensation.retry.operations")
                .tag("result", result).register(meters);
    }

    private static String resultLabel(PaymentRefundState state) {
        return switch (state) {
            case COMPLETED -> "completed";
            case FAILED -> "failed";
            default -> "pending";
        };
    }
}
