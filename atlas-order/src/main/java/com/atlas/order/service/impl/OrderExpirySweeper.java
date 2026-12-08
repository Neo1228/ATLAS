package com.atlas.order.service.impl;

import com.atlas.order.exception.OrderException;
import com.atlas.order.model.OrderState;
import com.atlas.order.persistence.entity.PurchaseOrder;
import com.atlas.order.repository.ExpirySweepLockRepository;
import com.atlas.order.repository.OrderRepository;
import com.atlas.order.service.ExpirySweepPolicy;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.data.domain.Limit;
import org.springframework.transaction.support.TransactionTemplate;

/** 만료된 예약 주문을 한 replica에서만 훑어 상태를 닫습니다. */
class OrderExpirySweeper {
    private final OrderRepository repository;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final ExpirySweepPolicy policy;
    private final ExpirySweepLockRepository lock;
    private final Consumer<PurchaseOrder> expire;

    OrderExpirySweeper(OrderRepository repository, TransactionTemplate transactions, Clock clock,
            ExpirySweepPolicy policy, ExpirySweepLockRepository lock, Consumer<PurchaseOrder> expire) {
        this.repository = repository;
        this.transactions = transactions;
        this.clock = clock;
        this.policy = policy;
        this.lock = lock;
        this.expire = expire;
    }

    int expireDueOrders() {
        // Only one replica runs this sweep per tick; the others skip instead of
        // duplicating the candidate scan and racing for the same row locks.
        if (lock == null) return sweepExpiredOrders();
        return lock.runExclusive("orders", this::sweepExpiredOrders).orElse(0);
    }

    private int sweepExpiredOrders() {
        long deadline = System.nanoTime() + policy.timeBudget().toNanos();
        List<UUID> dueOrders = repository.findReservedOrdersExpiredBy(clock.instant(), Limit.of(policy.batchSize()));
        int expired = 0;
        for (UUID orderId : dueOrders) {
            if (System.nanoTime() >= deadline) break;
            Integer changed = transactions.execute(status -> {
                PurchaseOrder order = repository.findWithLockByOrderId(orderId).orElseThrow(() ->
                        new OrderException(OrderException.Code.NOT_FOUND, "Order not found"));
                if (order.state() != OrderState.RESERVED || clock.instant().isBefore(order.checkoutExpiresAt())) {
                    return 0;
                }
                expire.accept(order);
                return 1;
            });
            expired += changed == null ? 0 : changed;
        }
        return expired;
    }
}
