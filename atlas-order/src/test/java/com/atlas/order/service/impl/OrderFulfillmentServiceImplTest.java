package com.atlas.order.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.order.exception.OrderException;
import com.atlas.order.persistence.entity.OrderFulfillment;
import com.atlas.order.persistence.entity.PurchaseOrder;
import com.atlas.order.model.FulfillmentStatus;
import com.atlas.order.model.OrderState;
import com.atlas.order.repository.OrderFulfillmentRepository;
import com.atlas.order.repository.OrderRefundRepository;
import com.atlas.order.repository.OrderRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import com.atlas.order.dto.request.OrderRequest;
import com.atlas.order.exception.LocationClientException;
import com.atlas.order.model.LocationReservationWorkflowState;
import com.atlas.order.model.LocationRestockState;
import com.atlas.order.persistence.entity.OrderItem;
import com.atlas.order.persistence.entity.OrderShipment;
import com.atlas.order.persistence.projection.LocationRestock;
import com.atlas.order.persistence.projection.ReservationWorkflowItemRecord;
import com.atlas.order.persistence.projection.ReservationWorkflowLocationSnapshot;
import com.atlas.order.persistence.projection.ReservationWorkflowSnapshot;
import com.atlas.order.repository.LocationReservationRepository;
import com.atlas.order.repository.LocationRestockRepository;
import com.atlas.order.repository.OrderItemRepository;
import com.atlas.order.repository.OrderShipmentRepository;
import com.atlas.order.service.LocationClient;
import com.atlas.order.service.LocationRestockService;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;

class OrderFulfillmentServiceImplTest {
    private static final Instant NOW = Instant.parse("2026-11-04T00:00:00Z");
    private static final UUID ORDER_ID = UUID.randomUUID();

    @Test
    void summaryTracksPartialDispatchThenFullDispatchAndDelivery() {
        OrderFulfillment fulfillment = new OrderFulfillment(ORDER_ID, NOW);
        assertTrue(fulfillment.start(NOW.plusSeconds(1)));
        assertFalse(fulfillment.start(NOW.plusSeconds(2)));
        assertTrue(fulfillment.refreshSummary(4, 2, 0, NOW.plusSeconds(3)));
        assertEquals(FulfillmentStatus.PARTIALLY_SHIPPED, fulfillment.status());
        assertEquals(NOW.plusSeconds(1), fulfillment.inProgressAt());
        assertEquals(null, fulfillment.shippedAt());
        assertFalse(fulfillment.refreshSummary(4, 2, 1, NOW.plusSeconds(4)));
        assertEquals(FulfillmentStatus.PARTIALLY_SHIPPED, fulfillment.status());
        assertEquals(NOW.plusSeconds(4), fulfillment.updatedAt());
        assertTrue(fulfillment.refreshSummary(4, 4, 2, NOW.plusSeconds(5)));
        assertEquals(FulfillmentStatus.SHIPPED, fulfillment.status());
        assertEquals(NOW.plusSeconds(5), fulfillment.shippedAt());
        assertEquals(null, fulfillment.deliveredAt());
        assertTrue(fulfillment.refreshSummary(4, 4, 4, NOW.plusSeconds(6)));
        assertEquals(FulfillmentStatus.DELIVERED, fulfillment.status());
        assertEquals(NOW.plusSeconds(6), fulfillment.deliveredAt());
    }


    @Test
    void handlesMultiItemTotalsAboveIntegerRange() {
        OrderFulfillment fulfillment = new OrderFulfillment(ORDER_ID, NOW);
        fulfillment.start(NOW.plusSeconds(1));

        assertTrue(fulfillment.refreshSummary(3_000_000_000L, 1_500_000_000L, 0, NOW.plusSeconds(2)));
        assertEquals(FulfillmentStatus.PARTIALLY_SHIPPED, fulfillment.status());
    }

    @Test
    void doesNotClaimDeliveredWhenNoQuantityIsShippable() {
        OrderFulfillment fulfillment = new OrderFulfillment(ORDER_ID, NOW);
        fulfillment.start(NOW.plusSeconds(1));
        assertFalse(fulfillment.refreshSummary(0, 0, 0, NOW.plusSeconds(2)));
        assertEquals(FulfillmentStatus.IN_PROGRESS, fulfillment.status());
        assertEquals(null, fulfillment.shippedAt());
        assertEquals(null, fulfillment.deliveredAt());
    }

