package com.atlas.order.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.atlas.order.dto.response.RefundResponse;
import com.atlas.order.dto.request.OrderRequest;
import com.atlas.inventory.service.InventoryService;
import com.atlas.order.exception.OrderException;
import com.atlas.order.persistence.projection.RefundRecord;
import com.atlas.order.persistence.projection.RefundRecord.Item;
import com.atlas.order.persistence.projection.RefundRecord.ItemLocation;
import com.atlas.order.model.OrderRefundStatus;
import com.atlas.order.model.OrderRefundPaymentStatus;
import com.atlas.order.model.OrderReturnInspectionResult;
import com.atlas.order.repository.OrderFulfillmentRepository;
import com.atlas.order.repository.OrderItemRepository;
import com.atlas.order.repository.OrderRefundRepository;
import com.atlas.order.repository.OrderReturnRepository;
import com.atlas.order.repository.OrderRepository;
import com.atlas.order.persistence.entity.OrderFulfillment;
import com.atlas.order.persistence.entity.OrderItem;
import com.atlas.order.persistence.entity.OrderReturn;
import com.atlas.order.persistence.entity.OrderReturnItem;
import com.atlas.order.persistence.entity.PurchaseOrder;
import com.atlas.order.model.FulfillmentStatus;
import com.atlas.order.model.OrderReturnStatus;
import com.atlas.order.model.OrderState;

import com.atlas.settlement.service.SettlementService;
import com.atlas.payment.service.PaymentService;
import com.atlas.payment.dto.response.PaymentRefundResponse;
import com.atlas.payment.model.PaymentRefundState;
import static org.mockito.Mockito.verify;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.atlas.catalog.service.SellerAccountStanding;
import com.atlas.order.config.ReturnPolicy;
import com.atlas.order.dto.response.ReturnResponse;
import com.atlas.order.model.LocationReservationState;
import com.atlas.order.model.LocationReservationWorkflowState;
import com.atlas.order.persistence.projection.ReservationWorkflowSnapshot;
import com.atlas.order.persistence.projection.ReservationWorkflowSnapshot.Location;
import com.atlas.order.persistence.projection.ReservationWorkflowSnapshot.WorkflowItem;
import com.atlas.order.repository.LocationReservationRepository;
import com.atlas.order.repository.OrderShipmentRepository;
import com.atlas.order.service.LocationRestockService;
import com.atlas.order.service.OrderRefundService;
import com.atlas.order.service.RefundPaymentProcessService;
import com.atlas.payment.dto.response.PaymentProviderAdjustmentResponse;
import com.atlas.payment.exception.PaymentException;
import com.atlas.payment.model.ProviderAdjustmentKind;
import com.atlas.payment.model.ProviderAdjustmentStatus;
import com.atlas.settlement.dto.request.SettlementPostingRequest;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.springframework.transaction.TransactionStatus;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

class OrderRefundServiceImplTest {
    @Test
    void asyncResultDeliverySkipsSynchronousReconcile() {
        OrderRefundRepository refunds = mock(OrderRefundRepository.class);
        PaymentService payments = mock(PaymentService.class);
        OrderRefundServiceImpl service = new OrderRefundServiceImpl(mock(PlatformTransactionManager.class),
                mock(OrderRepository.class), mock(OrderItemRepository.class), mock(OrderFulfillmentRepository.class),
                refunds, mock(OrderReturnRepository.class), mock(InventoryService.class),
                mock(SettlementService.class), payments, Clock.fixed(Instant.parse("2026-01-02T00:00:00Z"), ZoneOffset.UTC),
                Optional.empty(), seller -> false);
        service.setResultEventAsyncDelivery(true);

        service.reconcilePayPalRefundResult(UUID.randomUUID());

        verifyNoInteractions(payments, refunds);
    }

