package com.atlas.order.service.impl;

import com.atlas.catalog.service.SellerCouponService;
import com.atlas.inventory.dto.response.InventoryResponse;
import com.atlas.inventory.service.InventoryService;
import com.atlas.order.exception.OrderException;
import com.atlas.order.model.BuyerCheckoutState;
import com.atlas.order.model.LocationReservationState;
import com.atlas.order.model.LocationReservationWorkflowState;
import com.atlas.order.model.OrderState;
import com.atlas.order.model.PaymentProcessOutcome;
import com.atlas.order.model.PaymentProcessStatus;
import com.atlas.order.persistence.entity.BuyerCheckout;
import com.atlas.order.persistence.entity.OrderItem;
import com.atlas.order.persistence.entity.PurchaseOrder;
import com.atlas.order.persistence.projection.CheckoutPaymentProcessRecord;
import com.atlas.order.repository.BuyerCheckoutRepository;
import com.atlas.order.repository.CheckoutPaymentProcessRepository;
import com.atlas.order.repository.OrderItemRepository;
import com.atlas.order.repository.OrderRepository;
import com.atlas.order.service.CheckoutPaymentProcessService;
import com.atlas.order.service.LocationReservationService;
import com.atlas.order.service.OrderFulfillmentService;
import com.atlas.payment.dto.response.PaymentResponse;
import com.atlas.payment.model.PaymentState;
import com.atlas.payment.service.PaymentService;
import com.atlas.settlement.dto.request.SettlementPostingRequest;
import com.atlas.settlement.service.SettlementService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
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
public class CheckoutPaymentProcessServiceImpl implements CheckoutPaymentProcessService {
    private static final Logger LOGGER = LoggerFactory.getLogger(CheckoutPaymentProcessServiceImpl.class);

    static final int STEP_SETTLEMENT = 1;
    static final int STEP_INVENTORY = 2;
    static final int STEP_COUPON = 4;
    static final int STEP_FINALIZE = 8;
    static final int STEP_OWNER_APPLIED = 16;
    static final int STEP_REMOTE_CLAIM = 32;
    static final int STEP_REMOTE_RELEASE = 64;
    static final int STEP_PROVIDER_VOID = 128;

    private enum Step {
        PROVIDER_VOID(STEP_PROVIDER_VOID),
        SETTLEMENT(STEP_SETTLEMENT),
        REMOTE_CLAIM(STEP_REMOTE_CLAIM),
        REMOTE_RELEASE(STEP_REMOTE_RELEASE),
        INVENTORY(STEP_INVENTORY),
        COUPON(STEP_COUPON),
        FINALIZE(STEP_FINALIZE),
        OWNER_APPLIED(STEP_OWNER_APPLIED);

        private final int bit;

        Step(int bit) {
            this.bit = bit;
        }
    }

    private final CheckoutPaymentProcessRepository processes;
    private final BuyerCheckoutRepository checkouts;
    private final OrderRepository orders;
    private final OrderItemRepository items;
    private final OrderFulfillmentService fulfillment;
    private final InventoryService inventory;
    private final SellerCouponService sellerCoupons;
    private final Optional<LocationReservationService> locationReservations;
    private final PaymentService payments;
    private final SettlementService settlement;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final boolean enabled;
    private final Duration leaseDuration;
    private final int maxAttempts;
    private final Duration retryBase;

