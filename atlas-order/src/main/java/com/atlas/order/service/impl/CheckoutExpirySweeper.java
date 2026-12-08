package com.atlas.order.service.impl;

import com.atlas.inventory.service.InventoryService;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.exception.OrderException;
import com.atlas.order.model.BuyerCheckoutState;
import com.atlas.order.model.OrderState;
import com.atlas.order.persistence.entity.BuyerCheckout;
import com.atlas.order.persistence.entity.PurchaseOrder;
import com.atlas.order.repository.BuyerCheckoutRepository;
import com.atlas.order.repository.ExpirySweepLockRepository;
import com.atlas.order.repository.OrderRepository;
import com.atlas.order.service.ExpirySweepPolicy;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.BiConsumer;
import org.springframework.data.domain.Limit;
import org.springframework.transaction.support.TransactionTemplate;

/** 만료된 checkout을 한 replica에서만 훑어 취소·만료로 닫습니다. */
class CheckoutExpirySweeper {
    private final BuyerCheckoutRepository checkouts;
    private final OrderRepository orders;
    private final InventoryService inventory;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final ExpirySweepPolicy policy;
    private final ExpirySweepLockRepository lock;
    private final BiConsumer<PurchaseOrder, Instant> releaseCoupon;
    private final RemoteCancellation finishRemoteCancellation;

    CheckoutExpirySweeper(BuyerCheckoutRepository checkouts, OrderRepository orders, InventoryService inventory,
            TransactionTemplate transactions, Clock clock, ExpirySweepPolicy policy, ExpirySweepLockRepository lock,
            BiConsumer<PurchaseOrder, Instant> releaseCoupon, RemoteCancellation finishRemoteCancellation) {
        this.checkouts = checkouts;
        this.orders = orders;
        this.inventory = inventory;
        this.transactions = transactions;
        this.clock = clock;
        this.policy = policy;
        this.lock = lock;
        this.releaseCoupon = releaseCoupon;
        this.finishRemoteCancellation = finishRemoteCancellation;
    }

    int expireDueCheckouts() {
        // Same reasoning as expireDueOrders: one replica per tick, others skip.
        if (lock == null) return sweepExpiredCheckouts();
        return lock.runExclusive("checkouts", this::sweepExpiredCheckouts).orElse(0);
    }

    private int sweepExpiredCheckouts() {
        Instant now = clock.instant();
        long deadline = System.nanoTime() + policy.timeBudget().toNanos();
        List<UUID> due = orders.findExpiredCheckoutIds(OrderState.RESERVED, now, Limit.of(policy.batchSize()));
        int expired = 0;
        for (UUID checkoutId : due) {
            if (System.nanoTime() >= deadline) break;
            Integer changed = transactions.execute(status -> {
                BuyerCheckout checkout = checkouts.findWithLockByCheckoutId(checkoutId)
                        .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND, "Checkout not found"));
                if (checkout.state() != BuyerCheckoutState.RESERVED) {
                    return 0;
                }
                Instant sweepNow = clock.instant();
                List<PurchaseOrder> children = orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId);
                if (children.isEmpty() || children.stream().anyMatch(order -> order.state() != OrderState.RESERVED
                        || order.checkoutExpiresAt() == null || sweepNow.isBefore(order.checkoutExpiresAt()))) {
                    return 0;
                }
                if (children.stream().anyMatch(order -> order.reservationWorkflowId() != null)) {
                    checkout.markExpiryCancellation();
                    for (PurchaseOrder order : children) {
                        order.updateState(OrderState.CANCEL_PENDING, order.paymentAttemptId(), sweepNow);
                    }
                    checkout.update(BuyerCheckoutState.CANCEL_PENDING, checkout.totalWon(), sweepNow);
                    return 2;
                }
                for (PurchaseOrder order : children) {
                    inventory.releaseAll(order.orderId());
                    releaseCoupon.accept(order, clock.instant());
                    order.updateState(OrderState.EXPIRED, order.paymentAttemptId(), clock.instant());
                }
                checkout.update(BuyerCheckoutState.EXPIRED, checkout.totalWon(), clock.instant());
                return 1;
            });
            if (changed != null && changed == 2) {
                finishRemoteCancellation.finish(checkoutId, BuyerCheckoutState.EXPIRED, OrderState.EXPIRED, null);
            }
            expired += changed == null ? 0 : (changed == 2 ? 1 : changed);
        }
        return expired;
    }

    @FunctionalInterface
    interface RemoteCancellation {
        CheckoutResponse finish(UUID checkoutId, BuyerCheckoutState terminalCheckout, OrderState terminalOrder,
                UUID leaseOwner);
    }
}
