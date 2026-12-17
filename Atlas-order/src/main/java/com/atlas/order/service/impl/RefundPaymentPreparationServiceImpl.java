package com.atlas.order.service.impl;

import com.atlas.order.model.OrderRefundPaymentStatus;
import com.atlas.order.persistence.projection.RefundPreparationCommand;
import com.atlas.order.repository.OrderRefundRepository;
import com.atlas.order.service.RefundPaymentOutboxService;
import com.atlas.order.service.RefundPaymentPreparationService;
import com.atlas.payment.dto.response.PaymentRefundResponse;
import com.atlas.payment.service.PaymentService;
import com.atlas.settlement.dto.request.SettlementPostingRequest;
import com.atlas.settlement.service.SettlementService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class RefundPaymentPreparationServiceImpl implements RefundPaymentPreparationService {
    private static final Logger LOGGER = LoggerFactory.getLogger(RefundPaymentPreparationServiceImpl.class);
    private final OrderRefundRepository refunds;
    private final PaymentService payments;
    private final SettlementService settlement;
    private final RefundPaymentOutboxService outbox;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final boolean enabled;
    private final Duration leaseDuration;
    private final int maxAttempts;
    private final Duration retryBase;

    public RefundPaymentPreparationServiceImpl(OrderRefundRepository refunds, PaymentService payments,
            SettlementService settlement, RefundPaymentOutboxService outbox,
            PlatformTransactionManager transactionManager, Clock clock,
            @Value("${atlas.refund.preparation.enabled:false}") boolean enabled,
            @Value("${atlas.refund.preparation.lease-duration:PT30S}") Duration leaseDuration,
            @Value("${atlas.refund.preparation.max-attempts:8}") int maxAttempts,
            @Value("${atlas.refund.preparation.retry-base:PT1S}") Duration retryBase) {
        if (enabled && (outbox == null || !outbox.enabled())) {
            throw new IllegalArgumentException("refund preparation requires refund payment outbox");
        }
        if (leaseDuration == null || leaseDuration.isNegative() || leaseDuration.isZero()
                || maxAttempts < 1 || retryBase == null || retryBase.isNegative() || retryBase.isZero()) {
            throw new IllegalArgumentException("Invalid refund preparation settings");
        }
        this.refunds = Objects.requireNonNull(refunds);
        this.payments = Objects.requireNonNull(payments);
        this.settlement = Objects.requireNonNull(settlement);
        this.outbox = Objects.requireNonNull(outbox);
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.clock = Objects.requireNonNull(clock);
        this.enabled = enabled;
        this.leaseDuration = leaseDuration;
        this.maxAttempts = maxAttempts;
        this.retryBase = retryBase;
    }

    @Override
    public boolean enabled() {
        return enabled;
    }

    @Override
    public boolean prepare(UUID refundId) {
        if (refundId == null) return false;
        UUID leaseToken = UUID.randomUUID();
        Instant now = clock.instant();
        if (!refunds.claimPreparation(refundId, leaseToken, now, now.plus(leaseDuration))) return false;
        RefundPreparationCommand command = refunds.findPreparationCommand(refundId).orElse(null);
        if (command == null) {
            refunds.failPreparation(refundId, leaseToken, "REQUEST_MISSING", now, clock.instant(), maxAttempts);
            return false;
        }
        try {
            PaymentRefundResponse payment = preparePaymentOperation(command);
            if (payment == null || payment.refundOperationId() == null) {
                throw new IllegalStateException("Refund payment operation was not prepared");
            }
            settlement.reserveRefund(new SettlementPostingRequest.Refund(
                    command.orderId(), refundId, command.sellerId(), command.amountWon()));
            return Boolean.TRUE.equals(transactions.execute(status -> {
                refunds.linkPaymentOperation(refundId, payment.refundOperationId());
                refunds.updatePaymentStatus(refundId, OrderRefundServiceImpl.refundStatus(payment.status()));
                outbox.enqueue(refundId, payment.refundOperationId(), command.orderId(), command.checkoutId(),
                        command.amountWon(), command.paymentIdempotencyKey(), clock.instant());
                return refunds.markPreparationDone(refundId, leaseToken, clock.instant());
            }));
        } catch (RuntimeException failure) {
            recordFailure(command, refundId, leaseToken, failure);
            return false;
        }
    }

    @Override
    public int resumePending(int limit) {
        if (limit < 1) throw new IllegalArgumentException("limit must be positive");
        int changed = 0;
        for (UUID refundId : refunds.duePreparationIds(clock.instant(), limit)) {
            try {
                if (prepare(refundId)) changed++;
            } catch (RuntimeException failure) {
                LOGGER.warn("Refund preparation resume failed refundId={} failureType={}",
                        refundId, failure.getClass().getSimpleName());
            }
        }
        return changed;
    }

    @Override
    public long pendingCount() {
        return refunds.pendingPreparationCount();
    }

    @Override
    public double oldestPendingAgeSeconds() {
        return refunds.oldestPreparationAgeSeconds();
    }

    private PaymentRefundResponse preparePaymentOperation(RefundPreparationCommand command) {
        return command.checkoutId() == null
                ? payments.prepareRefundOrder(command.orderId(), command.paymentIdempotencyKey(), command.amountWon())
                : payments.prepareRefundCheckout(command.checkoutId(), command.paymentIdempotencyKey(),
                        command.amountWon());
    }

    private void recordFailure(RefundPreparationCommand command, UUID refundId, UUID leaseToken,
            RuntimeException failure) {
        Instant now = clock.instant();
        long exponent = Math.min(6, Math.max(0, refunds.preparationAttempts(refundId) - 1));
        Instant retryAt = now.plus(retryBase.multipliedBy(1L << exponent));
        String code = errorCode(failure);
        String status = refunds.failPreparation(refundId, leaseToken, code, retryAt, now, maxAttempts);
        if ("FAILED".equals(status)) {
            transactions.executeWithoutResult(tx -> refunds.updatePaymentStatus(refundId, OrderRefundPaymentStatus.FAILED));
            try {
                settlement.releaseRefundReservation(new SettlementPostingRequest.Refund(
                        command.orderId(), refundId, command.sellerId(), command.amountWon()));
            } catch (RuntimeException ignored) {
                // 예약 전에 실패했거나 이미 해제된 경우
            }
        }
        LOGGER.warn("Refund preparation failed refundId={} status={} failureType={}",
                refundId, status, failure.getClass().getSimpleName());
    }

    private static String errorCode(RuntimeException failure) {
        String code = failure.getClass().getSimpleName().toUpperCase(Locale.ROOT);
        return code.length() > 64 ? code.substring(0, 64) : code;
    }
}
