package com.atlas.order.service.impl;

import com.atlas.catalog.service.SellerCouponService;
import com.atlas.order.dto.response.CartResponse;
import com.atlas.order.dto.response.ReservationWorkflowResponse;
import com.atlas.order.exception.OrderException;
import com.atlas.order.model.BuyerCheckoutState;
import com.atlas.order.model.LocationReservationState;
import com.atlas.order.model.LocationReservationWorkflowState;
import com.atlas.order.model.OrderState;
import com.atlas.order.model.PaymentProcessOutcome;
import com.atlas.order.persistence.entity.BuyerCheckout;
import com.atlas.order.persistence.entity.PurchaseOrder;
import com.atlas.order.repository.BuyerCheckoutRepository;
import com.atlas.order.repository.CheckoutFinalizerLeaseRepository;
import com.atlas.order.repository.OrderItemRepository;
import com.atlas.order.repository.OrderRefundRepository;
import com.atlas.order.model.OrderRefundPaymentStatus;
import com.atlas.order.dto.response.ClaimCompensationResponse;
import com.atlas.order.repository.OrderRepository;
import com.atlas.order.service.CartService;
import com.atlas.order.service.CheckoutFinalizationService;
import com.atlas.order.service.CheckoutPaymentProcessService;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.order.service.LocationReservationService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * SellerOrder별 workflow 예약이 staging된 뒤 Buyer checkout의 예약 intent를 확정한다.
 *
 * <p>원격 HTTP 호출은 DB transaction 안에서 실행하지 않는다. 저장된
 * {@code purchase_order.reservation_workflow_id} mapping이 모든 재시도의 기준이며,
 * 재시작한 process도 같은 workflow와 같은 원격 idempotency key를 재사용한다.
 */
@Service
@ConditionalOnProperty(name = "atlas.order-inventory-reservation.enabled", havingValue = "true")
public class CheckoutFinalizationServiceImpl implements CheckoutFinalizationService {
    private static final Logger LOGGER = LoggerFactory.getLogger(CheckoutFinalizationServiceImpl.class);
    private static final long FAILURE_LOG_INTERVAL_NANOS = Duration.ofMinutes(1).toNanos();
    private static final Duration FINALIZER_LEASE = Duration.ofSeconds(30);

    private final LocationReservationService coordinator;
    private final BuyerCheckoutRepository checkouts;
    private final CheckoutFinalizerLeaseRepository leases;
    private final OrderRepository orders;
    private final OrderItemRepository orderItems;
    private final OrderRefundRepository refunds;
    private final CartService carts;
    private final SellerCouponService sellerCoupons;
    private final CheckoutPaymentService checkoutPayments;
    private CheckoutPaymentProcessService checkoutProcess;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final LocationReservationServiceImpl.MetricsSnapshot reservationPendingSnapshot = new LocationReservationServiceImpl.MetricsSnapshot(Duration.ofSeconds(5));
    private final LocationReservationServiceImpl.MetricsSnapshot cancelPendingSnapshot = new LocationReservationServiceImpl.MetricsSnapshot(Duration.ofSeconds(5));
    private final LocationReservationServiceImpl.MetricsSnapshot inventoryClaimPendingSnapshot = new LocationReservationServiceImpl.MetricsSnapshot(Duration.ofSeconds(5));
    private long lastFailureLogNanos;

    public CheckoutFinalizationServiceImpl(LocationReservationService coordinator,
            BuyerCheckoutRepository checkouts, OrderRepository orders, OrderItemRepository orderItems,
            OrderRefundRepository refunds, CheckoutFinalizerLeaseRepository leases,
            CartService carts, SellerCouponService sellerCoupons, CheckoutPaymentService checkoutPayments,
            PlatformTransactionManager transactionManager, Clock clock) {
        this.coordinator = Objects.requireNonNull(coordinator);
        this.checkouts = Objects.requireNonNull(checkouts);
        this.leases = Objects.requireNonNull(leases);
        this.orders = Objects.requireNonNull(orders);
        this.orderItems = Objects.requireNonNull(orderItems);
        this.refunds = Objects.requireNonNull(refunds);
        this.carts = Objects.requireNonNull(carts);
        this.sellerCoupons = Objects.requireNonNull(sellerCoupons);
        this.checkoutPayments = Objects.requireNonNull(checkoutPayments);
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.clock = Objects.requireNonNull(clock);
    }

    @Autowired(required = false)
    void setCheckoutPaymentProcessService(CheckoutPaymentProcessService checkoutProcess) {
        this.checkoutProcess = checkoutProcess;
    }

