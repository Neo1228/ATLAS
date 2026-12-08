package com.atlas.order.service.impl;

import com.atlas.order.exception.OrderException;
import com.atlas.order.model.OrderRefundPaymentStatus;
import com.atlas.order.model.OrderRefundStatus;
import com.atlas.order.model.OrderState;
import com.atlas.order.persistence.entity.OrderItem;
import com.atlas.order.persistence.entity.PurchaseOrder;
import com.atlas.order.persistence.projection.RefundItem;
import com.atlas.order.persistence.projection.RefundRecord;
import com.atlas.order.repository.OrderItemRepository;
import com.atlas.order.repository.OrderRefundRepository;
import com.atlas.order.repository.OrderRepository;
import com.atlas.payment.dto.response.PaymentRefundResponse;
import com.atlas.settlement.dto.request.SettlementPostingRequest;
import com.atlas.settlement.service.SettlementService;
import com.atlas.payment.service.PaymentService;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.transaction.support.TransactionTemplate;

/** claim 거절 보상 환불의 예약·재시도·상태 조회를 담당합니다. */
class ClaimRejectedRefundService {
    private final OrderRepository orders;
    private final OrderItemRepository items;
    private final OrderRefundRepository refunds;
    private final PaymentService payments;
    private final SettlementService settlement;
    private final Clock clock;
    private final TransactionTemplate transactions;

    ClaimRejectedRefundService(OrderRepository orders, OrderItemRepository items, OrderRefundRepository refunds,
            PaymentService payments, SettlementService settlement, Clock clock, TransactionTemplate transactions) {
        this.orders = orders;
        this.items = items;
        this.refunds = refunds;
        this.payments = payments;
        this.settlement = settlement;
        this.clock = clock;
        this.transactions = transactions;
    }

