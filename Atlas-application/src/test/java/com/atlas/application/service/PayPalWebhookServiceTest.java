package com.atlas.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.order.dto.response.OrderViewResponse;
import com.atlas.admission.service.AdmissionService;
import com.atlas.catalog.service.SellerSkuService;
import com.atlas.inventory.service.InventoryService;
import com.atlas.order.persistence.entity.PurchaseOrder;
import com.atlas.order.model.OrderSource;
import com.atlas.order.model.OrderState;
import com.atlas.order.repository.BuyerLockRepository;
import com.atlas.order.repository.ExpirySweepLockRepository;
import com.atlas.order.repository.OrderItemRepository;
import com.atlas.order.repository.OrderRepository;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.order.service.OrderFulfillmentService;
import com.atlas.order.service.OrderRefundService;
import com.atlas.order.service.OrderService;
import com.atlas.order.service.impl.OrderServiceImpl;
import com.atlas.payment.dto.request.PaymentWebhookSignatureRequest;
import com.atlas.payment.dto.response.PaymentResponse;
import com.atlas.payment.dto.response.PaymentWebhookEventResponse;
import com.atlas.payment.dto.response.PaymentWebhookResponse;
import com.atlas.payment.model.PaymentState;
import com.atlas.payment.service.PayPalWebhookRetryService;
import com.atlas.payment.service.PaymentService;
import com.atlas.settlement.service.SettlementService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import com.atlas.payment.dto.response.WebhookRetryResponse;
import com.atlas.payment.exception.PaymentException;
import com.atlas.payment.model.WebhookRetryFailure;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import org.junit.jupiter.api.Nested;
import org.springframework.dao.DataAccessResourceFailureException;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;

class PayPalWebhookServiceTest {
    @Test
    void captureWebhookTransactionRunsInsideOwnerLockAndReconciliationRunsAfterRelease() {
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        PaymentService payments = mock(PaymentService.class);
        OrderService orders = mock(OrderService.class);
        PaymentWebhookEventResponse event = captureEvent("event-1", "order-1", "capture-1");
        UUID orderId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        AtomicBoolean ownerLockHeld = new AtomicBoolean();
        when(payments.verifyPayPalWebhook(any(), eq("{}"))).thenReturn(event);
        doAnswer(invocation -> {
            ownerLockHeld.set(true);
            try {
                return invocation.<Supplier<?>>getArgument(1).get();
            } finally {
                ownerLockHeld.set(false);
            }
        }).when(payments).withPayPalWebhookOwnerLock(eq(event), any());
        when(transactionManager.getTransaction(any(TransactionDefinition.class))).thenAnswer(invocation -> {
            assertThat(ownerLockHeld).isTrue();
            return new SimpleTransactionStatus();
        });
        when(payments.processVerifiedPayPalWebhook(event)).thenAnswer(invocation -> {
            assertThat(ownerLockHeld).isTrue();
            return new PaymentWebhookResponse(false, true, null, null, attemptId, true);
        });
        when(payments.findByAttemptId(attemptId)).thenAnswer(invocation -> {
            assertThat(ownerLockHeld).isFalse();
            return new PaymentResponse(orderId, null, attemptId, PaymentState.CAPTURED, false);
        });
        doAnswer(invocation -> {
            assertThat(ownerLockHeld).isFalse();
            return null;
        }).when(orders).reconcilePayment(orderId, event.eventId());

        PayPalWebhookService webhookService = new PayPalWebhookService(transactionManager, payments, orders,
                mock(CheckoutPaymentService.class), mock(OrderRefundService.class),
                mock(PayPalWebhookRetryService.class));
        webhookService.handle(signature(), "{}");

        verify(payments).withPayPalWebhookOwnerLock(eq(event), any());
        verify(orders).reconcilePayment(orderId, event.eventId());
    }