    @Test
    void nonRetryableRefundFailureRoutesReleaseThroughRefundProcess() {
        UUID sellerId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID itemId = UUID.randomUUID();
        UUID refundId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        PurchaseOrder order = mock(PurchaseOrder.class);
        when(order.orderId()).thenReturn(orderId);
        when(order.sellerId()).thenReturn(sellerId);
        when(order.state()).thenReturn(OrderState.PAID);
        OrderItem item = new OrderItem(order, UUID.randomUUID(), sellerId, "SKU-TEST", "Product", 3, 1_000, 43);
        ReflectionTestUtils.setField(item, "orderItemId", itemId);
        OrderRepository orders = mock(OrderRepository.class);
        when(orders.findWithLockByOrderId(orderId)).thenReturn(Optional.of(order));
        when(orders.findById(orderId)).thenReturn(Optional.of(order));
        OrderItemRepository items = mock(OrderItemRepository.class);
        when(items.findByOrderOrderIdOrderBySkuIdAsc(orderId)).thenReturn(List.of(item));
        OrderFulfillmentRepository fulfillments = mock(OrderFulfillmentRepository.class);
        OrderFulfillment fulfillment = mock(OrderFulfillment.class);
        when(fulfillment.status()).thenReturn(FulfillmentStatus.UNFULFILLED);
        when(fulfillments.findById(orderId)).thenReturn(Optional.of(fulfillment));
        OrderRefundRepository refunds = mock(OrderRefundRepository.class);
        when(refunds.insertRequest(any(), any(), any(), any(), anyLong(), any(), any())).thenReturn(refundId);
        when(refunds.paymentStatus(refundId)).thenReturn(OrderRefundPaymentStatus.PENDING);
        when(refunds.paymentIdempotencyKey(refundId)).thenReturn("payment-key");
        when(refunds.paymentOperationId(refundId)).thenReturn(Optional.of(operationId));
        when(refunds.findByRefundId(refundId)).thenReturn(Optional.of(new RefundRecord(refundId, orderId, sellerId,
                "key", 2_957, OrderRefundStatus.FULLY_RECORDED, Instant.parse("2026-01-01T00:00:00Z"), List.of())));
        PaymentService payments = mock(PaymentService.class);
        when(payments.prepareRefundOrder(eq(orderId), any(), anyLong()))
                .thenReturn(new PaymentRefundResponse(operationId, UUID.randomUUID(), "capture", 2_957,
                        "KRW", null, PaymentRefundState.PENDING, Instant.parse("2026-01-02T00:00:00Z")));
        when(payments.refundOrder(eq(orderId), eq("payment-key"), anyLong()))
                .thenThrow(new PaymentException(PaymentException.Code.NOT_FOUND, "missing"));
        SettlementService settlement = mock(SettlementService.class);
        PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        RefundPaymentProcessService process = mock(RefundPaymentProcessService.class);
        OrderRefundServiceImpl service = new OrderRefundServiceImpl(transactions, orders, items, fulfillments, refunds,
                mock(OrderReturnRepository.class), mock(InventoryService.class), settlement, payments,
                Clock.fixed(Instant.parse("2026-01-02T00:00:00Z"), ZoneOffset.UTC), Optional.empty(), seller -> false);
        service.setRefundPaymentProcessService(process);

        assertThrows(PaymentException.class, () -> service.refund(new OrderRequest.Refund(sellerId, orderId, "key",
                List.of(new OrderRequest.Refund.Item(itemId, 1)))));

        verify(process).schedule(eq(refundId), eq(operationId), eq(OrderRefundPaymentStatus.FAILED), any());
        verify(process).process(refundId);
        verify(settlement, never()).releaseRefundReservation(any());
    }

    @Test
    void replaysRefundWhenDatabaseUuidOrderDiffersFromJavaNaturalOrder() {
        UUID sellerId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID refundId = UUID.randomUUID();
        UUID javaFirst = UUID.fromString("00000000-0000-0000-8000-000000000000");
        UUID javaSecond = UUID.fromString("00000000-0000-0000-7fff-ffffffffffff");
        String idempotencyKey = "refund-replay-key";
        OrderRefundRepository refunds = mock(OrderRefundRepository.class);
        PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        OrderRepository orders = mock(OrderRepository.class);
        PurchaseOrder order = mock(PurchaseOrder.class);
        when(order.sellerId()).thenReturn(sellerId);
        when(order.state()).thenReturn(OrderState.PAID);
        when(orders.findWithLockByOrderId(orderId)).thenReturn(Optional.of(order));
        when(orders.findById(orderId)).thenReturn(Optional.of(order));
        OrderFulfillmentRepository fulfillments = mock(OrderFulfillmentRepository.class);
        OrderFulfillment fulfillment = mock(OrderFulfillment.class);
        when(fulfillment.status()).thenReturn(FulfillmentStatus.UNFULFILLED);
        when(fulfillments.findById(orderId)).thenReturn(Optional.of(fulfillment));
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(refunds.findByIdempotencyKey(orderId, idempotencyKey)).thenReturn(Optional.of(new RefundRecord(
                refundId, orderId, sellerId, idempotencyKey, 200, OrderRefundStatus.PARTIALLY_RECORDED,
                Instant.parse("2026-01-01T00:00:00Z"), List.of(new Item(javaSecond, 1),
                new Item(javaFirst, 1)))));
        when(refunds.paymentStatus(refundId)).thenReturn(OrderRefundPaymentStatus.NOT_APPLICABLE);
        OrderRefundServiceImpl service = new OrderRefundServiceImpl(transactions, orders,
                mock(OrderItemRepository.class), fulfillments, refunds,
                mock(OrderReturnRepository.class), mock(InventoryService.class), mock(SettlementService.class),
                mock(PaymentService.class), Clock.fixed(Instant.parse("2026-01-02T00:00:00Z"), ZoneOffset.UTC), Optional.empty(),
                seller -> false);

        RefundResponse.Refund response = service.refund(new OrderRequest.Refund(sellerId, orderId, idempotencyKey,
                List.of(new OrderRequest.Refund.Item(javaSecond, 1), new OrderRequest.Refund.Item(javaFirst, 1))));

        assertEquals(refundId, response.refundId());
    }