    public List<UUID> prepareClaimRejectedRefunds(UUID checkoutId) {
        if (checkoutId == null) throw OrderRefundErrors.invalidRequest("Checkout id is required");
        return Objects.requireNonNull(transactions.execute(status -> {
            List<PurchaseOrder> children = orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId);
            if (children.isEmpty()) throw OrderRefundErrors.conflict("Checkout has no seller orders");
            List<UUID> operations = new ArrayList<>();
            String key = "claim-rejected:" + checkoutId;
            for (PurchaseOrder order : children) {
                requireClaimCompensationOrder(order);
                List<OrderItem> orderItems = items.findByOrderOrderIdOrderBySkuIdAsc(order.orderId());
                long amount = claimRefundAmount(order, orderItems);
                ClaimRefund prepared = prepareClaimRefund(order, key,
                        "order:" + order.orderId() + ":claim-rejected:" + checkoutId, orderItems, amount);
                operations.add(prepared.operationId());
            }
            return operations;
        }));
    }

    public List<UUID> retryClaimRejectedRefunds(UUID checkoutId, String actor) {
        if (checkoutId == null || actor == null || actor.isBlank() || actor.length() > 128) {
            throw OrderRefundErrors.invalidRequest("Checkout and operator are required");
        }
        return Objects.requireNonNull(transactions.execute(status -> {
            List<PurchaseOrder> children = orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId);
            if (children.isEmpty()) throw OrderRefundErrors.conflict("Checkout has no seller orders");
            List<UUID> operations = new ArrayList<>();
            String base = "claim-rejected:" + checkoutId;
            String retryPrefix = base + "-r";
            Instant now = clock.instant();
            for (PurchaseOrder order : children) {
                requireClaimCompensationOrder(order);
                RefundRecord latest = refunds.findLatestByKeyPrefix(order.orderId(), base).orElse(null);
                if (latest == null || refunds.paymentStatus(latest.refundId()) != OrderRefundPaymentStatus.FAILED) {
                    continue;
                }
                int attempt = refunds.countByKeyPrefix(order.orderId(), retryPrefix) + 1;
                String key = retryPrefix + attempt;
                List<OrderItem> orderItems = items.findByOrderOrderIdOrderBySkuIdAsc(order.orderId());
                long amount = claimRefundAmount(order, orderItems);
                ClaimRefund prepared = prepareClaimRefund(order, key,
                        "order:" + order.orderId() + ":claim-rejected:" + checkoutId + "-r" + attempt,
                        orderItems, amount);
                refunds.recordOperatorRefundAudit(prepared.refundId(), order.orderId(), order.sellerId(), amount,
                        actor.trim(), now);
                operations.add(prepared.operationId());
            }
            return operations;
        }));
    }

    private void requireClaimCompensationOrder(PurchaseOrder order) {
        if (order.state() != OrderState.INVENTORY_CLAIM_PENDING || order.reservationWorkflowId() == null) {
            throw OrderRefundErrors.conflict("Checkout is not awaiting rejected-claim compensation");
        }
    }

    private static boolean claimRefundItemsMatch(List<RefundItem> reservedItems, List<OrderItem> orderItems) {
        if (reservedItems.size() != orderItems.size()) {
            return false;
        }
        var quantities = new HashMap<UUID, Integer>();
        for (OrderItem item : orderItems) {
            quantities.merge(item.orderItemId(), item.quantity(), Integer::sum);
        }
        for (RefundItem item : reservedItems) {
            Integer quantity = quantities.remove(item.orderItemId());
            if (quantity == null || quantity != item.quantity()) {
                return false;
            }
        }
        return quantities.isEmpty();
    }

    private long claimRefundAmount(PurchaseOrder order, List<OrderItem> orderItems) {
        if (orderItems.isEmpty()) throw OrderRefundErrors.conflict("Order has no immutable items");
        long amount = 0;
        for (OrderItem item : orderItems) {
            if (!order.sellerId().equals(item.sellerId())) throw OrderRefundErrors.conflict("Order item seller mismatch");
            amount = Math.addExact(amount, item.lineTotalWon());
        }
        return amount;
    }

    private ClaimRefund prepareClaimRefund(PurchaseOrder order, String key, String paymentKey,
                                           List<OrderItem> orderItems, long amount) {
        refunds.lockIdempotencyKey(order.orderId(), key);
        RefundRecord reserved = refunds.findByIdempotencyKey(order.orderId(), key).orElse(null);
        if (reserved == null) {
            UUID refundId = refunds.insertRequest(order.orderId(), order.sellerId(), key, paymentKey, amount,
                    OrderRefundStatus.FULLY_RECORDED, clock.instant().truncatedTo(ChronoUnit.MICROS));
            for (OrderItem item : orderItems) {
                refunds.insertRequestItem(refundId, item.orderItemId(), item.quantity());
            }
            reserved = refunds.findByRefundId(refundId)
                    .orElseThrow(() -> new IllegalStateException("Refund request was not persisted"));
        } else if (reserved.recordedAmountWon() != amount || !reserved.sellerId().equals(order.sellerId())
                || !claimRefundItemsMatch(reserved.items(), orderItems)) {
            throw OrderRefundErrors.conflict("Claim-rejected refund facts changed");
        }
        OrderRefundPaymentStatus paymentStatus = refunds.paymentStatus(reserved.refundId());
        if (paymentStatus == OrderRefundPaymentStatus.PENDING
                || paymentStatus == OrderRefundPaymentStatus.UNKNOWN) {
            settlement.reserveRefund(new SettlementPostingRequest.Refund(
                    order.orderId(), reserved.refundId(), order.sellerId(), amount));
        }
        UUID operationId = refunds.paymentOperationId(reserved.refundId()).orElse(null);
        if (operationId == null) {
            PaymentRefundResponse payment = payments.prepareRefundCheckout(checkoutIdOf(order), paymentKey, amount);
            refunds.linkPaymentOperation(reserved.refundId(), payment.refundOperationId());
            operationId = payment.refundOperationId();
        }
        return new ClaimRefund(reserved.refundId(), operationId, amount);
    }

    private UUID checkoutIdOf(PurchaseOrder order) {
        UUID checkoutId = order.checkoutId();
        if (checkoutId == null) throw OrderRefundErrors.conflict("Claim compensation requires a checkout order");
        return checkoutId;
    }

    private record ClaimRefund(UUID refundId, UUID operationId, long amount) { }

    public List<OrderRefundPaymentStatus> claimRejectedRefundStatuses(UUID checkoutId) {
        if (checkoutId == null) throw OrderRefundErrors.invalidRequest("Checkout id is required");
        String key = "claim-rejected:" + checkoutId;
        return orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId).stream()
                .map(order -> refunds.findLatestByKeyPrefix(order.orderId(), key)
                        .map(record -> refunds.paymentStatus(record.refundId()))
                        .orElse(OrderRefundPaymentStatus.PENDING))
                .toList();
    }

    public boolean hasClaimRejectedRefund(UUID checkoutId) {
        if (checkoutId == null) return false;
        String key = "claim-rejected:" + checkoutId;
        return orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId).stream()
                .anyMatch(order -> refunds.findLatestByKeyPrefix(order.orderId(), key).isPresent());
    }
}
