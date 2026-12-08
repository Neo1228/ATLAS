package com.atlas.order.service.impl;

import com.atlas.inventory.service.InventoryService;
import com.atlas.order.exception.OrderException;
import com.atlas.order.model.OrderRefundStatus;
import com.atlas.order.model.OrderState;
import com.atlas.order.persistence.entity.OrderItem;
import com.atlas.order.persistence.entity.PurchaseOrder;
import com.atlas.order.persistence.projection.RefundRecord;
import com.atlas.order.persistence.projection.RefundSummary;
import com.atlas.order.repository.OrderItemRepository;
import com.atlas.order.repository.OrderRefundRepository;
import com.atlas.order.repository.OrderRepository;
import com.atlas.order.repository.OrderReturnRepository;
import com.atlas.order.service.LocationRestockService;
import com.atlas.settlement.dto.request.SettlementPostingRequest;
import com.atlas.settlement.service.SettlementService;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

/** 확정된 환불을 재고·원장·refund summary에 반영합니다. */
class RefundLedgerApplier {
    private final OrderRepository orders;
    private final OrderItemRepository items;
    private final OrderRefundRepository refunds;
    private final InventoryService inventory;
    private final SettlementService settlement;
    private final OrderReturnRepository returns;
    private final Clock clock;
    private final Optional<LocationRestockService> restockService;

    RefundLedgerApplier(OrderRepository orders, OrderItemRepository items, OrderRefundRepository refunds,
            InventoryService inventory, SettlementService settlement, OrderReturnRepository returns, Clock clock,
            Optional<LocationRestockService> restockService) {
        this.orders = orders;
        this.items = items;
        this.refunds = refunds;
        this.inventory = inventory;
        this.settlement = settlement;
        this.returns = returns;
        this.clock = clock;
        this.restockService = restockService;
    }

    private PurchaseOrder lockOrder(UUID orderId) {
        return orders.findWithLockByOrderId(orderId).orElseThrow(() ->
                new OrderException(OrderException.Code.NOT_FOUND, "Order not found"));
    }
    void apply(RefundRecord refund) {
        PurchaseOrder order = lockOrder(refund.orderId());
        Map<UUID, OrderItem> orderItemsById = new HashMap<>();
        for (OrderItem item : items.findByOrderOrderIdOrderBySkuIdAsc(refund.orderId())) {
            if (!refund.sellerId().equals(item.sellerId())) {
                throw OrderRefundErrors.conflict("Order contains an item owned by another seller");
            }
            orderItemsById.put(item.orderItemId(), item);
        }
        Map<String, Integer> quantitiesBySku = new TreeMap<>();
        for (var line : refund.items()) {
            OrderItem item = orderItemsById.get(line.orderItemId());
            if (item == null) throw OrderRefundErrors.conflict("Refund item does not belong to order");
            quantitiesBySku.merge(item.skuId(), line.quantity(), Math::addExact);
        }
        // claim 거절 보상은 재고를 claim한 적이 없으므로 restore/stage를 하지 않는다. PAID 주문만 기존 경로를 탄다.
        if (order.state() == OrderState.PAID) {
            if (order.reservationWorkflowId() != null) {
                if (restockService.isEmpty()) throw OrderRefundErrors.conflict("Remote inventory restock is unavailable for this order");
                long returnItemCount = returns.countItemsByRefundId(refund.refundId());
                if (returnItemCount > 0) {
                    List<OrderReturnRepository.ReturnRestockAllocation> sourceAllocations =
                            returns.findRestockAllocationsByRefundId(refund.refundId());
                    if (sourceAllocations.size() > returnItemCount) {
                        throw OrderRefundErrors.conflict("Return shipment source count is inconsistent");
                    }
                    Map<UUID, Map<String, Integer>> quantitiesByLocation = new HashMap<>();
                    Map<String, Integer> locatedBySku = new HashMap<>();
                    sourceAllocations.forEach(source ->
                            locatedBySku.merge(source.getSkuId(), source.getQuantity(), Math::addExact));
                    for (var source : sourceAllocations) {
                        quantitiesByLocation.computeIfAbsent(source.getFulfillmentLocationId(), ignored -> new HashMap<>())
                                .merge(source.getSkuId(), source.getQuantity(), Math::addExact);
                    }
                    Map<String, Integer> unlocated = new HashMap<>();
                    quantitiesBySku.forEach((sku, quantity) -> {
                        int missing = quantity - locatedBySku.getOrDefault(sku, 0);
                        if (missing < 0) throw OrderRefundErrors.conflict("Return shipment restock quantity exceeds refund lines");
                        if (missing > 0) unlocated.put(sku, missing);
                    });
                    if (!unlocated.isEmpty()) quantitiesByLocation.put(null, unlocated);
                    restockService.get().stageAtLocations(refund.refundId(), order.orderId(),
                            order.reservationWorkflowId(), refund.sellerId(), quantitiesByLocation);
                } else {
                    restockService.get().stage(refund.refundId(), order.orderId(), order.reservationWorkflowId(),
                            refund.sellerId(), quantitiesBySku);
                }
            } else {
                for (Map.Entry<String, Integer> quantity : quantitiesBySku.entrySet()) {
                    inventory.restoreClaimed(order.orderId(), refund.sellerId(), quantity.getKey(), quantity.getValue());
                }
            }
        }
        settlement.recordRefund(new SettlementPostingRequest.Refund(
                order.orderId(), refund.refundId(), refund.sellerId(), refund.recordedAmountWon()));

        Map<UUID, Integer> completed = refunds.completedRefundedQuantitiesByOrder(order.orderId());
        boolean fullyRefunded = orderItemsById.values().stream()
                .allMatch(item -> completed.getOrDefault(item.orderItemId(), 0) >= item.quantity());
        OrderRefundStatus status = fullyRefunded
                ? OrderRefundStatus.FULLY_RECORDED : OrderRefundStatus.PARTIALLY_RECORDED;
        refunds.updateRefundStatus(refund.refundId(), status);

        long totalRecordedAmountWon;
        try {
            totalRecordedAmountWon = Math.addExact(refunds.findSummary(order.orderId())
                    .map(RefundSummary::recordedAmountWon).orElse(0L), refund.recordedAmountWon());
        } catch (ArithmeticException overflow) {
            throw OrderRefundErrors.invalidRequest("Refund amount is too large");
        }
        refunds.upsertSummary(order.orderId(), refund.sellerId(), totalRecordedAmountWon, status, clock.instant());
    }
}