    @Test
    void operatorRetryCreatesNewClaimRejectedRefundAfterFailedAttempt() {
        UUID checkoutId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID sellerId = UUID.randomUUID();
        UUID failedRefundId = UUID.randomUUID();
        UUID retryRefundId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        UUID itemId = UUID.randomUUID();
        PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        OrderRepository orders = mock(OrderRepository.class);
        PurchaseOrder order = mock(PurchaseOrder.class);
        when(order.orderId()).thenReturn(orderId);
        when(order.checkoutId()).thenReturn(checkoutId);
        when(order.sellerId()).thenReturn(sellerId);
        when(order.state()).thenReturn(OrderState.INVENTORY_CLAIM_PENDING);
        when(order.reservationWorkflowId()).thenReturn(UUID.randomUUID());
        when(orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId)).thenReturn(List.of(order));
        OrderItemRepository items = mock(OrderItemRepository.class);
        OrderItem item = mock(OrderItem.class);
        when(item.sellerId()).thenReturn(sellerId);
        when(item.orderItemId()).thenReturn(itemId);
        when(item.quantity()).thenReturn(1);
        when(item.lineTotalWon()).thenReturn(100L);
        when(items.findByOrderOrderIdOrderBySkuIdAsc(orderId)).thenReturn(List.of(item));
        OrderRefundRepository refunds = mock(OrderRefundRepository.class);
        RefundRecord failed = new RefundRecord(failedRefundId, orderId, sellerId, "claim-rejected:" + checkoutId,
                100, OrderRefundStatus.FULLY_RECORDED, Instant.parse("2026-01-01T00:00:00Z"),
                List.of(new Item(itemId, 1)));
        RefundRecord retried = new RefundRecord(retryRefundId, orderId, sellerId,
                "claim-rejected:" + checkoutId + "-r1", 100, OrderRefundStatus.FULLY_RECORDED,
                Instant.parse("2026-01-02T00:00:00Z"), List.of(new Item(itemId, 1)));
        when(refunds.findLatestByKeyPrefix(orderId, "claim-rejected:" + checkoutId)).thenReturn(Optional.of(failed));
        when(refunds.paymentStatus(failedRefundId)).thenReturn(OrderRefundPaymentStatus.FAILED);
        when(refunds.countByKeyPrefix(orderId, "claim-rejected:" + checkoutId + "-r")).thenReturn(0);
        when(refunds.insertRequest(any(), any(), any(), any(), anyLong(), any(), any())).thenReturn(retryRefundId);
        when(refunds.findByRefundId(retryRefundId)).thenReturn(Optional.of(retried));
        when(refunds.paymentStatus(retryRefundId)).thenReturn(OrderRefundPaymentStatus.PENDING);
        when(refunds.paymentOperationId(retryRefundId)).thenReturn(Optional.empty());
        PaymentService payments = mock(PaymentService.class);
        when(payments.prepareRefundCheckout(eq(checkoutId), any(), eq(100L)))
                .thenReturn(new PaymentRefundResponse(operationId, UUID.randomUUID(), "capture", 100,
                        "KRW", null, PaymentRefundState.PENDING, Instant.parse("2026-01-02T00:00:00Z")));
        SettlementService settlement = mock(SettlementService.class);
        OrderRefundServiceImpl service = new OrderRefundServiceImpl(transactions, orders, items,
                mock(OrderFulfillmentRepository.class), refunds, mock(OrderReturnRepository.class),
                mock(InventoryService.class), settlement, payments,
                Clock.fixed(Instant.parse("2026-01-02T00:00:00Z"), ZoneOffset.UTC), Optional.empty(), seller -> false);

        List<UUID> operations = service.retryClaimRejectedRefunds(checkoutId, "operator-7");

