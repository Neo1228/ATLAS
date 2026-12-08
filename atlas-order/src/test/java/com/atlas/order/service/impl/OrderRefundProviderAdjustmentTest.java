package com.atlas.order.service.impl;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.atlas.inventory.service.InventoryService;
import com.atlas.order.model.OrderState;
import com.atlas.order.persistence.entity.PurchaseOrder;
import com.atlas.order.repository.OrderFulfillmentRepository;
import com.atlas.order.repository.OrderItemRepository;
import com.atlas.order.repository.OrderRefundRepository;
import com.atlas.order.repository.OrderRepository;
import com.atlas.order.repository.OrderReturnRepository;
import com.atlas.payment.dto.response.PaymentProviderAdjustmentResponse;
import com.atlas.payment.model.ProviderAdjustmentKind;
import com.atlas.payment.model.ProviderAdjustmentStatus;
import com.atlas.payment.service.PaymentService;
import com.atlas.settlement.dto.request.SettlementPostingRequest;
import com.atlas.settlement.service.SettlementService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class OrderRefundProviderAdjustmentTest {
    @Test
    void creditBackPostsSettlementAndMarksAdjustmentPosted() {
        var transactions = mock(PlatformTransactionManager.class);
        var orders = mock(OrderRepository.class);
        var refunds = mock(OrderRefundRepository.class);
        var payments = mock(PaymentService.class);
        var settlement = mock(SettlementService.class);
        var orderId = UUID.randomUUID();
        var sellerId = UUID.randomUUID();
        var adjustmentId = UUID.randomUUID();
        var creditedId = UUID.randomUUID();
        PurchaseOrder order = mock(PurchaseOrder.class);
        when(order.orderId()).thenReturn(orderId);
        when(order.sellerId()).thenReturn(sellerId);
        when(order.state()).thenReturn(OrderState.PAID);
        when(orders.findById(orderId)).thenReturn(Optional.of(order));
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(payments.findProviderAdjustment(adjustmentId)).thenReturn(new PaymentProviderAdjustmentResponse(
                adjustmentId, ProviderAdjustmentKind.CREDIT_BACK, ProviderAdjustmentStatus.POSTING,
                orderId, null, 1_500L, creditedId));
        OrderRefundServiceImpl service = new OrderRefundServiceImpl(transactions, orders,
                mock(OrderItemRepository.class), mock(OrderFulfillmentRepository.class), refunds,
                mock(OrderReturnRepository.class), mock(InventoryService.class), settlement, payments,
                Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC), Optional.empty(), seller -> false);

        service.applyProviderAdjustment(adjustmentId);

        verify(settlement).recordCreditBack(new SettlementPostingRequest.CreditBack(
                orderId, adjustmentId, creditedId, sellerId, 1_500L));
        verify(payments).markProviderAdjustmentPosted(adjustmentId);
    }
    @Test
    void multiSellerAdjustmentGoesToReviewWithoutSettlementPosting() {
        var transactions = mock(PlatformTransactionManager.class);
        var orders = mock(OrderRepository.class);
        var payments = mock(PaymentService.class);
        var settlement = mock(SettlementService.class);
        var adjustmentId = UUID.randomUUID();
        var checkoutId = UUID.randomUUID();
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(payments.findProviderAdjustment(adjustmentId)).thenReturn(new PaymentProviderAdjustmentResponse(
                adjustmentId, ProviderAdjustmentKind.CREDIT_BACK, ProviderAdjustmentStatus.POSTING,
                null, checkoutId, 1_500L, UUID.randomUUID()));
        when(orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId)).thenReturn(
                List.of(mock(PurchaseOrder.class), mock(PurchaseOrder.class)));
        OrderRefundServiceImpl service = new OrderRefundServiceImpl(transactions, orders,
                mock(OrderItemRepository.class), mock(OrderFulfillmentRepository.class),
                mock(OrderRefundRepository.class), mock(OrderReturnRepository.class), mock(InventoryService.class),
                settlement, payments, Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC),
                Optional.empty(), seller -> false);

        service.applyProviderAdjustment(adjustmentId);

        verify(payments).markProviderAdjustmentForReview(adjustmentId, "MULTI_SELLER_CAPTURE");
        verifyNoInteractions(settlement);
    }
}
