package com.atlas.order.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.catalog.service.SellerAccountStanding;
import com.atlas.inventory.service.InventoryService;
import com.atlas.order.dto.request.OrderRequest;
import com.atlas.order.exception.OrderException;
import com.atlas.order.model.FulfillmentStatus;
import com.atlas.order.model.LocationReservationState;
import com.atlas.order.model.LocationReservationWorkflowState;
import com.atlas.order.model.OrderRefundPaymentStatus;
import com.atlas.order.model.OrderRefundStatus;
import com.atlas.order.model.OrderState;
import com.atlas.order.persistence.entity.OrderFulfillment;
import com.atlas.order.persistence.entity.OrderItem;
import com.atlas.order.persistence.entity.PurchaseOrder;
import com.atlas.order.persistence.projection.RefundItem;
import com.atlas.order.persistence.projection.RefundItemLocation;
import com.atlas.order.persistence.projection.RefundRecord;
import com.atlas.order.persistence.projection.ReservationWorkflowItemRecord;
import com.atlas.order.persistence.projection.ReservationWorkflowLocationSnapshot;
import com.atlas.order.persistence.projection.ReservationWorkflowSnapshot;
import com.atlas.order.repository.LocationReservationRepository;
import com.atlas.order.repository.OrderFulfillmentRepository;
import com.atlas.order.repository.OrderItemRepository;
import com.atlas.order.repository.OrderRefundRepository;
import com.atlas.order.repository.OrderRepository;
import com.atlas.order.repository.OrderReturnRepository;
import com.atlas.order.service.LocationRestockService;
import com.atlas.payment.service.PaymentService;
import com.atlas.settlement.service.SettlementService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

class OrderRefundServiceImplLocationCancellationTest {
    private static final Instant NOW = Instant.parse("2026-12-08T00:00:00Z");
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final OrderRepository orders = mock(OrderRepository.class);
    private final OrderItemRepository items = mock(OrderItemRepository.class);
    private final OrderFulfillmentRepository fulfillments = mock(OrderFulfillmentRepository.class);
    private final OrderRefundRepository refunds = mock(OrderRefundRepository.class);
    private final OrderReturnRepository returns = mock(OrderReturnRepository.class);
    private final InventoryService inventory = mock(InventoryService.class);
    private final SettlementService settlement = mock(SettlementService.class);
    private final PaymentService payments = mock(PaymentService.class);
    private final LocationReservationRepository workflows = mock(LocationReservationRepository.class);
    private final LocationRestockService restock = mock(LocationRestockService.class);
    private final OrderRefundServiceImpl service = new OrderRefundServiceImpl(transactions, orders, items,
            fulfillments, refunds, returns, inventory, settlement, payments, Clock.fixed(NOW, ZoneOffset.UTC),
            Optional.of(restock), Optional.of(workflows), mock(SellerAccountStanding.class));
    private final UUID orderId = UUID.randomUUID();
    private final UUID sellerId = UUID.randomUUID();
    private final UUID workflowId = UUID.randomUUID();
    private final UUID itemId = UUID.randomUUID();
    private final UUID locationA = UUID.randomUUID();
    private final UUID locationB = UUID.randomUUID();
    private final UUID refundId = UUID.randomUUID();
    private final PurchaseOrder order = mock(PurchaseOrder.class);
    private final OrderItem item = mock(OrderItem.class);
    private final OrderFulfillment fulfillment = mock(OrderFulfillment.class);

