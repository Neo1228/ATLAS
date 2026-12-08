package com.atlas.order.service.impl;

import com.atlas.inventory.dto.response.InventoryResponse;
import com.atlas.inventory.model.ReservationStatus;
import com.atlas.inventory.service.InventoryService;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.dto.response.OrderViewResponse;
import com.atlas.order.exception.OrderException;
import com.atlas.order.model.BuyerCheckoutState;
import com.atlas.order.model.LocationReservationState;
import com.atlas.order.model.LocationReservationWorkflowState;
import com.atlas.order.model.OrderState;
import com.atlas.order.persistence.entity.BuyerCheckout;
import com.atlas.order.persistence.entity.OrderItem;
import com.atlas.order.persistence.entity.PurchaseOrder;
import com.atlas.order.repository.BuyerCheckoutRepository;
import com.atlas.order.repository.CheckoutFinalizerLeaseRepository;
import com.atlas.order.repository.OrderItemRepository;
import com.atlas.order.repository.OrderRepository;
import com.atlas.order.service.LocationReservationService;
import com.atlas.order.service.OrderFulfillmentService;
import com.atlas.order.service.OrderRefundService;
import com.atlas.payment.dto.response.PaymentResponse;
import com.atlas.payment.model.PaymentState;
import com.atlas.catalog.service.SellerCouponService;
import com.atlas.payment.service.PaymentService;
import com.atlas.settlement.dto.request.SettlementPostingRequest;
import com.atlas.settlement.service.SettlementService;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.transaction.support.TransactionTemplate;

/** 결제 결과를 checkout 상태로 반영하고 응답을 조립합니다. */
class CheckoutPaymentResultApplier {
    private final BuyerCheckoutRepository checkouts;
    private final OrderRepository orders;
    private final OrderItemRepository items;
    private final InventoryService inventory;
    private final OrderFulfillmentService fulfillment;
    private final PaymentService payments;
    private final SettlementService settlement;
    private final SellerCouponService sellerCoupons;
    private final Clock clock;
    private final TransactionTemplate transactions;
    private final Optional<LocationReservationService> locationReservations;
    private final CheckoutFinalizerLeaseRepository leases;
    private final OrderRefundService orderRefunds;
    private final BiConsumer<PurchaseOrder, Instant> releaseCoupon;
    private final Function<UUID, CheckoutResponse> find;

    CheckoutPaymentResultApplier(BuyerCheckoutRepository checkouts, OrderRepository orders, OrderItemRepository items,
            InventoryService inventory, OrderFulfillmentService fulfillment, PaymentService payments,
            SettlementService settlement, SellerCouponService sellerCoupons, Clock clock,
            TransactionTemplate transactions, Optional<LocationReservationService> locationReservations,
            CheckoutFinalizerLeaseRepository leases,
            OrderRefundService orderRefunds, BiConsumer<PurchaseOrder, Instant> releaseCoupon,
            Function<UUID, CheckoutResponse> find) {
        this.checkouts = checkouts;
        this.orders = orders;
        this.items = items;
        this.inventory = inventory;
        this.fulfillment = fulfillment;
        this.payments = payments;
        this.settlement = settlement;
        this.sellerCoupons = sellerCoupons;
        this.clock = clock;
        this.transactions = transactions;
        this.locationReservations = locationReservations;
        this.leases = leases;
        this.orderRefunds = orderRefunds;
        this.releaseCoupon = releaseCoupon;
        this.find = find;
    }

