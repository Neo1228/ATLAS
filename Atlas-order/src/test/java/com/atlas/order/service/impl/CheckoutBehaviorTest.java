package com.atlas.order.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;

import com.atlas.settlement.dto.request.SettlementPostingRequest;
import com.atlas.order.dto.response.OrderViewResponse;
import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.admission.dto.response.AdmissionResponse;
import com.atlas.order.service.CartService;
import com.atlas.admission.model.CheckoutSlotReleaseReason;
import com.atlas.admission.model.TicketStatus;
import com.atlas.admission.service.AdmissionService;
import com.atlas.catalog.exception.CatalogException;
import com.atlas.catalog.model.ProductSalesChannel;
import com.atlas.catalog.service.SellerSkuService;
import com.atlas.catalog.service.SellerCouponService;
import com.atlas.inventory.service.InventoryService;
import com.atlas.order.exception.OrderException;
import com.atlas.order.persistence.entity.BuyerCheckout;
import com.atlas.order.persistence.entity.OrderItem;
import com.atlas.order.persistence.entity.PurchaseOrder;
import com.atlas.order.model.BuyerCheckoutState;
import com.atlas.order.model.OrderState;
import com.atlas.order.repository.BuyerCheckoutRepository;
import com.atlas.order.repository.CheckoutFinalizerLeaseRepository;
import com.atlas.order.repository.BuyerLockRepository;
import com.atlas.order.repository.ExpirySweepLockRepository;
import com.atlas.order.repository.OrderItemRepository;
import com.atlas.order.repository.OrderRepository;
import com.atlas.order.service.OrderFulfillmentService;
import com.atlas.order.service.OrderService;
import com.atlas.order.service.OrderRefundService;
import com.atlas.payment.dto.response.PaymentResponse;
import com.atlas.payment.model.PaymentState;
import com.atlas.payment.service.PaymentService;
import com.atlas.order.dto.response.ReservationWorkflowResponse;
import com.atlas.order.service.LocationReservationService;
import com.atlas.order.model.LocationReservationState;
import com.atlas.order.model.LocationReservationWorkflowState;
import com.atlas.order.model.OrderRefundPaymentStatus;
import com.atlas.settlement.service.SettlementService;
import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Limit;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

class CheckoutBehaviorTest {
    private static final UUID SELLER = UUID.randomUUID();
    private static final UUID CAMPAIGN = UUID.randomUUID();
    private static final UUID TICKET = UUID.randomUUID();
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");


    @Test
    void claimCompensationClosesCheckoutAfterAllRefundsComplete() {
        UUID checkoutId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID workflowId = UUID.randomUUID();
        UUID locationId = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        BuyerCheckout checkout = new BuyerCheckout("buyer", "comp-done", BuyerCheckoutState.INVENTORY_CLAIM_PENDING,
                100, NOW, NOW);
        PurchaseOrder order = new PurchaseOrder(SELLER, "buyer", "comp-done", OrderState.INVENTORY_CLAIM_PENDING,
                NOW.plusSeconds(600), NOW, NOW);
        order.setCheckoutId(checkoutId);
        order.setReservationWorkflowId(workflowId);
        BuyerCheckoutRepository checkouts = mock(BuyerCheckoutRepository.class);
        OrderRepository orders = mock(OrderRepository.class);
        PaymentService payments = mock(PaymentService.class);
        CheckoutFinalizerLeaseRepository leases = mock(CheckoutFinalizerLeaseRepository.class);
        OrderRefundService orderRefunds = mock(OrderRefundService.class);
        PaymentResponse payment = mock(PaymentResponse.class);
        when(payment.state()).thenReturn(PaymentState.CAPTURED);
        when(payment.attemptId()).thenReturn(attemptId);
        when(checkouts.findWithLockByCheckoutId(checkoutId)).thenReturn(Optional.of(checkout));
        when(checkouts.findById(checkoutId)).thenReturn(Optional.of(checkout));
        when(orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId)).thenReturn(List.of(order));
        when(payments.findCheckout(checkoutId)).thenReturn(payment);
        when(leases.holds(checkoutId, owner)).thenReturn(true);
        when(orderRefunds.prepareClaimRejectedRefunds(checkoutId)).thenReturn(List.of(UUID.randomUUID()));
        when(orderRefunds.claimRejectedRefundStatuses(checkoutId)).thenReturn(List.of(OrderRefundPaymentStatus.COMPLETED));
        LocationReservationService coordinator = mock(LocationReservationService.class);
        when(coordinator.find(workflowId)).thenReturn(new ReservationWorkflowResponse.LocationReservation(
                workflowId, orderId, "workflow", LocationReservationWorkflowState.CANCELLED,
                List.of(new ReservationWorkflowResponse.LocationReservation.LocationResult(
                        locationId, LocationReservationState.RELEASED, UUID.randomUUID(), null, null, List.of())),
                NOW, NOW, false));
        when(coordinator.cancel(workflowId)).thenReturn(new ReservationWorkflowResponse.LocationReservation(
                workflowId, orderId, "workflow", LocationReservationWorkflowState.CANCELLED,
                List.of(new ReservationWorkflowResponse.LocationReservation.LocationResult(
                        locationId, LocationReservationState.RELEASED, UUID.randomUUID(), null, null, List.of())),
                NOW, NOW, false));
        CheckoutPaymentServiceImpl service = new CheckoutPaymentServiceImpl(transactionManager(),
                checkouts, orders, mock(OrderItemRepository.class), mock(InventoryService.class),
                mock(OrderFulfillmentService.class), payments, mock(SettlementService.class),
                mock(SellerCouponService.class), seller -> false, fixedClock(), 100, Duration.ofSeconds(2),
                sweepLock(), Optional.of(coordinator), leases, orderRefunds);