    @Override
    public double oldestPendingAgeSeconds(BuyerCheckoutState state) {
        if (state != BuyerCheckoutState.RESERVATION_PENDING && state != BuyerCheckoutState.CANCEL_PENDING
                && state != BuyerCheckoutState.INVENTORY_CLAIM_PENDING) {
            throw new IllegalArgumentException("Unsupported checkout recovery state");
        }
        LocationReservationServiceImpl.MetricsSnapshot snapshot = switch (state) {
            case RESERVATION_PENDING -> reservationPendingSnapshot;
            case CANCEL_PENDING -> cancelPendingSnapshot;
            default -> inventoryClaimPendingSnapshot;
        };
        return snapshot.get(() -> {
            Instant oldestPendingAt = state == BuyerCheckoutState.CANCEL_PENDING
                    ? checkouts.findOldestRemoteCancellationRequestedAt()
                    : checkouts.findOldestRemoteCreatedAtByState(state);
            if (oldestPendingAt == null) return 0;
            return Math.max(0, Duration.between(oldestPendingAt, clock.instant()).toMillis() / 1000.0);
        });
    }

    @Override
    public long claimCompensationCount(OrderRefundPaymentStatus status) {
        if (status == null) throw new IllegalArgumentException("Refund status is required");
        return refunds.countClaimRejectedByPaymentStatus(status.name());
    }

    @Override
    public double oldestClaimCompensationAgeSeconds() {
        Instant oldest = refunds.oldestClaimRejectedPendingAt();
        if (oldest == null) return 0;
        return Math.max(0, Duration.between(oldest, clock.instant()).toMillis() / 1000.0);
    }

    @Override
    public List<ClaimCompensationResponse> pendingClaimCompensations(int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("Limit must be between 1 and 100");
        Instant now = clock.instant();
        return refunds.findPendingClaimCompensations(limit).stream()
                .map(row -> new ClaimCompensationResponse(row.checkoutId(),
                        Math.max(0, Duration.between(row.updatedAt(), now).toMillis() / 1000.0), row.refundStatus()))
                .toList();
    }

    @Override
    public void finalizeCheckout(UUID checkoutId) {
        settle(checkoutId, coordinator::retry, null);
    }

    // 복구 poll은 workflow 상태만 읽는다. 원격 재시도 시점은 coordinator recovery의 backoff가 결정한다.
    private void settle(UUID checkoutId, Function<UUID, ReservationWorkflowResponse.LocationReservation> observe,
                        UUID leaseOwner) {
        List<PurchaseOrder> childOrders = transactions.execute(status ->
                orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId));
        if (childOrders == null || childOrders.isEmpty()
                || childOrders.stream().anyMatch(order -> order.reservationWorkflowId() == null)) {
            throw new OrderException(OrderException.Code.CONFLICT,
                    "Checkout has no persisted reservation workflow mapping");
        }

        Map<UUID, ReservationWorkflowResponse.LocationReservation> outcomes = new HashMap<>();
        for (PurchaseOrder order : childOrders) {
            outcomes.put(order.orderId(), observe.apply(order.reservationWorkflowId()));
        }
        boolean failed = outcomes.values().stream().anyMatch(response ->
                response.status() == LocationReservationWorkflowState.FAILED || response.status() == LocationReservationWorkflowState.NEEDS_REVIEW);
        if (failed) {
            compensate(checkoutId, childOrders, leaseOwner);
            return;
        }
        Instant observedAt = clock.instant();
        boolean deadlinePassed = childOrders.stream()
                .anyMatch(order -> !observedAt.isBefore(order.checkoutExpiresAt()))
                || outcomes.values().stream().flatMap(response -> response.locations().stream())
                .anyMatch(location -> location.expiresAt() != null && !observedAt.isBefore(location.expiresAt()));
        if (deadlinePassed) {
            compensate(checkoutId, childOrders, leaseOwner);
            return;
        }
        boolean allReserved = outcomes.values().stream().allMatch(response ->
                response.status() == LocationReservationWorkflowState.RESERVED
                        && !response.locations().isEmpty()
                        && response.locations().stream().allMatch(location ->
                        location.status() == LocationReservationState.RESERVED && location.expiresAt() != null
                                && location.expiresAt().isAfter(clock.instant())));
        if (!allReserved) return;
        Instant remoteDeadline = outcomes.values().stream()
                .flatMap(response -> response.locations().stream())
                .map(location -> location.expiresAt())
                .min(Instant::compareTo).orElseThrow();

