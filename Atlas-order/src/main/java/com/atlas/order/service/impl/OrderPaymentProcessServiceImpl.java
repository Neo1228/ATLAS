package com.atlas.order.service.impl;

import com.atlas.admission.model.CheckoutSlotReleaseReason;
import com.atlas.admission.service.AdmissionService;
import com.atlas.inventory.dto.response.InventoryResponse;
import com.atlas.inventory.service.InventoryService;
import com.atlas.order.exception.OrderException;
import com.atlas.order.model.OrderSource;
import com.atlas.order.model.OrderState;
import com.atlas.order.model.PaymentProcessOutcome;
import com.atlas.order.model.PaymentProcessStatus;
import com.atlas.order.persistence.entity.OrderItem;
import com.atlas.order.persistence.entity.PurchaseOrder;
import com.atlas.order.persistence.projection.PaymentProcessRecord;
import com.atlas.order.repository.OrderItemRepository;
import com.atlas.order.repository.OrderRepository;
import com.atlas.order.repository.PaymentProcessRepository;
import com.atlas.order.service.OrderFulfillmentService;
import com.atlas.order.service.OrderPaymentProcessService;
import com.atlas.payment.dto.response.PaymentResponse;
import com.atlas.payment.model.PaymentState;
import com.atlas.payment.service.PaymentService;
import com.atlas.settlement.dto.request.SettlementPostingRequest;
import com.atlas.settlement.service.SettlementService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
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
public class OrderPaymentProcessServiceImpl implements OrderPaymentProcessService {
    private static final Logger LOGGER = LoggerFactory.getLogger(OrderPaymentProcessServiceImpl.class);

    static final int STEP_SETTLEMENT = 1;
    static final int STEP_INVENTORY = 2;
    static final int STEP_ADMISSION = 4;
    static final int STEP_FINALIZE = 8;
    static final int STEP_OWNER_APPLIED = 16;
    static final int STEP_PROVIDER_VOID = 32;

    private enum Step {
        PROVIDER_VOID(STEP_PROVIDER_VOID),
        SETTLEMENT(STEP_SETTLEMENT),
        INVENTORY(STEP_INVENTORY),
        ADMISSION(STEP_ADMISSION),
        FINALIZE(STEP_FINALIZE),
        OWNER_APPLIED(STEP_OWNER_APPLIED);

        private final int bit;

        Step(int bit) {
            this.bit = bit;
        }
    }

    private final PaymentProcessRepository processes;
    private final OrderRepository orders;
    private final OrderItemRepository items;
    private final OrderFulfillmentService fulfillment;
    private final InventoryService inventory;
    private final PaymentService payments;
    private final SettlementService settlement;
    private final AdmissionService admission;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final boolean enabled;
    private final Duration leaseDuration;
    private final int maxAttempts;
    private final Duration retryBase;