        service.compensateOwned(checkoutId, owner);

        assertEquals(BuyerCheckoutState.FAILED, checkout.state());
        assertEquals(OrderState.FAILED, order.state());
        verify(payments).markOwnerApplied(attemptId);
        verify(coordinator, never()).cancel(workflowId);
    }

    @Test
    void claimCompensationDoesNotCancelAWorkflowWhoseClaimSucceeded() {
        UUID checkoutId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID workflowId = UUID.randomUUID();
        UUID locationId = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        BuyerCheckout checkout = new BuyerCheckout("buyer", "comp-claimed", BuyerCheckoutState.INVENTORY_CLAIM_PENDING,
                100, NOW, NOW);
        PurchaseOrder order = new PurchaseOrder(SELLER, "buyer", "comp-claimed", OrderState.INVENTORY_CLAIM_PENDING,
                NOW.plusSeconds(600), NOW, NOW);
        order.setCheckoutId(checkoutId);
        order.setReservationWorkflowId(workflowId);
        BuyerCheckoutRepository checkouts = mock(BuyerCheckoutRepository.class);
        OrderRepository orders = mock(OrderRepository.class);
        PaymentService payments = mock(PaymentService.class);
        CheckoutFinalizerLeaseRepository leases = mock(CheckoutFinalizerLeaseRepository.class);
        OrderRefundService orderRefunds = mock(OrderRefundService.class);
        PaymentResponse payment = mock(PaymentResponse.class);
        when(payment.state()).thenReturn(PaymentState.CAPTURED);
        when(checkouts.findById(checkoutId)).thenReturn(Optional.of(checkout));
        when(orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId)).thenReturn(List.of(order));
        when(payments.findCheckout(checkoutId)).thenReturn(payment);
        when(leases.holds(checkoutId, owner)).thenReturn(true);
        LocationReservationService coordinator = mock(LocationReservationService.class);
        when(coordinator.find(workflowId)).thenReturn(new ReservationWorkflowResponse.LocationReservation(
                workflowId, orderId, "workflow", LocationReservationWorkflowState.CLAIMED,
                List.of(new ReservationWorkflowResponse.LocationReservation.LocationResult(
                        locationId, LocationReservationState.CLAIMED, UUID.randomUUID(), null, null, List.of())),
                NOW, NOW, false));
        CheckoutPaymentServiceImpl service = new CheckoutPaymentServiceImpl(transactionManager(),
                checkouts, orders, mock(OrderItemRepository.class), mock(InventoryService.class),
                mock(OrderFulfillmentService.class), payments, mock(SettlementService.class),
                mock(SellerCouponService.class), seller -> false, fixedClock(), 100, Duration.ofSeconds(2),
                sweepLock(), Optional.of(coordinator), leases, orderRefunds);

        service.compensateOwned(checkoutId, owner);

        verify(coordinator, never()).cancel(workflowId);
        verifyNoInteractions(orderRefunds);
    }

    @Test
    void claimCompensationWaitsUntilRemoteWorkflowIsTerminalAndReleased() {
        UUID checkoutId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID workflowId = UUID.randomUUID();
        UUID locationId = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        BuyerCheckout checkout = new BuyerCheckout("buyer", "comp-key", BuyerCheckoutState.INVENTORY_CLAIM_PENDING,
                100, NOW, NOW);
        PurchaseOrder order = new PurchaseOrder(SELLER, "buyer", "comp-key", OrderState.INVENTORY_CLAIM_PENDING,
                NOW.plusSeconds(600), NOW, NOW);
        order.setCheckoutId(checkoutId);
        order.setReservationWorkflowId(workflowId);
        BuyerCheckoutRepository checkouts = mock(BuyerCheckoutRepository.class);
        OrderRepository orders = mock(OrderRepository.class);
        PaymentService payments = mock(PaymentService.class);
        CheckoutFinalizerLeaseRepository leases = mock(CheckoutFinalizerLeaseRepository.class);
        OrderRefundService orderRefunds = mock(OrderRefundService.class);
        PaymentResponse payment = mock(PaymentResponse.class);
        when(payment.checkoutId()).thenReturn(checkoutId);
        when(payment.state()).thenReturn(PaymentState.CAPTURED);
        when(checkouts.findWithLockByCheckoutId(checkoutId)).thenReturn(Optional.of(checkout));
        when(checkouts.findById(checkoutId)).thenReturn(Optional.of(checkout));
        when(orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId)).thenReturn(List.of(order));
        when(payments.findCheckout(checkoutId)).thenReturn(payment);
        LocationReservationService coordinator = mock(LocationReservationService.class);
        when(coordinator.find(workflowId)).thenReturn(new ReservationWorkflowResponse.LocationReservation(
                workflowId, orderId, "workflow", LocationReservationWorkflowState.RESERVED,
                List.of(new ReservationWorkflowResponse.LocationReservation.LocationResult(
                        locationId, LocationReservationState.RELEASED, UUID.randomUUID(), null, null, List.of())),
                NOW, NOW, false));
        when(coordinator.cancel(workflowId)).thenReturn(new ReservationWorkflowResponse.LocationReservation(
                workflowId, orderId, "workflow", LocationReservationWorkflowState.RESERVED,
                List.of(new ReservationWorkflowResponse.LocationReservation.LocationResult(
                        locationId, LocationReservationState.RELEASED, UUID.randomUUID(), null, null, List.of())),
                NOW, NOW, false));
        when(leases.holds(checkoutId, owner)).thenReturn(true);
        CheckoutPaymentServiceImpl service = new CheckoutPaymentServiceImpl(transactionManager(),
                checkouts, orders, mock(OrderItemRepository.class), mock(InventoryService.class),
                mock(OrderFulfillmentService.class), payments, mock(SettlementService.class),
                mock(SellerCouponService.class), seller -> false, fixedClock(), 100, Duration.ofSeconds(2),
                sweepLock(), Optional.of(coordinator), leases, orderRefunds);

        service.compensateOwned(checkoutId, owner);

        verify(coordinator, never()).cancel(workflowId);
        verifyNoInteractions(orderRefunds);
        assertEquals(OrderState.INVENTORY_CLAIM_PENDING, order.state());
    }

    @Test
    void staleFinalizerLeaseOwnerDoesNotApplyPaymentResult() {
        UUID checkoutId = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        BuyerCheckout checkout = new BuyerCheckout("buyer", "fenced-key", BuyerCheckoutState.PAYMENT_PENDING,
                100, NOW, NOW);
        PurchaseOrder order = new PurchaseOrder(SELLER, "buyer", "fenced-key", OrderState.PAYMENT_PENDING,
                NOW.plusSeconds(600), NOW, NOW);
        order.setCheckoutId(checkoutId);
        BuyerCheckoutRepository checkouts = mock(BuyerCheckoutRepository.class);
        OrderRepository orders = mock(OrderRepository.class);
        PaymentService payments = mock(PaymentService.class);
        CheckoutFinalizerLeaseRepository leases = mock(CheckoutFinalizerLeaseRepository.class);
        PaymentResponse payment = mock(PaymentResponse.class);
        when(payment.checkoutId()).thenReturn(checkoutId);
        when(payment.state()).thenReturn(PaymentState.CAPTURED);
        when(payment.attemptId()).thenReturn(UUID.randomUUID());
        when(checkouts.findById(checkoutId)).thenReturn(Optional.of(checkout));
        when(checkouts.findWithLockByCheckoutId(checkoutId)).thenReturn(Optional.of(checkout));
        when(orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId)).thenReturn(List.of(order));
        when(payments.findCheckout(checkoutId)).thenReturn(payment);
        when(payments.reconcileCheckout(checkoutId, "reconcile")).thenReturn(payment);
        when(leases.holds(checkoutId, owner)).thenReturn(false);
        CheckoutPaymentServiceImpl service = new CheckoutPaymentServiceImpl(transactionManager(),
                checkouts, orders, mock(OrderItemRepository.class), mock(InventoryService.class),
                mock(OrderFulfillmentService.class), payments, mock(SettlementService.class),
                mock(SellerCouponService.class), seller -> false, fixedClock(), 100, Duration.ofSeconds(2),
                sweepLock(), Optional.empty(), leases, mock(OrderRefundService.class));

        service.reconcileOwned(checkoutId, "reconcile", owner);

        assertEquals(BuyerCheckoutState.PAYMENT_PENDING, checkout.state());
        assertEquals(OrderState.PAYMENT_PENDING, order.state());
    }

    @Test
    void checkoutCreationRejectsKeysThatReconcileAndCancelWouldRefuse() {
        // 생성은 256자, reconcile·cancel 은 221자를 받던 비대칭. 222자 키로 checkout 이
        // 만들어지면, 이후 결제 상태 확인과 취소가 키 길이 때문에 막혀 복구 경로가 없다.
        CartCheckoutServiceImpl service = new CartCheckoutServiceImpl(
                mock(CartService.class), mock(SellerSkuService.class), mock(SellerCouponService.class),
                mock(InventoryService.class), mock(BuyerCheckoutRepository.class), mock(OrderRepository.class),
                mock(OrderItemRepository.class), mock(OrderService.class), transactionManager(),
                fixedClock(), Duration.ofMinutes(10), false, false, 1, 50, Duration.ofMinutes(30), Duration.ofMinutes(5),
                Duration.ofMinutes(15), Duration.ofHours(2),
                Optional.empty(), Optional.empty(), Optional.empty(), mock(AdmissionService.class));
        String keyAcceptedByCreateButNotByReconcile = "k".repeat(222);

        OrderException exception = assertThrows(OrderException.class,
                () -> service.checkout("buyer-split-limit", keyAcceptedByCreateButNotByReconcile));

        assertEquals(OrderException.Code.INVALID_REQUEST, exception.code());
    }

    @Test
    void checkoutCreationAcceptsTheSharedMaximumKey() {
        // 221자는 path 전 구간(생성·reconcile·cancel)이 함께 받는 경계값이다.
        assertFalse(CartCheckoutServiceImpl.IdempotencyKeys.isTooLong("k".repeat(CartCheckoutServiceImpl.IdempotencyKeys.MAX_LENGTH)));
        assertTrue(CartCheckoutServiceImpl.IdempotencyKeys.isTooLong("k".repeat(CartCheckoutServiceImpl.IdempotencyKeys.MAX_LENGTH + 1)));
    }








    @Test
    void expirySweepIsBoundedByTheConfiguredBatchSize() {
        OrderRepository orders = mock(OrderRepository.class);
        OrderItemRepository items = mock(OrderItemRepository.class);
        InventoryService inventory = mock(InventoryService.class);
        when(orders.findReservedOrdersExpiredBy(any(Instant.class), any())).thenReturn(List.of());

        OrderServiceImpl service = new OrderServiceImpl(transactionManager(), orders, items,
                mock(BuyerLockRepository.class), mock(OrderFulfillmentService.class),
                mock(AdmissionService.class), inventory, mock(PaymentService.class),
                mock(SellerSkuService.class), mock(SettlementService.class), fixedClock(),
                Duration.ofMinutes(10), 25, Duration.ofSeconds(2),
                sweepLock());

        assertEquals(0, service.expireDueOrders());

        ArgumentCaptor<Limit> limit = ArgumentCaptor.forClass(Limit.class);
        verify(orders).findReservedOrdersExpiredBy(any(Instant.class), limit.capture());
        assertEquals(25, limit.getValue().max());
    }






    private static void setOrderId(PurchaseOrder order, UUID id) {
        try {
            var field = PurchaseOrder.class.getDeclaredField("orderId");
            field.setAccessible(true);
            field.set(order, id);
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    private static void setCheckoutId(BuyerCheckout checkout, UUID id) {
        try {
            var field = BuyerCheckout.class.getDeclaredField("checkoutId");
            field.setAccessible(true);
            field.set(checkout, id);
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }


    private static Clock fixedClock() {
        return Clock.fixed(NOW, ZoneOffset.UTC);
    }

    private static PlatformTransactionManager transactionManager() {
        return new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) { }

            @Override
            public void rollback(TransactionStatus status) { }
        };
    }

    /**
     * 만료 sweep 테스트는 실제로 후보 조회까지 진행해야 하므로 락을 항상 허용합니다.
     * 락으로 인한 skip 동작 자체는 ExpirySweepLockRepositoryTest가 검증합니다.
     */
    private static ExpirySweepLockRepository sweepLock() {
        ExpirySweepLockRepository lock = mock(ExpirySweepLockRepository.class);
        when(lock.runExclusive(anyString(), any())).thenAnswer(invocation ->
                Optional.ofNullable(invocation.<Supplier<?>>getArgument(1).get()));
        return lock;
    }

}