        assertEquals(List.of(operationId), operations);
        verify(settlement).reserveRefund(any());
        verify(refunds).recordOperatorRefundAudit(eq(retryRefundId), eq(orderId), eq(sellerId), eq(100L),
                eq("operator-7"), any());
    }

    @Test
    void completedClaimRejectedRefundReversesSettlementButDoesNotRestoreInventory() {
        UUID orderId = UUID.randomUUID();
        UUID sellerId = UUID.randomUUID();
        UUID refundId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        UUID itemId = UUID.randomUUID();
        RefundRecord record = new RefundRecord(refundId, orderId, sellerId, "claim-rejected:checkout", 200,
                OrderRefundStatus.FULLY_RECORDED, Instant.parse("2026-01-01T00:00:00Z"),
                List.of(new Item(itemId, 2)));
        PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        OrderRepository orders = mock(OrderRepository.class);
        PurchaseOrder order = mock(PurchaseOrder.class);
        when(order.orderId()).thenReturn(orderId);
        when(order.sellerId()).thenReturn(sellerId);
        when(order.state()).thenReturn(OrderState.INVENTORY_CLAIM_PENDING);
        when(orders.findWithLockByOrderId(orderId)).thenReturn(Optional.of(order));
        OrderItemRepository itemRepository = mock(OrderItemRepository.class);
        OrderItem item = mock(OrderItem.class);
        when(item.orderItemId()).thenReturn(itemId);
        when(item.sellerId()).thenReturn(sellerId);
        when(item.quantity()).thenReturn(2);
        when(item.skuId()).thenReturn("sku-1");
        when(itemRepository.findByOrderOrderIdOrderBySkuIdAsc(orderId)).thenReturn(List.of(item));
        OrderRefundRepository refunds = mock(OrderRefundRepository.class);
        when(refunds.findByPaymentOperationId(operationId)).thenReturn(Optional.of(record));
        when(refunds.updatePaymentStatus(refundId, OrderRefundPaymentStatus.COMPLETED)).thenReturn(true);
        when(refunds.paymentStatus(refundId)).thenReturn(OrderRefundPaymentStatus.COMPLETED);
        when(refunds.findByRefundId(refundId)).thenReturn(Optional.of(record));
        when(refunds.completedRefundedQuantitiesByOrder(orderId)).thenReturn(Map.of(itemId, 2));
        when(refunds.findSummary(orderId)).thenReturn(Optional.empty());
        PaymentService payments = mock(PaymentService.class);
        when(payments.findRefundOperation(operationId)).thenReturn(new PaymentRefundResponse(operationId,
                UUID.randomUUID(), "capture", 200, "KRW", "paypal-refund", PaymentRefundState.COMPLETED,
                Instant.parse("2026-01-01T00:00:00Z")));
        SettlementService settlement = mock(SettlementService.class);
        InventoryService inventory = mock(InventoryService.class);
        OrderRefundServiceImpl service = new OrderRefundServiceImpl(transactions, orders, itemRepository,
                mock(OrderFulfillmentRepository.class), refunds, mock(OrderReturnRepository.class), inventory,
                settlement, payments, Clock.fixed(Instant.parse("2026-01-02T00:00:00Z"), ZoneOffset.UTC),
                Optional.empty(), seller -> false);
        RefundPaymentProcessService process = mock(RefundPaymentProcessService.class);
        service.setRefundPaymentProcessService(process);

        service.reconcilePayPalRefund(operationId);

        // 정산·재고 반영은 process 단계가 맡는다. claim 거절 환불은 재고를 복원하지 않는다.
        verify(process).schedule(eq(refundId), eq(operationId), eq(OrderRefundPaymentStatus.COMPLETED), any());
        verifyNoInteractions(inventory);
    }

    @Test
    void preparesClaimRejectedRefundForEachSellerOrderWithoutRestock() {
        UUID checkoutId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID sellerId = UUID.randomUUID();
        UUID refundId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        UUID itemId = UUID.randomUUID();
        PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        OrderRepository orders = mock(OrderRepository.class);
        PurchaseOrder order = mock(PurchaseOrder.class);
        when(order.orderId()).thenReturn(orderId);
        when(order.checkoutId()).thenReturn(checkoutId);
        when(order.sellerId()).thenReturn(sellerId);
        when(order.state()).thenReturn(OrderState.INVENTORY_CLAIM_PENDING);
        when(order.reservationWorkflowId()).thenReturn(UUID.randomUUID());
        when(orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId)).thenReturn(List.of(order));
        OrderItemRepository items = mock(OrderItemRepository.class);
        OrderItem item = mock(OrderItem.class);
        when(item.sellerId()).thenReturn(sellerId);
        when(item.orderItemId()).thenReturn(itemId);
        when(item.quantity()).thenReturn(2);
        when(item.lineTotalWon()).thenReturn(200L);
        when(items.findByOrderOrderIdOrderBySkuIdAsc(orderId)).thenReturn(List.of(item));
        OrderRefundRepository refunds = mock(OrderRefundRepository.class);
        when(refunds.findByIdempotencyKey(orderId, "claim-rejected:" + checkoutId)).thenReturn(Optional.empty());
        when(refunds.insertRequest(any(), any(), any(), any(), anyLong(), any(), any())).thenReturn(refundId);
        when(refunds.findByRefundId(refundId)).thenReturn(Optional.of(new RefundRecord(
                refundId, orderId, sellerId, "claim-rejected:" + checkoutId, 200,
                OrderRefundStatus.FULLY_RECORDED, Instant.parse("2026-01-01T00:00:00Z"),
                List.of(new Item(itemId, 2)))));
        when(refunds.paymentOperationId(refundId)).thenReturn(Optional.empty());
        when(refunds.paymentStatus(refundId)).thenReturn(OrderRefundPaymentStatus.PENDING);
        PaymentService payments = mock(PaymentService.class);
        when(payments.prepareRefundCheckout(eq(checkoutId), any(), eq(200L)))
                .thenReturn(new PaymentRefundResponse(operationId, UUID.randomUUID(), "capture", 200,
                        "KRW", null, PaymentRefundState.PENDING, Instant.parse("2026-01-01T00:00:00Z")));
        SettlementService settlement = mock(SettlementService.class);
        InventoryService inventory = mock(InventoryService.class);
        OrderRefundServiceImpl service = new OrderRefundServiceImpl(transactions, orders, items,
                mock(OrderFulfillmentRepository.class), refunds, mock(OrderReturnRepository.class), inventory,
                settlement, payments, Clock.fixed(Instant.parse("2026-01-02T00:00:00Z"), ZoneOffset.UTC),
                Optional.empty(), seller -> false);

        List<UUID> operations = service.prepareClaimRejectedRefunds(checkoutId);

        assertEquals(List.of(operationId), operations);
        verify(settlement).reserveRefund(any());
        verifyNoInteractions(inventory);
    }

    @Test
    void rejectsNullRequestAsInvalidRequest() {
        OrderRefundServiceImpl service = new OrderRefundServiceImpl(
                mock(PlatformTransactionManager.class), mock(OrderRepository.class), mock(OrderItemRepository.class),
                mock(OrderFulfillmentRepository.class), mock(OrderRefundRepository.class),
                mock(OrderReturnRepository.class), mock(InventoryService.class),
                mock(SettlementService.class), mock(PaymentService.class), Clock.systemUTC(), Optional.empty(),
                seller -> false);

        OrderException exception = assertThrows(OrderException.class, () -> service.refund(null));

        assertEquals(OrderException.Code.INVALID_REQUEST, exception.code());
    }

    @Test
    void operatorRefundIsRejectedWhileSellerIsActive() {
        OrderRefundRepository refunds = mock(OrderRefundRepository.class);
        OrderRefundServiceImpl service = new OrderRefundServiceImpl(
                mock(PlatformTransactionManager.class), mock(OrderRepository.class), mock(OrderItemRepository.class),
                mock(OrderFulfillmentRepository.class), refunds,
                mock(OrderReturnRepository.class), mock(InventoryService.class),
                mock(SettlementService.class), mock(PaymentService.class), Clock.systemUTC(), Optional.empty(),
                seller -> false);

        OrderException exception = assertThrows(OrderException.class, () -> service.refundForDisabledSeller(
                new OrderRequest.OperatorRefund(UUID.randomUUID(), UUID.randomUUID(), "operator-key", "operator-7")));

        assertEquals(OrderException.Code.CONFLICT, exception.code());
        verifyNoInteractions(refunds);
    }
    @Test
    void directRefundCannotConsumeQuantityClaimedByOpenReturn() {
        for (OrderReturnStatus returnStatus : List.of(
                OrderReturnStatus.REQUESTED, OrderReturnStatus.RECEIVED, OrderReturnStatus.INSPECTION_FAILED)) {
            UUID sellerId = UUID.randomUUID();
            UUID orderId = UUID.randomUUID();
            UUID orderItemId = UUID.randomUUID();
            PurchaseOrder order = mock(PurchaseOrder.class);
            when(order.sellerId()).thenReturn(sellerId);
            when(order.state()).thenReturn(OrderState.PAID);

            OrderItem item = mock(OrderItem.class);
            when(item.sellerId()).thenReturn(sellerId);
            when(item.orderItemId()).thenReturn(orderItemId);
            when(item.quantity()).thenReturn(3);

            OrderReturn openReturn = mock(OrderReturn.class);
            OrderReturnItem returnItem = mock(OrderReturnItem.class);
            when(openReturn.status()).thenReturn(returnStatus);
            when(openReturn.items()).thenReturn(List.of(returnItem));
            when(returnItem.orderItemId()).thenReturn(orderItemId);
            when(returnItem.quantity()).thenReturn(2);
            when(returnItem.inspectionResult()).thenReturn(returnStatus == OrderReturnStatus.INSPECTION_FAILED
                    ? OrderReturnInspectionResult.FAILED : null);

            OrderRepository orders = mock(OrderRepository.class);
            OrderItemRepository items = mock(OrderItemRepository.class);
            OrderFulfillmentRepository fulfillments = mock(OrderFulfillmentRepository.class);
            OrderRefundRepository refunds = mock(OrderRefundRepository.class);
            OrderReturnRepository returns = mock(OrderReturnRepository.class);
            PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
            when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
            when(orders.findWithLockByOrderId(orderId)).thenReturn(Optional.of(order));
            OrderFulfillment fulfillment = mock(OrderFulfillment.class);
            when(fulfillment.status()).thenReturn(FulfillmentStatus.UNFULFILLED);
            when(fulfillments.findById(orderId)).thenReturn(Optional.of(fulfillment));
            when(items.findByOrderOrderIdOrderBySkuIdAsc(orderId)).thenReturn(List.of(item));
            when(refunds.refundedQuantitiesByOrder(orderId)).thenReturn(Map.of());
            when(refunds.findByIdempotencyKey(eq(orderId), any())).thenReturn(Optional.empty());
            when(returns.findAllByOrderId(orderId)).thenReturn(List.of(openReturn));

        OrderRefundServiceImpl service = new OrderRefundServiceImpl(transactions, orders, items, fulfillments,
                refunds, returns, mock(InventoryService.class), mock(SettlementService.class),
                mock(PaymentService.class), Clock.systemUTC(), Optional.empty(), seller -> false);
            OrderException exception = assertThrows(OrderException.class, () -> service.refund(
                    new OrderRequest.Refund(sellerId, orderId, "direct-refund-" + returnStatus,
                            List.of(new OrderRequest.Refund.Item(orderItemId, 2)))));

            assertEquals(OrderException.Code.CONFLICT, exception.code());
        }
    }

    private record RecordedRefund(long amountWon, OrderRefundStatus status, String paymentKey) {
        RecordedRefund(long amountWon, OrderRefundStatus status) {
            this(amountWon, status, null);
        }

        RecordedRefund withoutPaymentKey() {
            return new RecordedRefund(amountWon, status);
        }
    }

    /** 단가 1,000원 3개, 쿠폰 배분 43원인 항목(줄 합계 2,957원)에 대해 직접 환불을 요청하고 저장될 금액과 상태를 돌려준다. */
    private RecordedRefund recordRefund(int alreadyRefunded, int refundQuantity) {
        return recordRefund(alreadyRefunded, refundQuantity, "key", null).withoutPaymentKey();
    }

    private RecordedRefund recordRefund(int alreadyRefunded, int refundQuantity, String key, UUID checkoutId) {
        UUID sellerId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID itemId = UUID.randomUUID();
        UUID refundId = UUID.randomUUID();
        PurchaseOrder order = mock(PurchaseOrder.class);
        when(order.orderId()).thenReturn(orderId);
        when(order.sellerId()).thenReturn(sellerId);
        when(order.state()).thenReturn(OrderState.PAID);
        when(order.checkoutId()).thenReturn(checkoutId);
        OrderItem item = new OrderItem(order, UUID.randomUUID(), sellerId, "SKU-1", "Product", 3, 1_000, 43);
        ReflectionTestUtils.setField(item, "orderItemId", itemId);
        OrderRepository orders = mock(OrderRepository.class);
        when(orders.findWithLockByOrderId(orderId)).thenReturn(Optional.of(order));
        OrderItemRepository items = mock(OrderItemRepository.class);
        when(items.findByOrderOrderIdOrderBySkuIdAsc(orderId)).thenReturn(List.of(item));
        OrderFulfillmentRepository fulfillments = mock(OrderFulfillmentRepository.class);
        OrderFulfillment fulfillment = mock(OrderFulfillment.class);
        when(fulfillment.status()).thenReturn(FulfillmentStatus.UNFULFILLED);
        when(fulfillments.findById(orderId)).thenReturn(Optional.of(fulfillment));
        OrderRefundRepository refunds = mock(OrderRefundRepository.class);
        when(refunds.refundedQuantitiesByOrder(orderId)).thenReturn(alreadyRefunded == 0 ? Map.of()
                : Map.of(itemId, alreadyRefunded));
        when(refunds.insertRequest(any(), any(), any(), any(), anyLong(), any(), any())).thenReturn(refundId);
        when(refunds.paymentStatus(refundId)).thenReturn(OrderRefundPaymentStatus.NOT_APPLICABLE);
        when(refunds.findByRefundId(refundId)).thenReturn(Optional.of(new RefundRecord(refundId, orderId, sellerId,
                key, 0, OrderRefundStatus.PARTIALLY_RECORDED, Instant.parse("2026-01-01T00:00:00Z"), List.of())));
        PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        OrderRefundServiceImpl service = new OrderRefundServiceImpl(transactions, orders, items, fulfillments, refunds,
                mock(OrderReturnRepository.class), mock(InventoryService.class), mock(SettlementService.class),
                mock(PaymentService.class), Clock.systemUTC(), Optional.empty(), seller -> false);

        service.refund(new OrderRequest.Refund(sellerId, orderId, key,
                List.of(new OrderRequest.Refund.Item(itemId, refundQuantity))));

        ArgumentCaptor<Long> amount = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<OrderRefundStatus> status = ArgumentCaptor.forClass(OrderRefundStatus.class);
        ArgumentCaptor<String> paymentKey = ArgumentCaptor.forClass(String.class);
        verify(refunds).insertRequest(eq(orderId), eq(sellerId), eq(key), paymentKey.capture(), amount.capture(),
                status.capture(), any());
        return new RecordedRefund(amount.getValue(), status.getValue(), paymentKey.getValue());
    }

    /**
     * 저장되는 환불 금액은 쿠폰 배분 스냅샷에서 나온 비례 금액이고(985/986/986), 누적 환불 수량이 주문 수량과
     * 정확히 같아질 때만 FULLY_RECORDED다. 남은 수량 전부는 받고 한 개 더는 CONFLICT이며 그때는 아무것도 저장하지 않는다.
     */
    @Test
    void recordsProportionalRefundAmountsAndFullyRecordedOnlyWhenEveryUnitIsRefunded() {
        assertEquals(new RecordedRefund(985, OrderRefundStatus.PARTIALLY_RECORDED), recordRefund(0, 1));
        assertEquals(new RecordedRefund(1_972, OrderRefundStatus.FULLY_RECORDED), recordRefund(1, 2));
        assertEquals(new RecordedRefund(986, OrderRefundStatus.FULLY_RECORDED), recordRefund(2, 1));
        assertEquals(new RecordedRefund(2_957, OrderRefundStatus.FULLY_RECORDED), recordRefund(0, 3));
        assertEquals(OrderException.Code.CONFLICT, assertThrows(OrderException.class, () -> recordRefund(1, 3)).code());
        assertEquals(OrderException.Code.CONFLICT, assertThrows(OrderException.class, () -> recordRefund(3, 1)).code());
    }

    /** 0 이하 수량 환불 요청과 129자 이상 멱등 키는 400(INVALID_REQUEST)이다. 128자 키는 받는다. */
    @Test
    void refundRequestsWithNonPositiveQuantityOrOverlongKeyAreRejectedUpFront() {
        assertEquals(OrderException.Code.INVALID_REQUEST,
                assertThrows(OrderException.class, () -> recordRefund(0, 0, "key", null)).code());
        assertEquals(OrderException.Code.INVALID_REQUEST,
                assertThrows(OrderException.class, () -> recordRefund(0, -1, "key", null)).code());
        assertEquals(OrderException.Code.INVALID_REQUEST,
                assertThrows(OrderException.class, () -> recordRefund(0, 1, "k".repeat(129), null)).code());
        assertEquals(985, recordRefund(0, 1, "k".repeat(128), null).amountWon());
    }

    /**
     * checkout 주문은 결제 계층에 넘기는 환불 키를 주문 id로 범위를 좁히고, 128자를 넘으면 SHA-256으로 줄인다.
     * 정확히 128자는 그대로 둔다(다른 판매자의 같은 키와 섞이지 않으면서 결제 계층 한도를 지킨다).
     */
    @Test
    void checkoutOrdersScopeThePaymentKeyByOrderAndHashOnlyWhenItWouldExceedTheLimit() {
        UUID checkoutId = UUID.randomUUID();
        // 접두사 "order:" + 36자 id + ":" = 43자. 키 85자면 128자, 86자면 129자.
        String fitting = recordRefund(0, 1, "k".repeat(85), checkoutId).paymentKey();
        String hashed = recordRefund(0, 1, "k".repeat(86), checkoutId).paymentKey();

        assertEquals(128, fitting.length());
        assertThat(fitting).startsWith("order:").endsWith(":" + "k".repeat(85));
        assertThat(hashed).contains(":sha256:").hasSizeLessThanOrEqualTo(128);
        assertEquals("k".repeat(5), recordRefund(0, 1, "k".repeat(5), null).paymentKey());
    }

    @Nested
    static class OrderRefundServiceImplLocationCancellationTest {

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
        private final RefundPaymentProcessService process = mock(RefundPaymentProcessService.class);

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
                    List.of(new Item(itemId, 3)))));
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
        void idempotentReplayWithDifferentLocationConflicts() {
            when(refunds.findByIdempotencyKey(orderId, "cancel-1")).thenReturn(Optional.of(new RefundRecord(refundId,
                    orderId, sellerId, "cancel-1", 1_000L, OrderRefundStatus.PARTIALLY_RECORDED, NOW,
                    List.of(new Item(itemId, 3)))));
            when(refunds.findLocationsByRefundId(refundId)).thenReturn(List.of(
                    new ItemLocation(itemId, 3, locationA)));

            assertThatThrownBy(() -> service.cancelAtLocations(cancellation(locationB, 3)))
                    .isInstanceOf(OrderException.class)
                    .hasMessageContaining("different refund facts");
        }

        @Test
        void replayWithSameLocationReturnsPriorWithoutNewInsert() {
            when(refunds.findByIdempotencyKey(orderId, "cancel-1")).thenReturn(Optional.of(new RefundRecord(refundId,
                    orderId, sellerId, "cancel-1", 1_000L, OrderRefundStatus.PARTIALLY_RECORDED, NOW,
                    List.of(new Item(itemId, 3)))));
            when(refunds.findLocationsByRefundId(refundId)).thenReturn(List.of(
                    new ItemLocation(itemId, 3, locationA)));

            var response = service.cancelAtLocations(cancellation(locationA, 3));

            assertThat(response.refundId()).isEqualTo(refundId);
        }

        @Test
        @SuppressWarnings("unchecked")
        void confirmedCancellationStagesExactLocationRestock() {
            RefundRecord record = new RefundRecord(refundId, orderId, sellerId, "cancel-1", 1_000L,
                    OrderRefundStatus.PARTIALLY_RECORDED, NOW, List.of(new Item(itemId, 3)));
            when(refunds.findLocationsByRefundId(refundId)).thenReturn(List.of(
                    new ItemLocation(itemId, 3, locationA)));
            when(refunds.completedRefundedQuantitiesByOrder(orderId)).thenReturn(Map.of(itemId, 3));
            when(refunds.findSummary(orderId)).thenReturn(Optional.empty());

            Object ledger = new OrderRefundServiceImpl.RefundLedger(orders, items, refunds, inventory, settlement,
                    returns, Clock.fixed(NOW, ZoneOffset.UTC), Optional.of(restock));
            ReflectionTestUtils.invokeMethod(ledger, "apply", record);

            ArgumentCaptor<Map<UUID, Map<String, Integer>>> locations = ArgumentCaptor.forClass(Map.class);
            verify(restock).stageAtLocations(eq(refundId), eq(orderId), eq(workflowId), eq(sellerId),
                    locations.capture());
            assertThat(locations.getValue()).containsEntry(locationA, Map.of("SKU-1", 3));
        }





        /**
         * location 할당(5개)은 이미 예약된 수량과 합쳐 소진된다: 이미 2개가 예약된 location에서 3개는 정확히 맞아 허용하고,
         * 4개는 초과다. 비어 있는 location에서는 할당 전부(5개)까지 허용한다. 0 이하 수량은 요청 단계에서 거절한다.
         */
        @Test
        void paypalRefundReconciliationDefersRestockDispatchInsideOuterTransaction() {
            UUID operationId = UUID.randomUUID();
            RefundRecord record = new RefundRecord(refundId, orderId, sellerId, "refund-1", 1_000L,
                    OrderRefundStatus.PARTIALLY_RECORDED, NOW, List.of(new Item(itemId, 3)));
            when(refunds.findByPaymentOperationId(operationId)).thenReturn(Optional.of(record));
            when(payments.findRefundOperation(operationId)).thenReturn(new PaymentRefundResponse(operationId,
                    UUID.randomUUID(), "capture-1", 1_000, "KRW", "paypal-refund-1",
                    PaymentRefundState.COMPLETED, NOW));
            when(refunds.updatePaymentStatus(refundId, OrderRefundPaymentStatus.COMPLETED)).thenReturn(true);
            when(refunds.paymentStatus(refundId)).thenReturn(OrderRefundPaymentStatus.COMPLETED);
            when(refunds.findByRefundId(refundId)).thenReturn(Optional.of(record));
            when(refunds.completedRefundedQuantitiesByOrder(orderId)).thenReturn(Map.of(itemId, 3));
            when(refunds.findSummary(orderId)).thenReturn(Optional.empty());

            service.setRefundPaymentProcessService(process);
            TransactionSynchronizationManager.setActualTransactionActive(true);
            try {
                service.reconcilePayPalRefund(operationId);
            } finally {
                TransactionSynchronizationManager.setActualTransactionActive(false);
            }

            // staged 재입고는 별도 worker가 commit 뒤 처리한다. 외부 transaction 안에서 원격 HTTP를 호출하지 않는다.
            verify(process).schedule(eq(refundId), eq(operationId), eq(OrderRefundPaymentStatus.COMPLETED), any());
            verify(restock, never()).dispatch(any());
        }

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
                    List.of(new Location(locationA, "location-key",
                            LocationReservationState.CLAIMED, UUID.randomUUID(), NOW, null, NOW,
                            List.of(new WorkflowItem(sellerId, "SKU-1", 5)))));
        }

    }

}
