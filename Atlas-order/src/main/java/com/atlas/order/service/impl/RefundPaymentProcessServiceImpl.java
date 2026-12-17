package com.atlas.order.service.impl;

import com.atlas.inventory.service.InventoryService;
import com.atlas.order.exception.OrderException;
import com.atlas.order.model.OrderRefundPaymentStatus;
import com.atlas.order.model.PaymentProcessStatus;
import com.atlas.order.persistence.projection.RefundProcessRecord;
import com.atlas.order.persistence.projection.RefundRecord;
import com.atlas.order.repository.OrderItemRepository;
import com.atlas.order.repository.OrderRefundRepository;
import com.atlas.order.repository.OrderRepository;
import com.atlas.order.repository.OrderReturnRepository;
import com.atlas.order.repository.RefundPaymentProcessRepository;
import com.atlas.order.service.LocationRestockService;
import com.atlas.order.service.RefundPaymentProcessService;
import com.atlas.payment.service.PaymentService;
import com.atlas.settlement.dto.request.SettlementPostingRequest;
import com.atlas.settlement.service.SettlementService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class RefundPaymentProcessServiceImpl implements RefundPaymentProcessService {
    private static final Logger LOGGER = LoggerFactory.getLogger(RefundPaymentProcessServiceImpl.class);

    static final int STEP_INVENTORY = 1;
    static final int STEP_SETTLEMENT = 2;
    static final int STEP_FINALIZE = 4;
    static final int STEP_RELEASE = 8;
    static final int STEP_OWNER_APPLIED = 16;

    private enum Step {
        INVENTORY(STEP_INVENTORY),
        SETTLEMENT(STEP_SETTLEMENT),
        FINALIZE(STEP_FINALIZE),
        RELEASE(STEP_RELEASE),
        OWNER_APPLIED(STEP_OWNER_APPLIED);

        private final int bit;

        Step(int bit) {
            this.bit = bit;
        }
    }

    private final RefundPaymentProcessRepository processes;
    private final OrderRefundRepository refunds;
    private final SettlementService settlement;
    private final PaymentService payments;
    private final OrderRefundServiceImpl.RefundLedger ledger;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final boolean enabled;
    private final Duration leaseDuration;
    private final int maxAttempts;
    private final Duration retryBase;

    public RefundPaymentProcessServiceImpl(RefundPaymentProcessRepository processes,
            OrderRepository orders, OrderItemRepository items, OrderRefundRepository refunds,
            OrderReturnRepository returns, InventoryService inventory, SettlementService settlement,
            PaymentService payments, Optional<LocationRestockService> restockService,
            PlatformTransactionManager transactionManager, Clock clock,
            @Value("${atlas.refund.payment-process.enabled:false}") boolean enabled,
            @Value("${atlas.refund.payment-process.lease-duration:PT30S}") Duration leaseDuration,
            @Value("${atlas.refund.payment-process.max-attempts:8}") int maxAttempts,
            @Value("${atlas.refund.payment-process.retry-base:PT1S}") Duration retryBase) {
        this.processes = Objects.requireNonNull(processes);
        this.refunds = Objects.requireNonNull(refunds);
        this.settlement = Objects.requireNonNull(settlement);
        this.payments = Objects.requireNonNull(payments);
        this.ledger = new OrderRefundServiceImpl.RefundLedger(Objects.requireNonNull(orders), Objects.requireNonNull(items), refunds,
                Objects.requireNonNull(inventory), settlement, Objects.requireNonNull(returns),
                Objects.requireNonNull(clock), Objects.requireNonNull(restockService));
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.clock = Objects.requireNonNull(clock);
        this.enabled = enabled;
        this.leaseDuration = Objects.requireNonNull(leaseDuration);
        this.maxAttempts = maxAttempts;
        this.retryBase = Objects.requireNonNull(retryBase);
    }

    @Override
    public boolean enabled() {
        return enabled;
    }

    @Override
    public void schedule(UUID refundId, UUID paymentOperationId, OrderRefundPaymentStatus outcome, Instant now) {
        if (outcome != OrderRefundPaymentStatus.COMPLETED && outcome != OrderRefundPaymentStatus.FAILED) {
            throw new IllegalArgumentException("Refund process outcome must be COMPLETED or FAILED");
        }
        int required = STEP_OWNER_APPLIED;
        if (outcome == OrderRefundPaymentStatus.COMPLETED) {
            required |= STEP_INVENTORY | STEP_SETTLEMENT | STEP_FINALIZE;
        } else {
            required |= STEP_RELEASE;
        }
        if (!processes.schedule(refundId, paymentOperationId, outcome, required, now)) {
            processes.find(refundId).filter(existing -> existing.outcome() != outcome).ifPresent(existing ->
                    LOGGER.warn("Refund process ignores conflicting outcome refundId={} existingOutcome={} newOutcome={}",
                            refundId, existing.outcome(), outcome));
        }
    }

    @Override
    public boolean process(UUID refundId) {
        UUID leaseToken = UUID.randomUUID();
        Instant now = clock.instant();
        if (!processes.claim(refundId, leaseToken, now, now.plus(leaseDuration))) return false;
        Optional<RefundProcessRecord> current = processes.find(refundId);
        if (current.isEmpty() || current.get().status() != PaymentProcessStatus.PENDING) return false;
        RefundProcessRecord record = current.get();
        int completed = record.completedSteps();
        try {
            for (Step step : Step.values()) {
                int bit = step.bit;
                if ((record.requiredSteps() & bit) == 0 || (completed & bit) != 0) continue;
                execute(record, step);
                if (!processes.completeStep(refundId, leaseToken, bit, clock.instant())) return false;
                completed |= bit;
            }
            if ((completed & record.requiredSteps()) == record.requiredSteps()) {
                return processes.markDone(refundId, leaseToken, clock.instant());
            }
            return false;
        } catch (RuntimeException failure) {
            recordFailure(record, leaseToken, failure);
            return false;
        }
    }

    @Override
    public int resumePending(int limit) {
        if (limit < 1) throw new IllegalArgumentException("limit must be positive");
        int changed = 0;
        for (UUID refundId : processes.dueRefundIds(limit, clock.instant())) {
            try {
                if (process(refundId)) changed++;
            } catch (RuntimeException failure) {
                LOGGER.warn("Refund process resume failed refundId={} failureType={}",
                        refundId, failure.getClass().getSimpleName());
            }
        }
        return changed;
    }

    @Override
    public long pendingCount() {
        return processes.pendingCount();
    }

    private void execute(RefundProcessRecord record, Step step) {
        switch (step) {
            case INVENTORY -> restoreInventory(record);
            case SETTLEMENT -> ledger.recordSettlement(refund(record));
            case FINALIZE -> finalizeStatus(record);
            case RELEASE -> releaseReservation(record);
            case OWNER_APPLIED -> payments.markRefundApplied(record.paymentOperationId());
        }
    }

    private void restoreInventory(RefundProcessRecord record) {
        RefundRecord refund = refund(record);
        transactions.executeWithoutResult(status -> ledger.restoreInventory(refund, true));
    }

    private void finalizeStatus(RefundProcessRecord record) {
        RefundRecord refund = refund(record);
        transactions.executeWithoutResult(status -> ledger.finalizeStatus(refund));
    }

    private void releaseReservation(RefundProcessRecord record) {
        RefundRecord refund = refund(record);
        settlement.releaseRefundReservation(new SettlementPostingRequest.Refund(
                refund.orderId(), refund.refundId(), refund.sellerId(), refund.recordedAmountWon()));
    }

    private RefundRecord refund(RefundProcessRecord record) {
        return refunds.findByRefundId(record.refundId())
                .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND, "Order refund request not found"));
    }

    private void recordFailure(RefundProcessRecord record, UUID leaseToken, RuntimeException failure) {
        Instant now = clock.instant();
        long exponent = Math.min(6, Math.max(0, record.attempts() - 1));
        Instant retryAt = now.plus(retryBase.multipliedBy(1L << exponent));
        String code = failure.getClass().getSimpleName().toUpperCase(Locale.ROOT);
        if (code.length() > 64) code = code.substring(0, 64);
        processes.fail(record.refundId(), leaseToken, code, retryAt, now, maxAttempts);
        LOGGER.warn("Refund process step failed refundId={} outcome={} completedSteps={} failureType={}",
                record.refundId(), record.outcome(), record.completedSteps(), failure.getClass().getSimpleName());
    }
}