    @BeforeEach
    void setUp() {
        when(transactions.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        when(orders.findWithLockByOrderId(orderId)).thenReturn(Optional.of(order));
        when(order.orderId()).thenReturn(orderId);
        when(order.sellerId()).thenReturn(sellerId);
        when(order.state()).thenReturn(OrderState.PAID);
        when(order.reservationWorkflowId()).thenReturn(workflowId);
        when(fulfillment.status()).thenReturn(FulfillmentStatus.UNFULFILLED);
        when(fulfillments.findById(orderId)).thenReturn(Optional.of(fulfillment));
        when(items.findByOrderOrderIdOrderBySkuIdAsc(orderId)).thenReturn(List.of(item));
        when(item.orderItemId()).thenReturn(itemId);
        when(item.sellerId()).thenReturn(sellerId);
        when(item.skuId()).thenReturn("SKU-1");
        when(item.quantity()).thenReturn(5);
        when(item.refundAmountWon(anyInt(), anyInt())).thenReturn(1_000L);
        when(refunds.findByIdempotencyKey(orderId, "cancel-1")).thenReturn(Optional.empty());
        when(refunds.refundedQuantitiesByOrder(orderId)).thenReturn(Map.of());
        when(refunds.reservedLocationQuantities(orderId)).thenReturn(Map.of());
        when(refunds.insertRequest(eq(orderId), eq(sellerId), eq("cancel-1"), any(), eq(1_000L), any(), any()))
                .thenReturn(refundId);
        when(refunds.findByRefundId(refundId)).thenReturn(Optional.of(new RefundRecord(refundId, orderId, sellerId,
                "cancel-1", 1_000L, OrderRefundStatus.PARTIALLY_RECORDED, NOW,
                List.of(new RefundItem(itemId, 3)))));
        when(refunds.paymentStatus(refundId)).thenReturn(OrderRefundPaymentStatus.NOT_APPLICABLE);
        when(workflows.findByWorkflowId(workflowId)).thenReturn(workflow());
    }

    @Test
    void persistsLocationAndReturnsPartialRefund() {
        var response = service.cancelAtLocations(cancellation(locationA, 3));

        assertThat(response.refundId()).isEqualTo(refundId);
        assertThat(response.refundAmountWon()).isEqualTo(1_000L);
        verify(refunds).insertRequestItem(refundId, itemId, 3, locationA);
        verify(settlement, never()).reserveRefund(any());
    }

    @Test
    void rejectsQuantityAboveLocationAllocation() {
        assertThatThrownBy(() -> service.cancelAtLocations(cancellation(locationA, 6)))
                .isInstanceOf(OrderException.class)
                .hasMessageContaining("location allocation");
    }

    @Test
    void rejectsLocationOutsideSingleLocationOrder() {
        when(order.reservationWorkflowId()).thenReturn(null);
        when(order.fulfillmentLocationId()).thenReturn(locationA);

        assertThatThrownBy(() -> service.cancelAtLocations(cancellation(locationB, 1)))
                .isInstanceOf(OrderException.class)
                .hasMessageContaining("fulfillment location");
    }

    @Test
    void idempotentReplayWithDifferentLocationConflicts() {
        when(refunds.findByIdempotencyKey(orderId, "cancel-1")).thenReturn(Optional.of(new RefundRecord(refundId,
                orderId, sellerId, "cancel-1", 1_000L, OrderRefundStatus.PARTIALLY_RECORDED, NOW,
                List.of(new RefundItem(itemId, 3)))));
        when(refunds.findLocationsByRefundId(refundId)).thenReturn(List.of(
                new RefundItemLocation(itemId, 3, locationA)));

        assertThatThrownBy(() -> service.cancelAtLocations(cancellation(locationB, 3)))
                .isInstanceOf(OrderException.class)
                .hasMessageContaining("different refund facts");
    }

    @Test
    void replayWithSameLocationReturnsPriorWithoutNewInsert() {
        when(refunds.findByIdempotencyKey(orderId, "cancel-1")).thenReturn(Optional.of(new RefundRecord(refundId,
                orderId, sellerId, "cancel-1", 1_000L, OrderRefundStatus.PARTIALLY_RECORDED, NOW,
                List.of(new RefundItem(itemId, 3)))));
        when(refunds.findLocationsByRefundId(refundId)).thenReturn(List.of(
                new RefundItemLocation(itemId, 3, locationA)));

        var response = service.cancelAtLocations(cancellation(locationA, 3));

        assertThat(response.refundId()).isEqualTo(refundId);
    }

    @Test
    @SuppressWarnings("unchecked")
    void confirmedCancellationStagesExactLocationRestock() {
        RefundRecord record = new RefundRecord(refundId, orderId, sellerId, "cancel-1", 1_000L,
                OrderRefundStatus.PARTIALLY_RECORDED, NOW, List.of(new RefundItem(itemId, 3)));
        when(refunds.findLocationsByRefundId(refundId)).thenReturn(List.of(
                new RefundItemLocation(itemId, 3, locationA)));
        when(refunds.completedRefundedQuantitiesByOrder(orderId)).thenReturn(Map.of(itemId, 3));
        when(refunds.findSummary(orderId)).thenReturn(Optional.empty());

        Object ledger = ReflectionTestUtils.getField(service, "refundLedger");
        ReflectionTestUtils.invokeMethod(ledger, "apply", record);

        ArgumentCaptor<Map<UUID, Map<String, Integer>>> locations = ArgumentCaptor.forClass(Map.class);
        verify(restock).stageAtLocations(eq(refundId), eq(orderId), eq(workflowId), eq(sellerId),
                locations.capture());
        assertThat(locations.getValue()).containsEntry(locationA, Map.of("SKU-1", 3));
    }

    @Test
    void rejectsDuplicateCancellationItems() {
        OrderRequest.Cancellation duplicate = new OrderRequest.Cancellation(sellerId, orderId, "cancel-1",
                List.of(new OrderRequest.Cancellation.Item(itemId, 1, locationA),
                        new OrderRequest.Cancellation.Item(itemId, 1, locationA)));

        assertThatThrownBy(() -> service.cancelAtLocations(duplicate))
                .isInstanceOf(OrderException.class)
                .hasMessageContaining("Duplicate");
    }

    @Test
    void rejectsCancellationAfterShipmentStarts() {
        when(fulfillment.status()).thenReturn(FulfillmentStatus.SHIPPED);

        assertThatThrownBy(() -> service.cancelAtLocations(cancellation(locationA, 1)))
                .isInstanceOf(OrderException.class)
                .hasMessageContaining("shipment");
    }

    @Test
    void rejectsLocationThatIsNotInTheWorkflow() {
        UUID unknown = UUID.randomUUID();

        assertThatThrownBy(() -> service.cancelAtLocations(cancellation(unknown, 1)))
                .isInstanceOf(OrderException.class)
                .hasMessageContaining("location allocation");
    }

    @Test
    void sameKeyWithDifferentQuantityConflicts() {
        when(refunds.findByIdempotencyKey(orderId, "cancel-1")).thenReturn(Optional.of(new RefundRecord(refundId,
                orderId, sellerId, "cancel-1", 1_000L, OrderRefundStatus.PARTIALLY_RECORDED, NOW,
                List.of(new RefundItem(itemId, 3)))));
        when(refunds.findLocationsByRefundId(refundId)).thenReturn(List.of(
                new RefundItemLocation(itemId, 3, locationA)));

        assertThatThrownBy(() -> service.cancelAtLocations(cancellation(locationA, 2)))
                .isInstanceOf(OrderException.class)
                .hasMessageContaining("different refund facts");
    }

    /**
     * location 할당(5개)은 이미 예약된 수량과 합쳐 소진된다: 이미 2개가 예약된 location에서 3개는 정확히 맞아 허용하고,
     * 4개는 초과다. 비어 있는 location에서는 할당 전부(5개)까지 허용한다. 0 이하 수량은 요청 단계에서 거절한다.
     */
    @Test
    void locationAllocationIsConsumedAcrossReservationsAndAnExactFitIsAccepted() {
        when(refunds.reservedLocationQuantities(orderId)).thenReturn(Map.of(itemId, Map.of(locationA, 2)));

        assertThatThrownBy(() -> service.cancelAtLocations(cancellation(locationA, 4)))
                .isInstanceOf(OrderException.class).hasMessageContaining("location allocation");
        service.cancelAtLocations(cancellation(locationA, 3));
        verify(refunds).insertRequestItem(refundId, itemId, 3, locationA);

        when(refunds.reservedLocationQuantities(orderId)).thenReturn(Map.of());
        service.cancelAtLocations(cancellation(locationA, 5));
        verify(refunds).insertRequestItem(refundId, itemId, 5, locationA);
        assertThatThrownBy(() -> service.cancelAtLocations(cancellation(locationA, 0)))
                .isInstanceOf(OrderException.class);
    }

    private OrderRequest.Cancellation cancellation(UUID location, int quantity) {
        return new OrderRequest.Cancellation(sellerId, orderId, "cancel-1",
                List.of(new OrderRequest.Cancellation.Item(itemId, quantity, location)));
    }

    private ReservationWorkflowSnapshot workflow() {
        return new ReservationWorkflowSnapshot(workflowId, orderId, "workflow-key",
                LocationReservationWorkflowState.CLAIMED, 1, null, NOW, NOW, null,
                List.of(new ReservationWorkflowLocationSnapshot(locationA, "location-key",
                        LocationReservationState.CLAIMED, UUID.randomUUID(), NOW, null, NOW,
                        List.of(new ReservationWorkflowItemRecord(sellerId, "SKU-1", 5)))));
    }
}