    public CheckoutPaymentProcessServiceImpl(CheckoutPaymentProcessRepository processes,
            BuyerCheckoutRepository checkouts, OrderRepository orders, OrderItemRepository items,
            OrderFulfillmentService fulfillment, InventoryService inventory, SellerCouponService sellerCoupons,
            Optional<LocationReservationService> locationReservations,
            PaymentService payments, SettlementService settlement, PlatformTransactionManager transactionManager,
            Clock clock,
            @Value("${atlas.checkout.payment-process.enabled:false}") boolean enabled,
            @Value("${atlas.checkout.payment-process.lease-duration:PT30S}") Duration leaseDuration,
            @Value("${atlas.checkout.payment-process.max-attempts:8}") int maxAttempts,
            @Value("${atlas.checkout.payment-process.retry-base:PT1S}") Duration retryBase) {
        this.processes = Objects.requireNonNull(processes);
        this.checkouts = Objects.requireNonNull(checkouts);
        this.orders = Objects.requireNonNull(orders);
        this.items = Objects.requireNonNull(items);
        this.fulfillment = Objects.requireNonNull(fulfillment);
        this.inventory = Objects.requireNonNull(inventory);
        this.sellerCoupons = Objects.requireNonNull(sellerCoupons);
        this.locationReservations = Objects.requireNonNull(locationReservations);
        this.payments = Objects.requireNonNull(payments);
        this.settlement = Objects.requireNonNull(settlement);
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
    public void schedule(UUID checkoutId, UUID attemptId, PaymentProcessOutcome outcome, Instant now) {
        int required = requiredSteps(checkoutId, attemptId, outcome);
        if (!processes.schedule(checkoutId, attemptId, outcome, required, now)) {
            processes.find(checkoutId).filter(existing -> existing.outcome() != outcome).ifPresent(existing ->
                    LOGGER.warn("Checkout payment process ignores conflicting outcome checkoutId={} existingOutcome={} newOutcome={}",
                            checkoutId, existing.outcome(), outcome));
        }
    }

    private int requiredSteps(UUID checkoutId, UUID attemptId, PaymentProcessOutcome outcome) {
        int required = STEP_FINALIZE | STEP_INVENTORY | STEP_COUPON;
        boolean remote = orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId).stream()
                .anyMatch(order -> order.reservationWorkflowId() != null);
        if (outcome == PaymentProcessOutcome.PAID) {
            required |= STEP_SETTLEMENT;
            if (remote) required |= STEP_REMOTE_CLAIM;
        } else {
            if (remote) required |= STEP_REMOTE_RELEASE;
            if (attemptId != null && providerVoidRequired(checkoutId)) required |= STEP_PROVIDER_VOID;
        }
        if (attemptId != null) required |= STEP_OWNER_APPLIED;
        return required;
    }

    private boolean providerVoidRequired(UUID checkoutId) {
        PaymentResponse payment = payments.findCheckout(checkoutId);
        return payment != null && (payment.authorizationActive()
                || payment.state() == PaymentState.VOID_PENDING || payment.state() == PaymentState.AUTHORIZATION_PENDING
                || payment.state() == PaymentState.AUTHORIZED || payment.state() == PaymentState.CAPTURE_PENDING
                || payment.state() == PaymentState.UNKNOWN);
    }