    public OrderPaymentProcessServiceImpl(PaymentProcessRepository processes, OrderRepository orders,
            OrderItemRepository items, OrderFulfillmentService fulfillment, InventoryService inventory,
            PaymentService payments, SettlementService settlement, AdmissionService admission,
            PlatformTransactionManager transactionManager, Clock clock,
            @Value("${atlas.order.payment-process.enabled:false}") boolean enabled,
            @Value("${atlas.order.payment-process.lease-duration:PT30S}") Duration leaseDuration,
            @Value("${atlas.order.payment-process.max-attempts:8}") int maxAttempts,
            @Value("${atlas.order.payment-process.retry-base:PT1S}") Duration retryBase) {
        this.processes = Objects.requireNonNull(processes);
        this.orders = Objects.requireNonNull(orders);
        this.items = Objects.requireNonNull(items);
        this.fulfillment = Objects.requireNonNull(fulfillment);
        this.inventory = Objects.requireNonNull(inventory);
        this.payments = Objects.requireNonNull(payments);
        this.settlement = Objects.requireNonNull(settlement);
        this.admission = Objects.requireNonNull(admission);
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
    public void schedule(UUID orderId, UUID attemptId, PaymentProcessOutcome outcome, boolean campaign, Instant now) {
        int required = requiredSteps(orderId, attemptId, outcome, campaign);
        if (!processes.schedule(orderId, attemptId, outcome, required, now)) {
            processes.find(orderId).filter(existing -> existing.outcome() != outcome).ifPresent(existing ->
                    LOGGER.warn("Order payment process ignores conflicting outcome orderId={} existingOutcome={} newOutcome={}",
                            orderId, existing.outcome(), outcome));
        }
    }

    private int requiredSteps(UUID orderId, UUID attemptId, PaymentProcessOutcome outcome, boolean campaign) {
        int required = STEP_FINALIZE | STEP_INVENTORY;
        if (outcome == PaymentProcessOutcome.PAID) {
            required |= STEP_SETTLEMENT;
        } else if (attemptId != null && providerVoidRequired(orderId)) {
            required |= STEP_PROVIDER_VOID;
        }
        if (campaign) required |= STEP_ADMISSION;
        if (attemptId != null) required |= STEP_OWNER_APPLIED;
        return required;
    }

    private boolean providerVoidRequired(UUID orderId) {
        PaymentResponse payment = payments.find(orderId);
        return payment != null && (payment.authorizationActive()
                || payment.state() == PaymentState.VOID_PENDING || payment.state() == PaymentState.AUTHORIZATION_PENDING
                || payment.state() == PaymentState.AUTHORIZED || payment.state() == PaymentState.CAPTURE_PENDING
                || payment.state() == PaymentState.UNKNOWN);
    }

    @Override
    public boolean process(UUID orderId) {
        UUID leaseToken = UUID.randomUUID();
        Instant now = clock.instant();
        if (!processes.claim(orderId, leaseToken, now, now.plus(leaseDuration))) return false;
        Optional<PaymentProcessRecord> current = processes.find(orderId);
        if (current.isEmpty() || current.get().status() != PaymentProcessStatus.PENDING) return false;
        PaymentProcessRecord record = current.get();
        int completed = record.completedSteps();
        try {
            for (Step step : Step.values()) {
                int bit = step.bit;
                if ((record.requiredSteps() & bit) == 0 || (completed & bit) != 0) continue;
                execute(record, step);
                if (!processes.completeStep(orderId, leaseToken, bit, clock.instant())) return false;
                completed |= bit;
            }
            if ((completed & record.requiredSteps()) == record.requiredSteps()) {
                return processes.markDone(orderId, leaseToken, clock.instant());
            }
            return false;
        } catch (ProviderVoidPendingException deferred) {
            processes.defer(orderId, leaseToken, "PROVIDER_VOID_PENDING",
                    clock.instant().plus(retryBase), clock.instant());
            return false;
        } catch (ProviderOutcomeChangedException changed) {
            processes.defer(orderId, leaseToken, "PROVIDER_OUTCOME_" + changed.outcome(), clock.instant(),
                    clock.instant());
            return process(orderId);
        } catch (RuntimeException failure) {
            recordFailure(record, leaseToken, failure);
            return false;
        }
    }

    @Override
    public int resumePending(int limit) {
        if (limit < 1) throw new IllegalArgumentException("limit must be positive");
        int changed = 0;
        for (UUID orderId : processes.dueOrderIds(limit, clock.instant())) {
            try {
                if (process(orderId)) changed++;
            } catch (RuntimeException failure) {
                LOGGER.warn("Order payment process resume failed orderId={} failureType={}",
                        orderId, failure.getClass().getSimpleName());
            }
        }
        return changed;
    }

    @Override
    public long pendingCount() {
        return processes.pendingCount();
    }

    private void execute(PaymentProcessRecord record, Step step) {
        switch (step) {
            case PROVIDER_VOID -> resolveProviderVoid(record);
            case SETTLEMENT -> recordSettlement(record);
            case INVENTORY -> changeInventory(record);
            case ADMISSION -> releaseAdmission(record.orderId());
            case FINALIZE -> finalizeOrder(record);
            case OWNER_APPLIED -> {
                if (record.attemptId() != null) payments.markOwnerApplied(record.attemptId());
            }
        }
    }

    /** 취소·실패로 닫는 authorization을 provider에서 해제하고 캡처 경쟁이 이기면 PAID로 다시 계획한다. */
    private void resolveProviderVoid(PaymentProcessRecord record) {
        if (record.attemptId() == null) throw new ProviderVoidPendingException();
        String key = "order-process-void:" + record.orderId() + ":" + record.attemptId();
        PaymentResponse payment = payments.reconcileForCancellation(record.orderId(), key + ":reconcile");
        if (payment.state() == PaymentState.CAPTURED) {
            replanPaid(record);
        }
        if (payment.state() == PaymentState.AUTHORIZED
                || (payment.state() == PaymentState.DECLINED && payment.authorizationActive())) {
            payment = payments.voidAuthorization(record.orderId(), key + ":void");
            if (payment.state() == PaymentState.CAPTURED) {
                replanPaid(record);
            }
        }
        if (payment.authorizationActive()
                || payment.state() == PaymentState.VOID_PENDING
                || payment.state() == PaymentState.AUTHORIZATION_PENDING
                || payment.state() == PaymentState.AUTHORIZED
                || payment.state() == PaymentState.CAPTURE_PENDING
                || payment.state() == PaymentState.UNKNOWN) {
            throw new ProviderVoidPendingException();
        }
    }

    private void replanPaid(PaymentProcessRecord record) {
        PurchaseOrder order = orders.findById(record.orderId())
                .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND, "Order not found"));
        UUID leaseToken = record.leaseToken();
        int required = requiredSteps(record.orderId(), record.attemptId(), PaymentProcessOutcome.PAID,
                order.source() == OrderSource.CAMPAIGN);
        if (leaseToken == null || !processes.replan(record.orderId(), leaseToken, record.attemptId(),
                PaymentProcessOutcome.PAID, required, clock.instant())) {
            throw new OrderException(OrderException.Code.CONFLICT, "Order process outcome cannot change after steps");
        }
        throw new ProviderOutcomeChangedException("PAID");
    }

    private void recordSettlement(PaymentProcessRecord record) {
        if (record.attemptId() == null) {
            throw new OrderException(OrderException.Code.CONFLICT, "Captured payment has no attempt id");
        }
        PurchaseOrder order = orders.findById(record.orderId())
                .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND, "Order not found"));
        List<OrderItem> orderItems = items.findByOrderOrderIdOrderBySkuIdAsc(record.orderId());
        if (orderItems.isEmpty()) {
            throw new OrderException(OrderException.Code.CONFLICT, "Captured order has no item snapshot");
        }
        UUID sellerId = orderItems.get(0).sellerId();
        long grossAmountWon = 0;
        for (OrderItem item : orderItems) {
            if (!sellerId.equals(item.sellerId())) {
                throw new OrderException(OrderException.Code.CONFLICT,
                        "Captured order contains multiple sellers");
            }
            grossAmountWon = Math.addExact(grossAmountWon, item.lineTotalWon());
        }
        if (!order.sellerId().equals(sellerId)) {
            throw new OrderException(OrderException.Code.CONFLICT, "Order seller mismatch");
        }
        settlement.recordCapture(new SettlementPostingRequest.Capture(
                record.orderId(), record.attemptId(), sellerId, grossAmountWon));
    }

    private void changeInventory(PaymentProcessRecord record) {
        List<InventoryResponse.Reservation> reservations = inventory.findReservations(record.orderId());
        if (reservations.isEmpty()) return;
        if (record.outcome() == PaymentProcessOutcome.PAID) {
            inventory.claimAll(record.orderId());
        } else {
            inventory.releaseAll(record.orderId());
        }
    }

    private void releaseAdmission(UUID orderId) {
        PurchaseOrder order = orders.findById(orderId)
                .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND, "Order not found"));
        if (order.source() != OrderSource.CAMPAIGN || order.campaignId() == null || order.ticketId() == null) {
            return;
        }
        admission.releaseCheckoutSlot(order.campaignId(), order.ticketId(),
                CheckoutSlotReleaseReason.INITIAL_AUTHORIZE_SUBMITTED);
    }

    private void finalizeOrder(PaymentProcessRecord record) {
        transactions.executeWithoutResult(status -> {
            PurchaseOrder order = orders.findWithLockByOrderId(record.orderId())
                    .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND, "Order not found"));
            OrderState target = record.outcome().targetState();
            if (order.state() != target) {
                order.updateState(target, record.attemptId(), clock.instant());
            }
            if (target == OrderState.PAID) {
                fulfillment.initialize(record.orderId());
            }
        });
    }

    private static final class ProviderVoidPendingException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private static final class ProviderOutcomeChangedException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        ProviderOutcomeChangedException(String outcome) {
            super(outcome);
        }

        String outcome() {
            return getMessage();
        }
    }

    private void recordFailure(PaymentProcessRecord record, UUID leaseToken, RuntimeException failure) {
        Instant now = clock.instant();
        long exponent = Math.min(6, Math.max(0, record.attempts() - 1));
        Instant retryAt = now.plus(retryBase.multipliedBy(1L << exponent));
        String code = failure.getClass().getSimpleName().toUpperCase(Locale.ROOT);
        if (code.length() > 64) code = code.substring(0, 64);
        processes.fail(record.orderId(), leaseToken, code, retryAt, now, maxAttempts);
        LOGGER.warn("Order payment process step failed orderId={} outcome={} completedSteps={} failureType={}",
                record.orderId(), record.outcome(), record.completedSteps(), failure.getClass().getSimpleName());
    }
}