    @Test
    void refundWebhookReconciliationRunsAfterPaymentTransactionCommitAndOwnerLockRelease() {
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        PaymentService payments = mock(PaymentService.class);
        OrderRefundService refunds = mock(OrderRefundService.class);
        PaymentWebhookEventResponse event = new PaymentWebhookEventResponse("event-refund", "PAYMENT.CAPTURE.REFUNDED",
                "refund-1", "COMPLETED", null, "capture-1", null, null);
        UUID refundOperationId = UUID.randomUUID();
        AtomicBoolean ownerLockHeld = new AtomicBoolean();
        AtomicBoolean transactionActive = new AtomicBoolean();
        when(payments.verifyPayPalWebhook(any(), eq("{}"))).thenReturn(event);
        doAnswer(invocation -> {
            ownerLockHeld.set(true);
            try {
                return invocation.<Supplier<?>>getArgument(1).get();
            } finally {
                ownerLockHeld.set(false);
            }
        }).when(payments).withPayPalWebhookOwnerLock(eq(event), any());
        when(transactionManager.getTransaction(any(TransactionDefinition.class))).thenAnswer(invocation -> {
            assertThat(ownerLockHeld).isTrue();
            transactionActive.set(true);
            return new SimpleTransactionStatus();
        });
        doAnswer(invocation -> {
            transactionActive.set(false);
            return null;
        }).when(transactionManager).commit(any());
        when(payments.processVerifiedPayPalWebhook(event)).thenAnswer(invocation -> {
            assertThat(ownerLockHeld).isTrue();
            assertThat(transactionActive).isTrue();
            return new PaymentWebhookResponse(false, true, refundOperationId, null, null, false);
        });
        doAnswer(invocation -> {
            assertThat(ownerLockHeld).isFalse();
            assertThat(transactionActive).isFalse();
            return null;
        }).when(refunds).reconcilePayPalRefundResult(refundOperationId);

        PayPalWebhookService webhookService = new PayPalWebhookService(transactionManager, payments, mock(OrderService.class),
                mock(CheckoutPaymentService.class), refunds, mock(PayPalWebhookRetryService.class));
        webhookService.handle(signature(), "{}");

        verify(refunds).reconcilePayPalRefundResult(refundOperationId);
        verify(transactionManager).commit(any());
    }

    @Test
    void providerAdjustmentWebhookApplicationRunsAfterPaymentTransactionAndOwnerLockRelease() {
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        PaymentService payments = mock(PaymentService.class);
        OrderRefundService refunds = mock(OrderRefundService.class);
        PaymentWebhookEventResponse event = new PaymentWebhookEventResponse("event-adjustment",
                "PAYMENT.CAPTURE.REVERSED", "reversal-1", "COMPLETED", null, "capture-1", null, null);
        UUID adjustmentId = UUID.randomUUID();
        AtomicBoolean ownerLockHeld = new AtomicBoolean();
        AtomicBoolean transactionActive = new AtomicBoolean();
        when(payments.verifyPayPalWebhook(any(), eq("{}"))).thenReturn(event);
        doAnswer(invocation -> {
            ownerLockHeld.set(true);
            try {
                return invocation.<Supplier<?>>getArgument(1).get();
            } finally {
                ownerLockHeld.set(false);
            }
        }).when(payments).withPayPalWebhookOwnerLock(eq(event), any());
        when(transactionManager.getTransaction(any(TransactionDefinition.class))).thenAnswer(invocation -> {
            transactionActive.set(true);
            return new SimpleTransactionStatus();
        });
        doAnswer(invocation -> {
            transactionActive.set(false);
            return null;
        }).when(transactionManager).commit(any());
        when(payments.processVerifiedPayPalWebhook(event)).thenAnswer(invocation -> {
            assertThat(transactionActive).isTrue();
            return PaymentWebhookResponse.providerAdjustment(adjustmentId);
        });
        doAnswer(invocation -> {
            assertThat(ownerLockHeld).isFalse();
            assertThat(transactionActive).isFalse();
            return null;
        }).when(refunds).applyProviderAdjustment(adjustmentId);

        PayPalWebhookService webhookService = new PayPalWebhookService(transactionManager, payments, mock(OrderService.class),
                mock(CheckoutPaymentService.class), refunds, mock(PayPalWebhookRetryService.class));
        webhookService.handle(signature(), "{}");

        verify(refunds).applyProviderAdjustment(adjustmentId);
        verify(transactionManager).commit(any());
    }