    @Test
    void rejectsInvalidTotalsAndInvalidStartProgression() {
        OrderFulfillment fulfillment = new OrderFulfillment(ORDER_ID, NOW);
        assertThrows(IllegalStateException.class,
                () -> fulfillment.refreshSummary(3, 4, 0, NOW.plusSeconds(1)));
        fulfillment.start(NOW.plusSeconds(2));
        fulfillment.refreshSummary(3, 3, 0, NOW.plusSeconds(3));
        assertThrows(OrderException.class, () -> fulfillment.start(NOW.plusSeconds(4)));
    }

    @Test
    void initializeIsIdempotent() {
        OrderFulfillmentRepository fulfillments = mock(OrderFulfillmentRepository.class);
        OrderRepository orders = mock(OrderRepository.class);
        OrderRefundRepository refunds = mock(OrderRefundRepository.class);
        PurchaseOrder order = paidOrder();
        when(orders.findWithLockByOrderId(ORDER_ID)).thenReturn(Optional.of(order));
        when(fulfillments.findById(ORDER_ID)).thenReturn(Optional.empty())
                .thenReturn(Optional.of(new OrderFulfillment(ORDER_ID, NOW)));
        OrderFulfillmentServiceImpl service = new OrderFulfillmentServiceImpl(orders, fulfillments, refunds,
                Clock.fixed(NOW, ZoneOffset.UTC));

        service.initialize(ORDER_ID);
        service.initialize(ORDER_ID);

        verify(fulfillments).save(any(OrderFulfillment.class));
    }

    @Test
    void startRequiresPaidSellerOwnershipAndNotFullyRefunded() {
        OrderFulfillmentRepository fulfillments = mock(OrderFulfillmentRepository.class);
        OrderRepository orders = mock(OrderRepository.class);
        OrderRefundRepository refunds = mock(OrderRefundRepository.class);
        UUID sellerId = UUID.randomUUID();
        PurchaseOrder order = paidOrder();
        when(order.sellerId()).thenReturn(sellerId);
        when(orders.findWithLockByOrderId(ORDER_ID)).thenReturn(Optional.of(order));
        when(fulfillments.findById(ORDER_ID)).thenReturn(Optional.of(new OrderFulfillment(ORDER_ID, NOW)));
        when(refunds.isFullyRefunded(ORDER_ID)).thenReturn(true);
        OrderFulfillmentServiceImpl service = new OrderFulfillmentServiceImpl(orders, fulfillments, refunds,
                Clock.fixed(NOW, ZoneOffset.UTC));

        OrderException exception = assertThrows(OrderException.class, () -> service.start(sellerId, ORDER_ID));
        assertEquals(OrderException.Code.CONFLICT, exception.code());
        verify(fulfillments, never()).save(any(OrderFulfillment.class));
    }

    private static PurchaseOrder paidOrder() {
        PurchaseOrder order = mock(PurchaseOrder.class);
        when(order.state()).thenReturn(OrderState.PAID);
        when(order.orderId()).thenReturn(ORDER_ID);
        when(order.sellerId()).thenReturn(UUID.randomUUID());
        return order;
    }

    @Nested
    static class OrderShipmentServiceImplTest {


