package com.atlas.order.service.impl;

import com.atlas.order.exception.OrderException;
import com.atlas.order.persistence.entity.OrderItem;
import com.atlas.order.persistence.entity.PurchaseOrder;
import com.atlas.order.repository.OrderItemRepository;
import com.atlas.payment.dto.response.PaymentResponse;
import com.atlas.settlement.dto.request.SettlementPostingRequest;
import com.atlas.settlement.service.SettlementService;
import java.util.List;
import java.util.UUID;

/** 캡처된 주문의 item 합계와 seller를 settlement capture로 기록합니다. */
class OrderCaptureRecorder {
    private final OrderItemRepository items;
    private final SettlementService settlement;

    OrderCaptureRecorder(OrderItemRepository items, SettlementService settlement) {
        this.items = items;
        this.settlement = settlement;
    }

    void record(PurchaseOrder order, PaymentResponse payment) {
        if (payment.attemptId() == null) {
            throw new OrderException(OrderException.Code.CONFLICT, "Captured payment has no attempt id");
        }
        List<OrderItem> orderItems = items.findByOrderOrderIdOrderBySkuIdAsc(order.orderId());
        if (orderItems.isEmpty()) {
            throw new OrderException(OrderException.Code.CONFLICT, "Captured order has no item snapshot");
        }
        UUID sellerId = orderItems.get(0).sellerId();
        long grossAmountWon = 0;
        for (OrderItem item : orderItems) {
            if (!sellerId.equals(item.sellerId())) {
                throw new OrderException(OrderException.Code.CONFLICT, "Captured order contains multiple sellers");
            }
            grossAmountWon = Math.addExact(grossAmountWon, item.lineTotalWon());
        }
        settlement.recordCapture(new SettlementPostingRequest.Capture(
                order.orderId(), payment.attemptId(), sellerId, grossAmountWon));
    }
}