    @Test
    void checkoutCaptureRedeliveryRetriesReconciliationAfterFailure() {
        UUID checkoutId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        PaymentWebhookEventResponse event = captureEvent("event-checkout-retry", "provider-order", "capture-checkout-retry");
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenAnswer(invocation -> new SimpleTransactionStatus());

        PaymentService payments = mock(PaymentService.class);
        CheckoutPaymentService checkoutPayments = mock(CheckoutPaymentService.class);
        AtomicBoolean paymentOwnerLockHeld = new AtomicBoolean();
        when(payments.verifyPayPalWebhook(any(), eq("{}"))).thenReturn(event);
        doAnswer(invocation -> {
            paymentOwnerLockHeld.set(true);
            try {
                return invocation.<Supplier<?>>getArgument(1).get();
            } finally {
                paymentOwnerLockHeld.set(false);
            }
        }).when(payments).withPayPalWebhookOwnerLock(eq(event), any());
        when(payments.processVerifiedPayPalWebhook(event)).thenReturn(
                new PaymentWebhookResponse(false, true, null, null, attemptId, true),
                new PaymentWebhookResponse(true, true, null, null, attemptId, true));
        when(payments.findByAttemptId(attemptId)).thenReturn(
                new PaymentResponse(null, checkoutId, attemptId, PaymentState.CAPTURED, false));

        RuntimeException reconciliationFailure = new IllegalStateException("temporary checkout reconciliation failure");
        AtomicInteger reconciliationCalls = new AtomicInteger();
        doAnswer(invocation -> {
            assertThat(paymentOwnerLockHeld).isFalse();
            if (reconciliationCalls.getAndIncrement() == 0) throw reconciliationFailure;
            return null;
        }).when(checkoutPayments).reconcile(checkoutId, event.eventId());

        PayPalWebhookService webhookService = new PayPalWebhookService(transactionManager, payments,
                mock(OrderService.class), checkoutPayments, mock(OrderRefundService.class),
                mock(PayPalWebhookRetryService.class));

        assertThatThrownBy(() -> webhookService.handle(signature(), "{}")).isSameAs(reconciliationFailure);
        webhookService.handle(signature(), "{}");

        verify(payments, times(2)).processVerifiedPayPalWebhook(event);
        verify(payments, times(2)).findByAttemptId(attemptId);
        verify(checkoutPayments, times(2)).reconcile(checkoutId, event.eventId());
    }

    @Test
    void webhookAndRealOrderOwnerLockCompleteWithoutPaymentToOrderLockCycle() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        PaymentWebhookEventResponse event = captureEvent("event-lock-cycle", "provider-order", "capture-lock-cycle");
        PaymentResponse unknown = new PaymentResponse(orderId, null, attemptId, PaymentState.UNKNOWN, false);
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenAnswer(invocation -> new SimpleTransactionStatus());

        PaymentService payments = mock(PaymentService.class);
        ReentrantLock paymentOwnerLock = new ReentrantLock();
        CountDownLatch orderOwnerWaitingForPayment = new CountDownLatch(1);
        CountDownLatch releaseOrderPaymentRead = new CountDownLatch(1);
        CountDownLatch webhookReachedOrderReconciliation = new CountDownLatch(1);
        AtomicBoolean webhookEnteredOrderReconciliationWithPaymentLock = new AtomicBoolean();
        AtomicReference<Thread> webhookThread = new AtomicReference<>();
        AtomicInteger paymentFindCalls = new AtomicInteger();

        OrderRepository orderRepository = mock(OrderRepository.class);
        PurchaseOrder order = mock(PurchaseOrder.class);
        when(order.orderId()).thenReturn(orderId);
        when(order.source()).thenReturn(OrderSource.CART);
        when(order.checkoutId()).thenReturn(null);
        when(order.state()).thenReturn(OrderState.PAYMENT_SUBMITTED);
        when(order.checkoutExpiresAt()).thenReturn(Instant.now());
        when(order.paymentAttemptId()).thenReturn(attemptId);
        when(order.fulfillmentLocationId()).thenReturn(null);
        when(order.sellerCouponCode()).thenReturn(null);
        when(order.couponDiscountWon()).thenReturn(0L);
        OrderItemRepository orderItems = mock(OrderItemRepository.class);
        when(orderItems.findByOrderOrderIdOrderBySkuIdAsc(orderId)).thenReturn(List.of());
        InventoryService inventory = mock(InventoryService.class);
        when(inventory.findReservations(orderId)).thenReturn(List.of());
        when(orderRepository.findById(orderId)).thenAnswer(invocation -> {
            if (Thread.currentThread() == webhookThread.get()) {
                webhookEnteredOrderReconciliationWithPaymentLock.set(paymentOwnerLock.isHeldByCurrentThread());
                webhookReachedOrderReconciliation.countDown();
            }
            return Optional.of(order);
        });
        when(orderRepository.findWithLockByOrderId(orderId)).thenReturn(Optional.of(order));