        @Test
        void rejectsOrderItemOwnedByDifferentSeller() {
            UUID sellerId = UUID.randomUUID();
            UUID otherSellerId = UUID.randomUUID();
            UUID orderId = UUID.randomUUID();
            UUID orderItemId = UUID.randomUUID();

            OrderRepository orders = mock(OrderRepository.class);
            OrderItemRepository orderItems = mock(OrderItemRepository.class);
            OrderShipmentRepository shipments = mock(OrderShipmentRepository.class);
            OrderFulfillmentRepository fulfillments = mock(OrderFulfillmentRepository.class);
            OrderRefundRepository refunds = mock(OrderRefundRepository.class);
            PurchaseOrder order = mock(PurchaseOrder.class);
            when(order.sellerId()).thenReturn(sellerId);
            when(order.state()).thenReturn(OrderState.PAID);
            when(orders.findWithLockByOrderId(orderId)).thenReturn(Optional.of(order));

            OrderFulfillment fulfillment = new OrderFulfillment(orderId, Instant.EPOCH);
            fulfillment.start(Instant.EPOCH.plusSeconds(1));
            when(fulfillments.findById(orderId)).thenReturn(Optional.of(fulfillment));
            OrderItem foreignItem = mock(OrderItem.class);
            when(foreignItem.orderItemId()).thenReturn(orderItemId);
            when(foreignItem.sellerId()).thenReturn(otherSellerId);
            when(orderItems.findByOrderOrderIdOrderBySkuIdAsc(orderId)).thenReturn(List.of(foreignItem));
            when(shipments.findByOrderOrderIdAndIdempotencyKey(orderId, "foreign-item"))
                    .thenReturn(Optional.empty());

            OrderShipmentServiceImpl service = new OrderShipmentServiceImpl(
                    orders, orderItems, shipments, fulfillments, refunds,
                    Clock.fixed(Instant.EPOCH.plusSeconds(2), ZoneOffset.UTC), Optional.empty());
            OrderRequest.Shipment request = new OrderRequest.Shipment(sellerId, orderId, "foreign-item", null, null,
                    List.of(new OrderRequest.Shipment.Item(orderItemId, 1)));

            OrderException failure = assertThrows(OrderException.class, () -> service.create(request));

            assertEquals(OrderException.Code.INVALID_REQUEST, failure.code());
            verify(shipments, never()).save(any(OrderShipment.class));
        }

    }

    @Nested
    static class LocationRestockServiceImplTest {

        private static final Instant NOW = Instant.parse("2026-11-09T12:00:00Z");

        @Test
        void stagesReturnRestockAtTheShipmentLocationAndItsReservation() {
            LocationReservationRepository workflows = mock(LocationReservationRepository.class);
            LocationRestockRepository restocks = mock(LocationRestockRepository.class);
            LocationClient inventory = mock(LocationClient.class);
            UUID orderId = UUID.randomUUID();
            UUID workflowId = UUID.randomUUID();
            UUID refundId = UUID.randomUUID();
            UUID sellerId = UUID.randomUUID();
            UUID locationA = UUID.randomUUID();
            UUID locationB = UUID.randomUUID();
            UUID reservationA = UUID.randomUUID();
            UUID reservationB = UUID.randomUUID();
            ReservationWorkflowSnapshot workflow = workflow(orderId,
                    location(locationA, reservationA, sellerId, "sku-a", 2),
                    location(locationB, reservationB, sellerId, "sku-a", 1));
            when(workflows.findByWorkflowId(workflowId)).thenReturn(workflow);
            LocationRestockService service = service(workflows, restocks, inventory);

            service.stageAtLocations(refundId, orderId, workflowId, sellerId,
                    Map.of(locationA, Map.of("sku-a", 1), locationB, Map.of("sku-a", 1)));

            verify(restocks).insert(LocationRestockServiceImpl.restockKey(refundId), locationA, refundId, orderId,
                    workflowId, reservationA, List.of(new ReservationWorkflowItemRecord(sellerId, "sku-a", 1)), NOW);
            verify(restocks).insert(LocationRestockServiceImpl.restockKey(refundId), locationB, refundId, orderId,
                    workflowId, reservationB, List.of(new ReservationWorkflowItemRecord(sellerId, "sku-a", 1)), NOW);
        }

        @Test
        void rejectsRestockQuantityAboveTheSourceLocationClaim() {
            LocationReservationRepository workflows = mock(LocationReservationRepository.class);
            LocationRestockRepository restocks = mock(LocationRestockRepository.class);
            LocationClient inventory = mock(LocationClient.class);
            UUID orderId = UUID.randomUUID();
            UUID workflowId = UUID.randomUUID();
            UUID refundId = UUID.randomUUID();
            UUID sellerId = UUID.randomUUID();
            UUID location = UUID.randomUUID();
            ReservationWorkflowSnapshot workflow = workflow(orderId, location(location, UUID.randomUUID(), sellerId, "sku-a", 1));
            when(workflows.findByWorkflowId(workflowId)).thenReturn(workflow);

            assertThatThrownBy(() -> service(workflows, restocks, inventory).stageAtLocations(refundId, orderId,
                    workflowId, sellerId, Map.of(location, Map.of("sku-a", 2))))
                    .isInstanceOf(OrderException.class);

            verifyNoInteractions(restocks);
        }