    CheckoutResponse applyPaymentResult(UUID checkoutId, PaymentResponse snapshot, UUID leaseOwner) {
        if (snapshot == null || !checkoutId.equals(snapshot.checkoutId())) {
            throw new OrderException(OrderException.Code.CONFLICT, "Payment result does not match checkout");
        }
        boolean[] fenced = {false};
        boolean[] cancellationRequestedForRemoteCleanup = {false};
        boolean[] remoteReservationForCleanup = {false};
        PaymentResponse[] applied = {snapshot};
        BuyerCheckout updated = transactions.execute(status -> {
            BuyerCheckout checkout = checkouts.findWithLockByCheckoutId(checkoutId)
                    .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND, "Checkout not found"));
            if (leaseOwner != null && !leases.holds(checkoutId, leaseOwner)) {
                fenced[0] = true;
                return checkout;
            }
            // 결제 결과는 checkout 행을 잠근 뒤 다시 읽는다. 호출자가 들고 온 스냅숏은 잠금 밖에서 읽은 값이라,
            // 다른 인스턴스가 그 사이 캡처를 끝내고 PAID를 커밋했으면 오래된 값이다. 결제 소유자 잠금
            // (OwnerLockRegistry)은 JVM 안에서만 직렬화하므로 인스턴스가 둘 이상이면 이 재조회만이 PAID를
            // PAYMENT_PENDING으로 되돌리는 쓰기를 막는다(EXP-118 H2). 결제 상태는 앞으로만 가므로 잠금 아래에서
            // 읽은 값은 스냅숏보다 오래되지 않는다.
            PaymentResponse payment = Objects.requireNonNullElse(payments.findCheckout(checkoutId), snapshot);
            applied[0] = payment;
            List<PurchaseOrder> children = orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId);
            if (children.isEmpty()) throw new OrderException(OrderException.Code.CONFLICT, "Checkout has no orders");
            boolean cancellationRequested = checkout.state() == BuyerCheckoutState.CANCEL_PENDING
                    || checkout.state() == BuyerCheckoutState.CANCELLED;
            cancellationRequestedForRemoteCleanup[0] = cancellationRequested;
            remoteReservationForCleanup[0] = children.stream().anyMatch(order -> order.reservationWorkflowId() != null);
            var now = clock.instant();
            boolean terminal = checkout.state() == BuyerCheckoutState.FAILED
                    || checkout.state() == BuyerCheckoutState.CANCELLED
                    || checkout.state() == BuyerCheckoutState.EXPIRED;
            if (terminal && children.stream().allMatch(order -> order.state().isTerminal())
                    && orderRefunds.hasClaimRejectedRefund(checkoutId)) {
                // claim 거절 보상을 끝낸 checkout을 늦은 capture webhook이 다시 열지 않는다.
                return checkout;
            }
            if (payment.state() == PaymentState.CAPTURED) {
                List<SettlementPostingRequest.SellerOrderAllocation> allocations = new ArrayList<>();
                long total = 0;
                for (PurchaseOrder order : children) {
                    List<OrderItem> orderItems = items.findByOrderOrderIdOrderBySkuIdAsc(order.orderId());
                    if (orderItems.isEmpty()) throw new OrderException(OrderException.Code.CONFLICT, "Order has no immutable items");
                    long amount = 0;
                    for (OrderItem item : orderItems) {
                        if (!order.sellerId().equals(item.sellerId())) throw new OrderException(OrderException.Code.CONFLICT, "Order item seller mismatch");
                        amount = Math.addExact(amount, item.lineTotalWon());
                    }
                    total = Math.addExact(total, amount);
                    allocations.add(new SettlementPostingRequest.SellerOrderAllocation(order.orderId(), order.sellerId(), amount));
                }
                if (total != checkout.totalWon()) throw new OrderException(OrderException.Code.CONFLICT, "Checkout item total mismatch");
                settlement.recordCheckoutCapture(
                        new SettlementPostingRequest.CheckoutSettlement(checkoutId, payment.attemptId(), total, allocations));
                boolean remoteCheckout = children.stream().anyMatch(order -> order.reservationWorkflowId() != null);
                if (remoteCheckout && !remoteInventoryClaimed(children)) {
                    // 매입은 확정됐지만 원격 claim이 기록되지 않았다. 판매 확정 전까지 PAID로 올리지 않는다.
                    for (PurchaseOrder order : children) {
                        order.updateState(OrderState.INVENTORY_CLAIM_PENDING, payment.attemptId(), now);
                    }
                    checkout.update(BuyerCheckoutState.INVENTORY_CLAIM_PENDING, checkout.totalWon(), now);
                } else {
                    for (PurchaseOrder order : children) {
                        if (order.state() != OrderState.PAID) {
                            // 원격 재고는 매입 전에 claim했으므로 로컬 재고를 다시 claim하지 않는다.
                            if (order.reservationWorkflowId() == null) inventory.claimAll(order.orderId());
                            redeemCouponReservation(order, now);
                            order.updateState(OrderState.PAID, payment.attemptId(), now);
                            fulfillment.initialize(order.orderId());
                        }
                    }
                    checkout.update(BuyerCheckoutState.PAID, checkout.totalWon(), now);
                }
            } else if (payment.state() == PaymentState.DECLINED || payment.state() == PaymentState.VOIDED) {
                if (payment.authorizationActive()) {
                    for (PurchaseOrder order : children) {
                        order.updateState(OrderState.PAYMENT_VOID_PENDING, payment.attemptId(), now);
                    }
                    checkout.update(cancellationRequested ? BuyerCheckoutState.CANCEL_PENDING
                            : BuyerCheckoutState.PAYMENT_PENDING, checkout.totalWon(), now);
                } else {
                    if (remoteReservationForCleanup[0]) {
                        for (PurchaseOrder order : children) {
                            order.updateState(OrderState.CANCEL_PENDING, payment.attemptId(), now);
                        }
                        checkout.update(BuyerCheckoutState.CANCEL_PENDING, checkout.totalWon(), now);
                    } else {
                        OrderState terminalOrderState = cancellationRequested
                                ? OrderState.CANCELLED : OrderState.FAILED;
                        BuyerCheckoutState terminalCheckoutState = cancellationRequested
                                ? BuyerCheckoutState.CANCELLED : BuyerCheckoutState.FAILED;
                        for (PurchaseOrder order : children) {
                            if (order.state() != OrderState.CANCELLED && order.state() != OrderState.FAILED) {
                                inventory.releaseAll(order.orderId());
                                releaseCoupon.accept(order, now);
                                order.updateState(terminalOrderState, payment.attemptId(), now);
                            }
                        }
                        checkout.update(terminalCheckoutState, checkout.totalWon(), now);
                    }
                }
            } else {
                OrderState childState;
                BuyerCheckoutState checkoutState;
                if (cancellationRequested) {
                    childState = payment.state() == PaymentState.VOID_PENDING
                            ? OrderState.PAYMENT_VOID_PENDING : OrderState.CANCEL_PENDING;
                    checkoutState = BuyerCheckoutState.CANCEL_PENDING;
                } else {
                    childState = switch (payment.state()) {
                        case UNKNOWN -> OrderState.PAYMENT_UNKNOWN;
                        case VOID_PENDING -> OrderState.PAYMENT_VOID_PENDING;
                        default -> OrderState.PAYMENT_PENDING;
                    };
                    checkoutState = payment.state() == PaymentState.UNKNOWN
                            ? BuyerCheckoutState.PAYMENT_UNKNOWN : BuyerCheckoutState.PAYMENT_PENDING;
                }
                for (PurchaseOrder order : children) order.updateState(childState, payment.attemptId(), now);
                checkout.update(checkoutState, checkout.totalWon(), now);
            }
            if (payment.attemptId() != null
                    && (checkout.state() == BuyerCheckoutState.PAID
                    || checkout.state() == BuyerCheckoutState.FAILED
                    || checkout.state() == BuyerCheckoutState.CANCELLED
                    || checkout.state() == BuyerCheckoutState.EXPIRED)
                    && !payment.authorizationActive()) {
                payments.markOwnerApplied(payment.attemptId());
            }
            return checkout;
        });
        if (fenced[0]) return toResponse(updated);
        PaymentResponse payment = applied[0];
        if (remoteReservationForCleanup[0]
                && (payment.state() == PaymentState.DECLINED || payment.state() == PaymentState.VOIDED)
                && !payment.authorizationActive() && updated.state() == BuyerCheckoutState.CANCEL_PENDING) {
            BuyerCheckoutState terminalCheckout = cancellationRequestedForRemoteCleanup[0]
                    ? BuyerCheckoutState.CANCELLED : BuyerCheckoutState.FAILED;
            OrderState terminalOrder = cancellationRequestedForRemoteCleanup[0]
                    ? OrderState.CANCELLED : OrderState.FAILED;
            return finishRemoteCancellation(checkoutId, terminalCheckout, terminalOrder, leaseOwner);
        }
        return toResponse(updated);
    }


    CheckoutResponse finishRemoteCancellation(UUID checkoutId,
                                                      BuyerCheckoutState terminalCheckout,
                                                      OrderState terminalOrder, UUID leaseOwner) {
        LocationReservationService coordinator = locationReservations.orElse(null);
        if (coordinator == null) return find.apply(checkoutId);
        List<PurchaseOrder> children = transactions.execute(status ->
                orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId));
        if (children == null || children.isEmpty()
                || children.stream().anyMatch(order -> order.reservationWorkflowId() == null)) {
            return find.apply(checkoutId);
        }
        boolean released = true;
        for (PurchaseOrder order : children) {
            var response = coordinator.cancel(order.reservationWorkflowId());
            boolean terminal = response.status() == LocationReservationWorkflowState.FAILED || response.status() == LocationReservationWorkflowState.CANCELLED;
            boolean allReleased = !response.locations().isEmpty()
                    && response.locations().stream().allMatch(location -> location.status() == LocationReservationState.RELEASED);
            if (!terminal && !allReleased) released = false;
        }
        if (!released) return find.apply(checkoutId);
        transactions.execute(status -> {
            BuyerCheckout checkout = checkouts.findWithLockByCheckoutId(checkoutId)
                    .orElseThrow(() -> new OrderException(
                            OrderException.Code.NOT_FOUND, "Checkout not found"));
            if (leaseOwner != null && !leases.holds(checkoutId, leaseOwner)) return null;
            if (checkout.state() != BuyerCheckoutState.CANCEL_PENDING) return null;
            boolean expired = checkout.cancellationTarget() == BuyerCheckoutState.EXPIRED;
            Instant now = clock.instant();
            List<PurchaseOrder> current = orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId);
            for (PurchaseOrder order : current) {
                if (order.state() != OrderState.CANCELLED && order.state() != OrderState.FAILED
                        && order.state() != OrderState.EXPIRED) {
                    releaseCoupon.accept(order, now);
                    order.updateState(expired ? OrderState.EXPIRED : terminalOrder, order.paymentAttemptId(), now);
                }
            }
            checkout.update(expired ? BuyerCheckoutState.EXPIRED : terminalCheckout, checkout.totalWon(), now);
            return null;
        });
        return find.apply(checkoutId);
    }

    private boolean remoteInventoryClaimed(List<PurchaseOrder> children) {
        LocationReservationService coordinator = locationReservations.orElse(null);
        if (coordinator == null) return false;
        for (PurchaseOrder order : children) {
            if (order.reservationWorkflowId() == null) continue;
            if (coordinator.find(order.reservationWorkflowId()).status() != LocationReservationWorkflowState.CLAIMED) {
                return false;
            }
        }
        return true;
    }


    private void redeemCouponReservation(PurchaseOrder order, Instant at) {
        if (order.sellerCouponId() != null) {
            sellerCoupons.redeemRedemption(order.sellerId(), order.sellerCouponId(), order.orderId(), at);
        }
    }


    CheckoutResponse toResponse(BuyerCheckout checkout) {
        PaymentResponse payment = payments.findCheckout(checkout.checkoutId());
        List<PurchaseOrder> childOrders = orders.findAllByCheckoutIdOrderBySellerIdAsc(checkout.checkoutId());
        List<UUID> childOrderIds = childOrders.stream().map(PurchaseOrder::orderId).toList();
        Map<UUID, List<InventoryResponse.Reservation>> reservationsByOrder = childOrderIds.isEmpty()
                ? Map.of() : inventory.findReservationsByOrderIds(childOrderIds);
        Map<UUID, List<OrderItem>> itemsByOrder = childOrderIds.isEmpty()
                ? Map.of() : items.findAllByOrderIds(childOrderIds).stream()
                        .collect(Collectors.groupingBy(item -> item.order().orderId()));
        List<OrderViewResponse.Order> childResponses = childOrders.stream()
                .map(order -> toResponse(order, payment,
                        reservationsByOrder.getOrDefault(order.orderId(), List.of()),
                        itemsByOrder.getOrDefault(order.orderId(), List.of())))
                .toList();
        return new CheckoutResponse(checkout.checkoutId(), checkout.buyerRef(), checkout.state(),
                checkout.totalWon(), childResponses, payment == null ? null : payment.attemptId(),
                payment == null ? PaymentState.NOT_STARTED : payment.state(),
                payment == null ? null : payment.approvalUrl());
    }
    private OrderViewResponse.Order toResponse(PurchaseOrder order, PaymentResponse payment,
            List<InventoryResponse.Reservation> reservations, List<OrderItem> orderItems) {
        PaymentState paymentState = payment == null ? PaymentState.NOT_STARTED : payment.state();
        List<OrderViewResponse.Item> itemResponses = orderItems.stream()
                .map(item -> new OrderViewResponse.Item(item.orderItemId(), item.productId(), item.sellerId(),
                        item.skuId(), item.productName(), item.quantity(), item.unitPriceWon(),
                        item.couponDiscountWon(), item.lineTotalWon()))
                .toList();
        long total = 0;
        for (OrderItem item : orderItems) {
            total = Math.addExact(total, item.lineTotalWon());
        }
        ReservationStatus inventoryState = reservations.isEmpty() ? null : reservations.get(0).status();
        return new OrderViewResponse.Order(order.orderId(), order.campaignId(), order.ticketId(), order.paymentAttemptId(),
                order.state(), order.checkoutExpiresAt(), inventoryState, paymentState, null, order.source(),
                order.fulfillmentLocationId(), itemResponses, total, order.sellerCouponCode(),
                order.couponDiscountWon());
    }
}