        transactions.execute(status -> {
            BuyerCheckout checkout = checkouts.findWithLockByCheckoutId(checkoutId)
                    .orElseThrow(() -> new OrderException(
                            OrderException.Code.NOT_FOUND, "Buyer checkout not found"));
            if (leaseOwner != null && !leases.holds(checkoutId, leaseOwner)) return null;
            List<PurchaseOrder> current = orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId);
            if (checkout.state() != BuyerCheckoutState.RESERVATION_PENDING
                    || current.isEmpty()
                    || current.stream().anyMatch(order -> order.state() != OrderState.RESERVATION_PENDING)) {
                return null;
            }
            Instant now = clock.instant();
            if (!now.isBefore(remoteDeadline)
                    || current.stream().anyMatch(order -> !now.isBefore(order.checkoutExpiresAt()))) return null;
            Instant checkoutDeadline = current.stream().map(PurchaseOrder::checkoutExpiresAt)
                    .min(Instant::compareTo).filter(deadline -> deadline.isBefore(remoteDeadline))
                    .orElse(remoteDeadline);
            current.forEach(order -> order.limitCheckoutExpiry(checkoutDeadline));
            current.forEach(order -> order.updateState(OrderState.RESERVED, order.paymentAttemptId(), now));
            checkout.update(BuyerCheckoutState.RESERVED, checkout.totalWon(), now);
            // 이 checkout에 staging된 snapshot과 정확히 일치할 때만 비우고, 이후의 장바구니 변경은 보존한다.
            CartResponse cart = carts.lockForCheckout(checkout.buyerRef());
            if (!cart.items().isEmpty() && CartCheckoutServiceImpl.cartMatchesOrderItemSnapshot(cart.items(), current, orderItems)) {
                carts.clearForCheckout(checkout.buyerRef());
            }
            return null;
        });
    }

    private void compensate(UUID checkoutId, List<PurchaseOrder> childOrders, UUID leaseOwner) {
        boolean terminal = true;
        for (PurchaseOrder order : childOrders) {
            ReservationWorkflowResponse.LocationReservation response = coordinator.cancel(order.reservationWorkflowId());
            if (response.status() != LocationReservationWorkflowState.FAILED
                    && response.status() != LocationReservationWorkflowState.CANCELLED
                    && response.status() != LocationReservationWorkflowState.NEEDS_REVIEW) {
                terminal = false;
            }
        }
        // NEEDS_REVIEW는 운영자가 정리할 terminal workflow다. checkout을 계속 PENDING으로 두면
        // finalizer queue head를 영구 점유하므로 주문은 FAILED로 닫고 workflow만 운영자에게 남긴다.
        if (!terminal) return;
        if (finishFailedCheckout(checkoutId, leaseOwner)) return;
        transactions.execute(status -> {
            BuyerCheckout checkout = checkouts.findWithLockByCheckoutId(checkoutId)
                    .orElseThrow(() -> new OrderException(
                            OrderException.Code.NOT_FOUND, "Buyer checkout not found"));
            if (leaseOwner != null && !leases.holds(checkoutId, leaseOwner)) return null;
            if (checkout.state() != BuyerCheckoutState.RESERVATION_PENDING) return null;
            Instant now = clock.instant();
            for (PurchaseOrder order : orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId)) {
                if (order.state() == OrderState.RESERVATION_PENDING) {
                    if (order.sellerCouponId() != null) {
                        sellerCoupons.releaseRedemption(order.sellerId(), order.sellerCouponId(), order.orderId(), now);
                    }
                    order.updateState(OrderState.FAILED, order.paymentAttemptId(), now);
                }
            }
            checkout.update(BuyerCheckoutState.FAILED, checkout.totalWon(), now);
            return null;
        });
    }

    @Override
    public int finalizeDue(int batchSize) {
        if (batchSize < 1) throw new IllegalArgumentException("Finalizer batch size must be positive");
        int finalized = 0;
        UUID owner = UUID.randomUUID();
        for (UUID checkoutId : leases.claim("RESERVATION_PENDING", batchSize, FINALIZER_LEASE, owner)) {
            if (!leases.renew(checkoutId, owner, FINALIZER_LEASE)) continue;
            try {
                List<PurchaseOrder> children = transactions.execute(status ->
                        orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId));
                if (children == null || children.isEmpty()
                        || children.stream().anyMatch(order -> order.reservationWorkflowId() == null)) {
                    failWithoutWorkflow(checkoutId, owner);
                    finalized++;
                    continue;
                }
                settle(checkoutId, coordinator::find, owner);
                finalized++;
            } catch (RuntimeException failure) {
                logFailure("finalize", checkoutId, failure);
            } finally {
                leases.release(checkoutId, owner);
            }
        }
        for (UUID checkoutId : leases.claim("CANCEL_PENDING", batchSize, FINALIZER_LEASE, owner)) {
            if (!leases.renew(checkoutId, owner, FINALIZER_LEASE)) continue;
            try {
                checkoutPayments.cancelOwned(checkoutId, "reservation-recovery:" + checkoutId, owner);
                finalized++;
            } catch (RuntimeException failure) {
                logFailure("cancel", checkoutId, failure);
            } finally {
                leases.release(checkoutId, owner);
            }
        }
        // 캡처는 성공했지만 원격 claim 기록이 늦은 checkout을 다시 진행한다. claim이 계속 PENDING이면
        // 다음 poll에서 재시도하고, CLAIMED가 되면 reconcile이 PAID/settlement로 전이한다. 원격 예약이
        // 영구 해제된 경우에만 compensateOwned가 seller별 환불과 정산 역분개를 시작한다.
        for (UUID checkoutId : leases.claim("INVENTORY_CLAIM_PENDING", batchSize, FINALIZER_LEASE, owner)) {
            if (!leases.renew(checkoutId, owner, FINALIZER_LEASE)) continue;
            try {
                checkoutPayments.reconcileOwned(checkoutId, "inventory-claim-recovery:" + checkoutId, owner);
                checkoutPayments.compensateOwned(checkoutId, owner);
                finalized++;
            } catch (RuntimeException failure) {
                logFailure("inventory-claim", checkoutId, failure);
            } finally {
                leases.release(checkoutId, owner);
            }
        }
        return finalized;
    }

    /** workflow mapping 없이 남은 checkout은 재시도로 복구할 수 없으므로 주문과 함께 terminal 실패로 정리한다. */
    private void failWithoutWorkflow(UUID checkoutId, UUID leaseOwner) {
        if (finishFailedCheckout(checkoutId, leaseOwner)) return;
        transactions.execute(status -> {
            BuyerCheckout checkout = checkouts.findWithLockByCheckoutId(checkoutId)
                    .orElseThrow(() -> new OrderException(
                            OrderException.Code.NOT_FOUND, "Buyer checkout not found"));
            if (leaseOwner != null && !leases.holds(checkoutId, leaseOwner)) return null;
            if (checkout.state() != BuyerCheckoutState.RESERVATION_PENDING) return null;
            Instant now = clock.instant();
            for (PurchaseOrder order : orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId)) {
                if (order.state() == OrderState.RESERVATION_PENDING) {
                    if (order.sellerCouponId() != null) {
                        sellerCoupons.releaseRedemption(order.sellerId(), order.sellerCouponId(), order.orderId(), now);
                    }
                    order.updateState(OrderState.FAILED, order.paymentAttemptId(), now);
                }
            }
            checkout.update(BuyerCheckoutState.FAILED, checkout.totalWon(), now);
            return null;
        });
    }

    private boolean finishFailedCheckout(UUID checkoutId, UUID leaseOwner) {
        if (checkoutProcess == null || !checkoutProcess.enabled()) return false;
        Boolean active = transactions.execute(status -> {
            BuyerCheckout checkout = checkouts.findWithLockByCheckoutId(checkoutId)
                    .orElseThrow(() -> new OrderException(
                            OrderException.Code.NOT_FOUND, "Buyer checkout not found"));
            if (leaseOwner != null && !leases.holds(checkoutId, leaseOwner)) return false;
            return checkout.state() == BuyerCheckoutState.RESERVATION_PENDING;
        });
        if (!Boolean.TRUE.equals(active)) return true;
        checkoutProcess.schedule(checkoutId, null, PaymentProcessOutcome.FAILED, clock.instant());
        checkoutProcess.process(checkoutId);
        return true;
    }

    private void logFailure(String stage, UUID checkoutId, RuntimeException failure) {
        long now = System.nanoTime();
        if (lastFailureLogNanos != 0 && now - lastFailureLogNanos < FAILURE_LOG_INTERVAL_NANOS) return;
        lastFailureLogNanos = now;
        LOGGER.warn("Checkout finalization {} failed for checkoutId={} failureType={}",
                stage, checkoutId, failure.getClass().getSimpleName());
    }

}