    @Override
    public boolean process(UUID checkoutId) {
        UUID leaseToken = UUID.randomUUID();
        Instant now = clock.instant();
        if (!processes.claim(checkoutId, leaseToken, now, now.plus(leaseDuration))) return false;
        Optional<CheckoutPaymentProcessRecord> current = processes.find(checkoutId);
        if (current.isEmpty() || current.get().status() != PaymentProcessStatus.PENDING) return false;
        CheckoutPaymentProcessRecord record = current.get();
        int completed = record.completedSteps();
        try {
            for (Step step : Step.values()) {
                int bit = step.bit;
                if ((record.requiredSteps() & bit) == 0 || (completed & bit) != 0) continue;
                execute(record, step);
                if (!processes.completeStep(checkoutId, leaseToken, bit, clock.instant())) return false;
                completed |= bit;
            }
            if ((completed & record.requiredSteps()) == record.requiredSteps()) {
                return processes.markDone(checkoutId, leaseToken, clock.instant());
            }
            return false;
        } catch (RemoteClaimPendingException deferred) {
            processes.defer(checkoutId, leaseToken, "REMOTE_CLAIM_PENDING",
                    clock.instant().plus(retryBase), clock.instant());
            return false;
        } catch (ProviderVoidPendingException deferred) {
            processes.defer(checkoutId, leaseToken, "PROVIDER_VOID_PENDING",
                    clock.instant().plus(retryBase), clock.instant());
            return false;
        } catch (ProviderOutcomeChangedException changed) {
            processes.defer(checkoutId, leaseToken, "PROVIDER_OUTCOME_" + changed.outcome(), clock.instant(),
                    clock.instant());
            return process(checkoutId);
        } catch (RemoteReleasePendingException deferred) {
            processes.defer(checkoutId, leaseToken, "REMOTE_RELEASE_PENDING",
                    clock.instant().plus(retryBase), clock.instant());
            return false;
        } catch (RemoteClaimRejectedException rejected) {
            processes.abandon(checkoutId, leaseToken, "REMOTE_CLAIM_REJECTED", clock.instant());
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
        for (UUID checkoutId : processes.dueCheckoutIds(limit, clock.instant())) {
            try {
                if (process(checkoutId)) changed++;
            } catch (RuntimeException failure) {
                LOGGER.warn("Checkout payment process resume failed checkoutId={} failureType={}",
                        checkoutId, failure.getClass().getSimpleName());
            }
        }
        return changed;
    }

    @Override
    public long pendingCount() {
        return processes.pendingCount();
    }

    private void execute(CheckoutPaymentProcessRecord record, Step step) {
        switch (step) {
            case PROVIDER_VOID -> resolveProviderVoid(record);
            case SETTLEMENT -> recordSettlement(record);
            case REMOTE_CLAIM -> verifyRemoteClaim(record);
            case REMOTE_RELEASE -> releaseRemoteReservations(record);
            case INVENTORY -> changeInventory(record);
            case COUPON -> changeCoupons(record);
            case FINALIZE -> finalizeCheckout(record);
            case OWNER_APPLIED -> {
                if (record.attemptId() != null) payments.markOwnerApplied(record.attemptId());
            }
        }
    }

    /**
     * 취소 요청이 끝난 대상의 authorization을 provider에서 해제한다. 이 단계는 다른 금전·재고 단계보다 먼저
     * 실행하므로 아직 적용한 효과가 없다. 승인이 캡처로 확정된 경쟁에서는 목표 outcome을 PAID로 바꿔
     * 같은 process를 처음부터 다시 실행한다. 결과가 아직 불명확하면 lease를 반납하고 backoff 뒤 재시도한다.
     */
    private void resolveProviderVoid(CheckoutPaymentProcessRecord record) {
        if (record.attemptId() == null) throw new ProviderVoidPendingException();
        String key = "checkout-process-void:" + record.checkoutId() + ":" + record.attemptId();
        PaymentResponse payment = payments.reconcileCheckoutForCancellation(record.checkoutId(), key + ":reconcile");
        if (payment.state() == PaymentState.CAPTURED) {
            replanPaid(record);
        }
        if (payment.state() == PaymentState.AUTHORIZED
                || (payment.state() == PaymentState.DECLINED && payment.authorizationActive())) {
            payment = payments.voidCheckoutAuthorization(record.checkoutId(), key + ":void");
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

    private void replanPaid(CheckoutPaymentProcessRecord record) {
        UUID leaseToken = record.leaseToken();
        int required = requiredSteps(record.checkoutId(), record.attemptId(), PaymentProcessOutcome.PAID);
        if (leaseToken == null || !processes.replan(record.checkoutId(), leaseToken, record.attemptId(),
                PaymentProcessOutcome.PAID, required, clock.instant())) {
            throw new OrderException(OrderException.Code.CONFLICT, "Checkout process outcome cannot change after steps");
        }
        throw new ProviderOutcomeChangedException("PAID");
    }

    private void recordSettlement(CheckoutPaymentProcessRecord record) {
        if (record.attemptId() == null) {
            throw new OrderException(OrderException.Code.CONFLICT, "Captured payment has no attempt id");
        }
        BuyerCheckout checkout = checkouts.findById(record.checkoutId())
                .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND, "Checkout not found"));
        List<PurchaseOrder> children = orders.findAllByCheckoutIdOrderBySellerIdAsc(record.checkoutId());
        if (children.isEmpty()) throw new OrderException(OrderException.Code.CONFLICT, "Checkout has no orders");
        List<SettlementPostingRequest.SellerOrderAllocation> allocations = new ArrayList<>();
        long total = 0;
        for (PurchaseOrder order : children) {
            List<OrderItem> orderItems = items.findByOrderOrderIdOrderBySkuIdAsc(order.orderId());
            if (orderItems.isEmpty()) {
                throw new OrderException(OrderException.Code.CONFLICT, "Order has no immutable items");
            }
            long amount = 0;
            for (OrderItem item : orderItems) {
                if (!order.sellerId().equals(item.sellerId())) {
                    throw new OrderException(OrderException.Code.CONFLICT, "Order item seller mismatch");
                }
                amount = Math.addExact(amount, item.lineTotalWon());
            }
            total = Math.addExact(total, amount);
            allocations.add(new SettlementPostingRequest.SellerOrderAllocation(
                    order.orderId(), order.sellerId(), amount));
        }
        if (total != checkout.totalWon()) {
            throw new OrderException(OrderException.Code.CONFLICT, "Checkout item total mismatch");
        }
        settlement.recordCheckoutCapture(new SettlementPostingRequest.CheckoutSettlement(
                record.checkoutId(), record.attemptId(), total, allocations));
    }

    private void changeInventory(CheckoutPaymentProcessRecord record) {
        for (PurchaseOrder order : orders.findAllByCheckoutIdOrderBySellerIdAsc(record.checkoutId())) {
            List<InventoryResponse.Reservation> reservations = inventory.findReservations(order.orderId());
            if (reservations.isEmpty()) continue;
            if (record.outcome() == PaymentProcessOutcome.PAID) {
                inventory.claimAll(order.orderId());
            } else {
                inventory.releaseAll(order.orderId());
            }
        }
    }

    private void changeCoupons(CheckoutPaymentProcessRecord record) {
        Instant now = clock.instant();
        for (PurchaseOrder order : orders.findAllByCheckoutIdOrderBySellerIdAsc(record.checkoutId())) {
            if (order.sellerCouponId() == null) continue;
            if (record.outcome() == PaymentProcessOutcome.PAID) {
                sellerCoupons.redeemRedemption(order.sellerId(), order.sellerCouponId(), order.orderId(), now);
            } else {
                sellerCoupons.releaseRedemption(order.sellerId(), order.sellerCouponId(), order.orderId(), now);
            }
        }
    }

    private void finalizeCheckout(CheckoutPaymentProcessRecord record) {
        transactions.executeWithoutResult(status -> {
            BuyerCheckout checkout = checkouts.findWithLockByCheckoutId(record.checkoutId())
                    .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND, "Checkout not found"));
            List<PurchaseOrder> children = orders.findAllByCheckoutIdOrderBySellerIdAsc(record.checkoutId());
            if (children.isEmpty()) throw new OrderException(OrderException.Code.CONFLICT, "Checkout has no orders");
            Instant now = clock.instant();
            if (record.outcome() == PaymentProcessOutcome.PAID) {
                for (PurchaseOrder order : children) {
                    if (order.state() != OrderState.PAID) {
                        order.updateState(OrderState.PAID, record.attemptId(), now);
                        fulfillment.initialize(order.orderId());
                    }
                }
                checkout.update(BuyerCheckoutState.PAID, checkout.totalWon(), now);
                return;
            }
            OrderState terminalOrder = record.outcome().targetState();
            BuyerCheckoutState terminalCheckout = switch (record.outcome()) {
                case CANCELLED -> BuyerCheckoutState.CANCELLED;
                case EXPIRED -> BuyerCheckoutState.EXPIRED;
                case FAILED -> BuyerCheckoutState.FAILED;
                case PAID -> throw new IllegalStateException("PAID outcome handled above");
            };
            for (PurchaseOrder order : children) {
                if (order.state() != OrderState.CANCELLED && order.state() != OrderState.FAILED) {
                    order.updateState(terminalOrder, record.attemptId(), now);
                }
            }
            checkout.update(terminalCheckout, checkout.totalWon(), now);
        });
    }


    private void releaseRemoteReservations(CheckoutPaymentProcessRecord record) {
        LocationReservationService coordinator = locationReservations.orElseThrow(() -> new OrderException(
                OrderException.Code.CONFLICT, "Remote inventory reservation service is unavailable"));
        boolean pending = false;
        for (PurchaseOrder order : orders.findAllByCheckoutIdOrderBySellerIdAsc(record.checkoutId())) {
            if (order.reservationWorkflowId() == null) continue;
            var response = coordinator.cancel(order.reservationWorkflowId());
            boolean terminal = response.status() == LocationReservationWorkflowState.FAILED
                    || response.status() == LocationReservationWorkflowState.CANCELLED
                    || response.status() == LocationReservationWorkflowState.NEEDS_REVIEW;
            boolean allReleased = !response.locations().isEmpty()
                    && response.locations().stream().allMatch(location ->
                    location.status() == LocationReservationState.RELEASED);
            if (!terminal && !allReleased) pending = true;
        }
        if (pending) throw new RemoteReleasePendingException();
    }

    private void verifyRemoteClaim(CheckoutPaymentProcessRecord record) {
        LocationReservationService coordinator = locationReservations.orElseThrow(() -> new OrderException(
                OrderException.Code.CONFLICT, "Remote inventory reservation service is unavailable"));
        boolean pending = false;
        boolean rejected = false;
        for (PurchaseOrder order : orders.findAllByCheckoutIdOrderBySellerIdAsc(record.checkoutId())) {
            if (order.reservationWorkflowId() == null) continue;
            LocationReservationWorkflowState status = coordinator.find(order.reservationWorkflowId()).status();
            if (status == LocationReservationWorkflowState.CLAIMED) continue;
            if (status == LocationReservationWorkflowState.FAILED
                    || status == LocationReservationWorkflowState.CANCELLED
                    || status == LocationReservationWorkflowState.NEEDS_REVIEW) {
                rejected = true;
                continue;
            }
            pending = true;
        }
        if (!pending && !rejected) return;
        markInventoryClaimPending(record);
        if (rejected) throw new RemoteClaimRejectedException();
        throw new RemoteClaimPendingException();
    }

    private void markInventoryClaimPending(CheckoutPaymentProcessRecord record) {
        transactions.executeWithoutResult(status -> {
            BuyerCheckout checkout = checkouts.findWithLockByCheckoutId(record.checkoutId())
                    .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND, "Checkout not found"));
            if (checkout.state() == BuyerCheckoutState.PAID || checkout.state() == BuyerCheckoutState.FAILED
                    || checkout.state() == BuyerCheckoutState.CANCELLED || checkout.state() == BuyerCheckoutState.EXPIRED) {
                return;
            }
            Instant now = clock.instant();
            for (PurchaseOrder order : orders.findAllByCheckoutIdOrderBySellerIdAsc(record.checkoutId())) {
                if (order.state() != OrderState.PAID) {
                    order.updateState(OrderState.INVENTORY_CLAIM_PENDING, record.attemptId(), now);
                }
            }
            checkout.update(BuyerCheckoutState.INVENTORY_CLAIM_PENDING, checkout.totalWon(), now);
        });
    }

    private static final class RemoteClaimPendingException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private static final class RemoteReleasePendingException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private static final class RemoteClaimRejectedException extends RuntimeException {
        private static final long serialVersionUID = 1L;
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

    private void recordFailure(CheckoutPaymentProcessRecord record, UUID leaseToken, RuntimeException failure) {
        Instant now = clock.instant();
        long exponent = Math.min(6, Math.max(0, record.attempts() - 1));
        Instant retryAt = now.plus(retryBase.multipliedBy(1L << exponent));
        String code = failure.getClass().getSimpleName().toUpperCase(Locale.ROOT);
        if (code.length() > 64) code = code.substring(0, 64);
        processes.fail(record.checkoutId(), leaseToken, code, retryAt, now, maxAttempts);
        LOGGER.warn("Checkout payment process step failed checkoutId={} outcome={} completedSteps={} failureType={}",
                record.checkoutId(), record.outcome(), record.completedSteps(), failure.getClass().getSimpleName());
    }
}