        /**
         * 재고 복원은 판매된 위치 순서대로 요청 수량을 채우고(2+1 위치에서 3개 환불 = 2,1), 이미 채운 위치는 건너뛴다.
         * 판매한 수량보다 많이 환불하면 CONFLICT다. 판매자가 다른 줄은 다른 판매자의 환불에 쓰지 않는다.
         */
        @Test
        void restocksSoldQuantitiesLocationByLocationAndRefusesToRestoreMoreThanWasSold() {
            LocationReservationRepository workflows = mock(LocationReservationRepository.class);
            LocationRestockRepository restocks = mock(LocationRestockRepository.class);
            UUID orderId = UUID.randomUUID();
            UUID workflowId = UUID.randomUUID();
            UUID refundId = UUID.randomUUID();
            UUID sellerId = UUID.randomUUID();
            UUID locationA = UUID.randomUUID();
            UUID locationB = UUID.randomUUID();
            UUID reservationA = UUID.randomUUID();
            UUID reservationB = UUID.randomUUID();
            ReservationWorkflowSnapshot workflow = workflow(orderId,
                    location(locationA, reservationA, UUID.randomUUID(), "sku-a", 9),
                    location(locationA, reservationA, sellerId, "sku-a", 2),
                    location(locationB, reservationB, sellerId, "sku-a", 1));
            when(workflows.findByWorkflowId(workflowId)).thenReturn(workflow);
            LocationRestockService service = service(workflows, restocks, mock(LocationClient.class));

            service.stage(refundId, orderId, workflowId, sellerId, Map.of("sku-a", 3));

            verify(restocks).insert(LocationRestockServiceImpl.restockKey(refundId), locationA, refundId, orderId,
                    workflowId, reservationA, List.of(new ReservationWorkflowItemRecord(sellerId, "sku-a", 2)), NOW);
            verify(restocks).insert(LocationRestockServiceImpl.restockKey(refundId), locationB, refundId, orderId,
                    workflowId, reservationB, List.of(new ReservationWorkflowItemRecord(sellerId, "sku-a", 1)), NOW);

            // 첫 위치에서 요청이 다 채워지면 다음 위치는 건드리지 않는다.
            LocationRestockRepository partial = mock(LocationRestockRepository.class);
            service(workflows, partial, mock(LocationClient.class)).stage(refundId, orderId, workflowId, sellerId,
                    Map.of("sku-a", 2));
            verify(partial).insert(LocationRestockServiceImpl.restockKey(refundId), locationA, refundId, orderId,
                    workflowId, reservationA, List.of(new ReservationWorkflowItemRecord(sellerId, "sku-a", 2)), NOW);
            verify(partial, never()).insert(any(), eq(locationB), any(), any(), any(), any(), any(), any());

            assertThatThrownBy(() -> service(workflows, mock(LocationRestockRepository.class), mock(LocationClient.class))
                    .stage(refundId, orderId, workflowId, sellerId, Map.of("sku-a", 4)))
                    .isInstanceOf(OrderException.class);
        }



        private static LocationRestockService service(LocationReservationRepository workflows,
                LocationRestockRepository restocks, LocationClient inventory) {
            return new LocationRestockServiceImpl(workflows, restocks, inventory, Clock.fixed(NOW, ZoneOffset.UTC),
                    Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofMinutes(1), 4);
        }

        private static ReservationWorkflowSnapshot workflow(UUID orderId, ReservationWorkflowLocationSnapshot... locations) {
            ReservationWorkflowSnapshot workflow = mock(ReservationWorkflowSnapshot.class);
            when(workflow.orderId()).thenReturn(orderId);
            when(workflow.state()).thenReturn(LocationReservationWorkflowState.CLAIMED);
            when(workflow.locations()).thenReturn(List.of(locations));
            return workflow;
        }

        private static ReservationWorkflowLocationSnapshot location(UUID locationId, UUID reservationId, UUID sellerId, String skuId,
                int quantity) {
            ReservationWorkflowLocationSnapshot location = mock(ReservationWorkflowLocationSnapshot.class);
            when(location.fulfillmentLocationId()).thenReturn(locationId);
            when(location.reservationId()).thenReturn(reservationId);
            when(location.items()).thenReturn(List.of(new ReservationWorkflowItemRecord(sellerId, skuId, quantity)));
            return location;
        }

    }
}