        when(payments.verifyPayPalWebhook(any(), eq("{}"))).thenReturn(event);
        doAnswer(invocation -> {
            paymentOwnerLock.lock();
            try {
                return invocation.<Supplier<?>>getArgument(1).get();
            } finally {
                paymentOwnerLock.unlock();
            }
        }).when(payments).withPayPalWebhookOwnerLock(eq(event), any());
        when(payments.processVerifiedPayPalWebhook(event))
                .thenReturn(new PaymentWebhookResponse(false, true, null, null, attemptId, true));
        when(payments.findByAttemptId(attemptId)).thenReturn(
                new PaymentResponse(orderId, null, attemptId, PaymentState.CAPTURED, false));
        when(payments.find(orderId)).thenAnswer(invocation -> {
            if (paymentFindCalls.getAndIncrement() == 0) {
                orderOwnerWaitingForPayment.countDown();
                await(releaseOrderPaymentRead);
                return null;
            }
            return unknown;
        });
        when(payments.reconcile(eq(orderId), anyString())).thenAnswer(invocation -> {
            lockInterruptibly(paymentOwnerLock);
            try {
                return unknown;
            } finally {
                paymentOwnerLock.unlock();
            }
        });

        OrderService orders = new OrderServiceImpl(transactionManager, orderRepository,
                orderItems, mock(BuyerLockRepository.class),
                mock(OrderFulfillmentService.class), mock(AdmissionService.class), inventory,
                payments, mock(SellerSkuService.class), mock(SettlementService.class), Clock.systemUTC(),
                Duration.ofMinutes(10), 100, Duration.ofSeconds(2),
                mock(ExpirySweepLockRepository.class));
        PayPalWebhookService webhookService = new PayPalWebhookService(transactionManager, payments, orders,
                mock(CheckoutPaymentService.class), mock(OrderRefundService.class),
                mock(PayPalWebhookRetryService.class));
        ExecutorService executor = Executors.newFixedThreadPool(2, task -> {
            Thread thread = new Thread(task, "paypal-webhook-lock-regression");
            thread.setDaemon(true);
            return thread;
        });
        Future<OrderViewResponse.Order> synchronousReconciliation = null;
        Future<?> webhook = null;
        try {
            synchronousReconciliation = executor.submit(
                    () -> orders.reconcilePayment(orderId, "sync-order-reconcile"));
            assertThat(orderOwnerWaitingForPayment.await(5, TimeUnit.SECONDS)).isTrue();

            webhook = executor.submit(() -> {
                webhookThread.set(Thread.currentThread());
                webhookService.handle(signature(), "{}");
            });
            assertThat(webhookReachedOrderReconciliation.await(5, TimeUnit.SECONDS)).isTrue();
            releaseOrderPaymentRead.countDown();

            assertThat(synchronousReconciliation.get(5, TimeUnit.SECONDS)).isNotNull();
            webhook.get(5, TimeUnit.SECONDS);
            assertThat(webhookEnteredOrderReconciliationWithPaymentLock).isFalse();
        } finally {
            releaseOrderPaymentRead.countDown();
            if (synchronousReconciliation != null) synchronousReconciliation.cancel(true);
            if (webhook != null) webhook.cancel(true);
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private static PaymentWebhookEventResponse captureEvent(String eventId, String providerOrderId, String captureId) {
        return new PaymentWebhookEventResponse(eventId, "PAYMENT.CAPTURE.COMPLETED", captureId,
                "COMPLETED", providerOrderId, null, null, null);
    }

    private static PaymentWebhookSignatureRequest signature() {
        return new PaymentWebhookSignatureRequest(null, null, null, null, null);
    }

    private static void lockInterruptibly(ReentrantLock lock) {
        try {
            lock.lockInterruptibly();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while acquiring payment owner lock", exception);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out while waiting to release order payment read");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    @Nested
    static class PayPalWebhookRetryPersistenceTest {

        private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        private final PaymentService payments = mock(PaymentService.class);
        private final PayPalWebhookRetryService retries = mock(PayPalWebhookRetryService.class);
        private final PaymentWebhookEventResponse event = new PaymentWebhookEventResponse(
                "event-retry", "PAYMENT.CAPTURE.COMPLETED", "capture-1", "COMPLETED",
                "provider-order-1", null, null, "USD");

        private PayPalWebhookService service() {
            when(transactions.getTransaction(any(TransactionDefinition.class))).thenReturn(new SimpleTransactionStatus());
            when(payments.verifyPayPalWebhook(any(), eq("body"))).thenReturn(event);
            when(payments.withPayPalWebhookOwnerLock(eq(event), any())).thenAnswer(invocation ->
                    invocation.<Supplier<PaymentWebhookResponse>>getArgument(1).get());
            when(payments.processVerifiedPayPalWebhook(event))
                    .thenReturn(new PaymentWebhookResponse(false, false, null, null, null, false, true));
            return new PayPalWebhookService(transactions, payments, mock(OrderService.class),
                    mock(CheckoutPaymentService.class), mock(OrderRefundService.class), retries);
        }

        @Test
        void persistsRetryableVerifiedEventBeforeReturningSuccess() {
            service().handle(signature(), "body");
            verify(retries).enqueue(event);
        }

        @Test
        void badSignatureIsNeverPersistedForRetry() {
            PayPalWebhookService webhook = service();
            when(payments.verifyPayPalWebhook(any(), eq("body")))
                    .thenThrow(new PaymentException(PaymentException.Code.INVALID_REQUEST, "bad signature"));

            assertThatThrownBy(() -> webhook.handle(signature(), "body"))
                    .isInstanceOf(PaymentException.class);
            verify(retries, never()).enqueue(any());
        }

        @Test
        void persistenceFailurePropagatesSoWebhookIsNotAcknowledged() {
            doThrow(new IllegalStateException("database unavailable"))
                    .when(retries).enqueue(event);
            assertThatThrownBy(() -> service().handle(signature(), "body"))
                    .isInstanceOf(IllegalStateException.class);
        }

        private static PaymentWebhookSignatureRequest signature() {
            return new PaymentWebhookSignatureRequest("alg", "cert", "transmission", "signature", "time");
        }


    }

    @Nested
    static class PayPalWebhookRetrySchedulerMetricsTest {

        private static final String RUNS_METRIC = "atlas.paypal.webhook.retry.runs";
        private static final String CLAIMED_METRIC = "atlas.paypal.webhook.retry.claimed";
        private static final String REAPED_METRIC = "atlas.paypal.webhook.retry.reaped";
        private static final String OUTCOMES_METRIC = "atlas.paypal.webhook.retry.outcomes";
        private static final String DURATION_METRIC = "atlas.paypal.webhook.retry.duration";
        private static final String ATTEMPT_DURATION_METRIC = "atlas.paypal.webhook.retry.attempt.duration";
        private static final String OLDEST_PENDING_AGE_METRIC = "atlas.paypal.webhook.retry.oldest_pending_age";

        private final PayPalWebhookRetryService retries = mock(PayPalWebhookRetryService.class);
        private final PayPalWebhookService webhooks = mock(PayPalWebhookService.class);
        private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        private final PayPalWebhookRetryScheduler worker = new PayPalWebhookRetryScheduler(retries, webhooks, meters, Duration.ofSeconds(15));







        private double outcome(String outcome) {
            return meters.counter(OUTCOMES_METRIC, "outcome", outcome).count();
        }

        private static WebhookRetryResponse.ClaimedWebhookRetry claim(PaymentWebhookEventResponse event, String leaseOwner) {
            return new WebhookRetryResponse.ClaimedWebhookRetry(event, 1, leaseOwner);
        }

        private static PaymentWebhookEventResponse event(String id) {
            return new PaymentWebhookEventResponse(id, "PAYMENT.CAPTURE.COMPLETED", "resource-id", "COMPLETED",
                    "provider-order-id", null, BigDecimal.ONE, "USD");
        }

        private static PaymentWebhookResponse result(boolean duplicate, boolean accepted, boolean retryable) {
            return new PaymentWebhookResponse(duplicate, accepted, null, null, null, false, retryable);
        }


        @Test
        void defersRetryWhenClaimBudgetIsExhausted() {
            PaymentWebhookEventResponse first = event("budget-first");
            PaymentWebhookEventResponse second = event("budget-second");
            PayPalWebhookRetryScheduler budgeted = new PayPalWebhookRetryScheduler(
                    retries, webhooks, meters, Duration.ofSeconds(15), 2, 0.0);
            when(retries.pollDue(2)).thenReturn(new WebhookRetryResponse.RetryPoll(
                    List.of(claim(first, "lease-b1"), claim(second, "lease-b2")), 0));
            when(webhooks.processVerified(first)).thenReturn(result(false, false, true));
            when(webhooks.processVerified(second)).thenReturn(result(false, false, true));
            when(retries.defer(any(), any(Integer.class), any(), any())).thenReturn(true);
            when(retries.reschedule(first.eventId(), 1, "lease-b1",
                    WebhookRetryFailure.CORRELATION_MISS,
                    "Verified event is not correlated yet")).thenReturn(true);

            budgeted.retryDueEvents();

            verify(retries).reschedule(first.eventId(), 1, "lease-b1",
                    WebhookRetryFailure.CORRELATION_MISS, "Verified event is not correlated yet");
            verify(retries).defer(second.eventId(), 1, "lease-b2", "Retry budget exhausted");
            assertThat(outcome("deferred")).isEqualTo(1);
            assertThat(outcome("rescheduled")).isEqualTo(1);
        }

    }
}