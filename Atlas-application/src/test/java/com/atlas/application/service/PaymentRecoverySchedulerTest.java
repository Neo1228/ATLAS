package com.atlas.application.service;
import static org.assertj.core.api.Assertions.assertThat;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.payment.dto.response.PaymentRecoveryResponse;
import com.atlas.order.dto.response.OrderViewResponse;
import com.atlas.order.model.OrderState;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.order.service.OrderRefundService;
import com.atlas.order.service.OrderService;
import com.atlas.payment.dto.response.PaymentRefundResponse;
import com.atlas.payment.dto.response.PaymentResponse;
import com.atlas.payment.model.PaymentRecoveryOperationType;
import com.atlas.payment.model.PaymentRecoveryWorkStage;
import com.atlas.payment.model.PaymentState;
import com.atlas.payment.model.PaymentRefundState;
import com.atlas.payment.service.PaymentRecoveryService;
import com.atlas.payment.service.PaymentService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;
import org.springframework.dao.DataAccessResourceFailureException;
import com.atlas.application.dto.response.PaymentHttpResponse.RecoveryStatus.NextAction;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.model.BuyerCheckoutState;
import com.atlas.order.service.CheckoutFinalizationService;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Nested;
import static org.junit.jupiter.api.Assertions.assertEquals;

class PaymentRecoverySchedulerTest {
    private final PaymentRecoveryService recovery = mock(PaymentRecoveryService.class);
    private final PaymentService payments = mock(PaymentService.class);
    private final OrderService orders = mock(OrderService.class);
    private final CheckoutPaymentService checkouts = mock(CheckoutPaymentService.class);
    private final OrderRefundService refunds = mock(OrderRefundService.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final PaymentRecoveryScheduler worker = new PaymentRecoveryScheduler(
            recovery, payments, orders, checkouts, refunds, meters, Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC), 10,
            Duration.ofSeconds(60), 8, 8, Duration.ofHours(24), Duration.ofSeconds(1), Duration.ofMinutes(15));

    @Test
    void unresolvedPaymentReconcilesThroughItsOwningOrderAndStableRecoveryKey() {
        UUID attemptId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        PaymentRecoveryResponse.Job job = job(PaymentRecoveryOperationType.PAYMENT_ATTEMPT, attemptId);
        PaymentResponse unknown = new PaymentResponse(
                orderId, null, attemptId, PaymentState.UNKNOWN, false, null, null, null);
        PaymentResponse captured = new PaymentResponse(
                orderId, null, attemptId, PaymentState.CAPTURED, false, null, "capture-1", null);
        when(recovery.claimNextDue(eq(1), any(UUID.class), eq(Duration.ofSeconds(60)), eq(8),
                eq(Duration.ofHours(24)))).thenReturn(List.of(job)).thenReturn(List.of());
        when(payments.findByAttemptId(attemptId)).thenReturn(unknown, captured);
        when(recovery.complete(job)).thenReturn(true);

        worker.poll();

        verify(orders).reconcilePayment(orderId, "payment-recovery-" + attemptId);
        verify(recovery).complete(job);
    }


    @Test
    void postingProviderAdjustmentIsAppliedDuringPoll() {
        UUID adjustmentId = UUID.randomUUID();
        when(payments.findPostingProviderAdjustmentIds(10)).thenReturn(List.of(adjustmentId));
        when(recovery.claimNextDue(eq(1), any(UUID.class), eq(Duration.ofSeconds(60)), eq(8),
                eq(Duration.ofHours(24)))).thenReturn(List.of());

        worker.poll();

        verify(refunds).applyProviderAdjustment(adjustmentId);
    }

    private long claimCount(String outcome) {
        return meters.get("atlas.queue.claim.duration").tag("queue", "payment_recovery_job")
                .tag("outcome", outcome).timer().count();
    }


    @Test
    void maintenanceFailureDoesNotSkipDueJobClaim() {
        UUID attemptId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        PaymentRecoveryResponse.Job job = job(PaymentRecoveryOperationType.PAYMENT_ATTEMPT, attemptId);
        PaymentResponse unknown = new PaymentResponse(
                orderId, null, attemptId, PaymentState.UNKNOWN, false, null, null, null);
        PaymentResponse captured = new PaymentResponse(
                orderId, null, attemptId, PaymentState.CAPTURED, false, null, "capture-1", null);
        doThrow(new DataAccessResourceFailureException("database unavailable"))
                .when(recovery).expireExhausted(8, 8, Duration.ofHours(24));
        doThrow(new DataAccessResourceFailureException("database unavailable"))
                .when(recovery).resumeExpiredApprovalWaits(10);
        when(recovery.claimNextDue(eq(1), any(UUID.class), eq(Duration.ofSeconds(60)), eq(8),
                eq(Duration.ofHours(24)))).thenReturn(List.of(job)).thenReturn(List.of());
        when(payments.findByAttemptId(attemptId)).thenReturn(unknown, captured);
        when(recovery.complete(job)).thenReturn(true);

        worker.poll();

        verify(recovery, times(2)).claimNextDue(eq(1), any(UUID.class),
                eq(Duration.ofSeconds(60)), eq(8), eq(Duration.ofHours(24)));
        verify(orders).reconcilePayment(orderId, "payment-recovery-" + attemptId);
        verify(recovery).complete(job);
    }

    @Test
    void checkoutPaymentReconcilesThroughParentCheckoutService() {
        UUID attemptId = UUID.randomUUID();
        UUID checkoutId = UUID.randomUUID();
        PaymentRecoveryResponse.Job job = job(PaymentRecoveryOperationType.PAYMENT_ATTEMPT, attemptId);
        PaymentResponse unknown = new PaymentResponse(
                null, checkoutId, attemptId, PaymentState.UNKNOWN, false, null, null, null);
        PaymentResponse captured = new PaymentResponse(
                null, checkoutId, attemptId, PaymentState.CAPTURED, false, null, "capture-1", null);
        when(recovery.claimNextDue(eq(1), any(UUID.class), eq(Duration.ofSeconds(60)), eq(8),
                eq(Duration.ofHours(24)))).thenReturn(List.of(job)).thenReturn(List.of());
        when(payments.findByAttemptId(attemptId)).thenReturn(unknown, captured);
        when(recovery.complete(job)).thenReturn(true);

        worker.poll();

        verify(checkouts).reconcile(checkoutId, "payment-recovery-" + attemptId);
        verify(recovery).complete(job);
    }
    @Test
    void authorizationWaitingForBuyerIsNotAutomaticallyRetried() {
        UUID attemptId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        OrderViewResponse.Order order = mock(OrderViewResponse.Order.class);
        when(order.state()).thenReturn(OrderState.PAYMENT_PENDING);
        when(orders.find(orderId)).thenReturn(order);
        PaymentRecoveryResponse.Job job = job(PaymentRecoveryOperationType.PAYMENT_ATTEMPT, attemptId);
        // 정상 대기 상태는 진입 시 deadline을 남긴다. deadline이 없으면 "확정 대상"이므로
        // 이 테스트는 미래 deadline을 가진 정상 대기를 표현한다.
        PaymentResponse awaitingApproval = new PaymentResponse(
                orderId, null, attemptId, PaymentState.AUTHORIZATION_PENDING, false,
                "provider-order-1", null, "https://provider.test/approve",
                Instant.now().plus(Duration.ofMinutes(30)));
        when(recovery.claimNextDue(eq(1), any(UUID.class), eq(Duration.ofSeconds(60)), eq(8),
                eq(Duration.ofHours(24)))).thenReturn(List.of(job)).thenReturn(List.of());
        when(payments.findByAttemptId(attemptId)).thenReturn(awaitingApproval);
        when(recovery.waitForBuyer(job)).thenReturn(true);

        worker.poll();

        verify(recovery).waitForBuyer(job);
        verify(orders, never()).reconcilePayment(any(), any());
        verify(checkouts, never()).reconcile(any(), any());
    }


    @Test
    void unresolvedSweepNeverSendsAnotherAuthorizationInTheSamePoll() {
        UUID attempt = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        PaymentRecoveryResponse.Job job = job(PaymentRecoveryOperationType.PAYMENT_ATTEMPT, attempt);
        PaymentResponse waiting = new PaymentResponse(owner, null, attempt, PaymentState.AUTHORIZATION_PENDING,
                true, "order", null, "https://provider.test/approve", Instant.parse("2026-01-01T00:00:00Z"));
        PaymentResponse uncertain = new PaymentResponse(owner, null, attempt, PaymentState.UNKNOWN,
                true, "order", null, null);
        when(recovery.claimNextDue(eq(1), any(UUID.class), eq(Duration.ofSeconds(60)), eq(8),
                eq(Duration.ofHours(24)))).thenReturn(List.of(job)).thenReturn(List.of())
                .thenReturn(List.of(job)).thenReturn(List.of());
        when(payments.findByAttemptId(attempt)).thenReturn(waiting);
        when(payments.resolveExpiredApproval(eq(attempt), any())).thenReturn(waiting, uncertain);

        worker.poll();
        worker.poll();

        verify(recovery, times(2)).reschedule(eq(job), any(), eq(8), eq(Duration.ofHours(24)),
                eq("PROVIDER_RESULT_UNRESOLVED"));
        verify(recovery, never()).waitForBuyer(any());
        verify(orders, never()).reconcilePayment(any(), any());
        verify(checkouts, never()).reconcile(any(), any());
    }

    @Test
    void interruptedClaimReconcilesBeforeBuyerDeadlineButOnlyWithTheCurrentWorkLease() {
        UUID attempt = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        PaymentRecoveryResponse.Job job = job(PaymentRecoveryOperationType.PAYMENT_ATTEMPT, attempt);
        PaymentResponse waiting = new PaymentResponse(owner, null, attempt, PaymentState.AUTHORIZATION_PENDING,
                true, "order", null, "https://provider.test/approve", Instant.parse("2026-01-01T00:30:00Z"));
        PaymentResponse paid = new PaymentResponse(owner, attempt, PaymentState.CAPTURED, false);
        OrderViewResponse.Order order = mock(OrderViewResponse.Order.class);
        when(order.state()).thenReturn(OrderState.PAYMENT_PENDING);
        when(orders.find(owner)).thenReturn(order);
        when(recovery.claimNextDue(eq(1), any(UUID.class), eq(Duration.ofSeconds(60)), eq(8),
                eq(Duration.ofHours(24)))).thenReturn(List.of(job)).thenReturn(List.of())
                .thenReturn(List.of(job)).thenReturn(List.of());
        when(payments.findByAttemptId(attempt)).thenReturn(waiting, waiting, paid);
        when(recovery.canResumeInterruptedApproval(job)).thenReturn(false, true);

        worker.poll();
        verify(orders, never()).reconcilePayment(any(), any());
        worker.poll();

        verify(orders).reconcilePayment(owner, "payment-recovery-" + attempt);
        verify(recovery).complete(job);
        verify(payments, never()).resolveExpiredApproval(any(), any());
    }

    @Test
    void cancellationReconciliationTakesPrecedenceOverBuyerApprovalWait() {
        UUID attemptId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        PaymentRecoveryResponse.Job job = job(PaymentRecoveryOperationType.PAYMENT_ATTEMPT, attemptId);
        PaymentResponse awaitingApproval = new PaymentResponse(
                orderId, null, attemptId, PaymentState.AUTHORIZATION_PENDING, false,
                "provider-order-1", null, "https://provider.test/approve",
                Instant.now().plus(Duration.ofMinutes(30)));
        OrderViewResponse.Order cancellingOrder = mock(OrderViewResponse.Order.class);
        when(cancellingOrder.state()).thenReturn(OrderState.CANCEL_PENDING);
        when(recovery.claimNextDue(eq(1), any(UUID.class), eq(Duration.ofSeconds(60)), eq(8),
                eq(Duration.ofHours(24)))).thenReturn(List.of(job)).thenReturn(List.of());
        when(payments.findByAttemptId(attemptId)).thenReturn(awaitingApproval, awaitingApproval);
        when(orders.find(orderId)).thenReturn(cancellingOrder, cancellingOrder);

        worker.poll();

        verify(orders).reconcilePayment(orderId, "payment-recovery-" + attemptId);
        verify(recovery, never()).waitForBuyer(job);
    }

    @Test
    void unresolvedRefundUsesTheOrderRefundRecoveryContract() {
        UUID refundId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        PaymentRecoveryResponse.Job job = job(PaymentRecoveryOperationType.PAYMENT_REFUND, refundId);
        PaymentRefundResponse pending = refund(refundId, attemptId, PaymentRefundState.UNKNOWN);
        PaymentRefundResponse completed = refund(refundId, attemptId, PaymentRefundState.COMPLETED);
        when(recovery.claimNextDue(eq(1), any(UUID.class), eq(Duration.ofSeconds(60)), eq(8),
                eq(Duration.ofHours(24)))).thenReturn(List.of(job)).thenReturn(List.of());
        when(payments.findRefundOperation(refundId)).thenReturn(pending, completed);
        when(recovery.complete(job)).thenReturn(true);

        worker.poll();

        verify(refunds).reconcilePayPalRefundResult(refundId);
        verify(recovery).complete(job);
    }



    @Test
    void completedCounterIgnoresCompletionFencedByAnotherReplica() {
        UUID attemptId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        PaymentRecoveryResponse.Job job = job(PaymentRecoveryOperationType.PAYMENT_ATTEMPT, attemptId);
        // provider 호출이 60초 lease를 넘겨 다른 replica가 이미 lease를 보유한 상태다.
        PaymentResponse captured = new PaymentResponse(
                orderId, null, attemptId, PaymentState.CAPTURED, false, null, "capture-1", null);
        when(recovery.claimNextDue(eq(1), any(UUID.class), eq(Duration.ofSeconds(60)), eq(8),
                eq(Duration.ofHours(24)))).thenReturn(List.of(job)).thenReturn(List.of());
        when(payments.findByAttemptId(attemptId)).thenReturn(captured);
        when(recovery.complete(job)).thenReturn(false);

        worker.poll();

        assertThat(meters.counter("atlas.payment.recovery.completed",
                "operation_type", "PAYMENT_ATTEMPT").count()).isZero();
        assertThat(meters.counter("atlas.payment.recovery.completion_fenced",
                "operation_type", "PAYMENT_ATTEMPT").count()).isEqualTo(1);
    }


    private static PaymentRecoveryResponse.Job job(PaymentRecoveryOperationType type, UUID operationId) {
        return new PaymentRecoveryResponse.Job(
                UUID.randomUUID(), type, PaymentRecoveryWorkStage.PROVIDER,
                operationId, 1, Instant.now(), UUID.randomUUID());
    }

    private static PaymentRefundResponse refund(UUID refundId, UUID attemptId, PaymentRefundState status) {
        return new PaymentRefundResponse(
                refundId, attemptId, "capture-1", 100, "KRW", null, status, Instant.now());
    }

    /**
     * 시도 한도 기본값은 창이 판정하도록 정한 값이다(ADR-0106). backoff 최솟값 합이 max-age에 닿는 가장 작은
     * 시도 수여야 한다. 창·backoff 기본값이 바뀌면 이 시험이 시도 한도도 다시 정하라고 알린다.
     */
    @Test
    void shippedMaxAttemptsIsTheSmallestCountWhoseMinimumBackoffReachesTheWindow() throws Exception {
        var shipped = new StandardEnvironment();
        shipped.setConversionService(new ApplicationConversionService());
        for (var source : new YamlPropertySourceLoader().load("shipped",
                new FileSystemResource("src/main/resources/application.yml"))) {
            shipped.getPropertySources().addFirst(source);
        }
        int maxAttempts = shipped.getRequiredProperty("atlas.payment.recovery.max-attempts", Integer.class);
        Duration maxAge = shipped.getRequiredProperty("atlas.payment.recovery.max-age", Duration.class);
        Duration base = shipped.getRequiredProperty("atlas.payment.recovery.base-backoff", Duration.class);
        Duration cap = shipped.getRequiredProperty("atlas.payment.recovery.max-backoff", Duration.class);

        assertThat(PaymentRecoveryScheduler.minimumRetrySpan(maxAttempts, base, cap)).isGreaterThanOrEqualTo(maxAge);
        assertThat(PaymentRecoveryScheduler.minimumRetrySpan(maxAttempts - 1, base, cap)).isLessThan(maxAge);
        // 1초부터 두 배(10번째까지 합 511.5초), 이후 15분 상한의 절반 450초씩: 511.5 + 191 × 450 = 86,461.5초.
        assertThat(PaymentRecoveryScheduler.minimumRetrySpan(202, Duration.ofSeconds(1), Duration.ofMinutes(15)))
                .isEqualTo(Duration.ofMillis(86_461_500));
    }

    @Nested
    static class PaymentRecoveryStatusServiceTest {

        private static final Instant NOW = Instant.parse("2026-11-16T11:00:00Z");

        private final PaymentRecoveryStatusService service =
                new PaymentRecoveryStatusService(mock(OrderService.class), Clock.fixed(NOW, ZoneOffset.UTC));

        @Test
        void everyPaymentStateMapsToTheDocumentedNextAction() {
            Map<PaymentState, NextAction> expected = Map.of(
                    PaymentState.NOT_STARTED, NextAction.CONTACT_SUPPORT,
                    PaymentState.AUTHORIZATION_PENDING, NextAction.WAIT,
                    PaymentState.AUTHORIZED, NextAction.CONTACT_SUPPORT,
                    PaymentState.CAPTURE_PENDING, NextAction.WAIT,
                    PaymentState.CAPTURED, NextAction.NO_ACTION,
                    PaymentState.DECLINED, NextAction.CONTACT_SUPPORT,
                    PaymentState.UNKNOWN, NextAction.WAIT,
                    PaymentState.VOID_PENDING, NextAction.WAIT,
                    PaymentState.VOIDED, NextAction.NO_ACTION);

            Map<PaymentState, NextAction> actual = Stream.of(PaymentState.values())
                    .collect(Collectors.toMap(state -> state,
                            state -> service.nextAction(OrderState.PAYMENT_PENDING, state, null)));

            assertEquals(expected, actual);
        }

        @Test
        void reservedOrderWithoutPaymentCanRetryUntilCheckoutExpires() {
            assertEquals(NextAction.RETRY_PAYMENT, service.nextAction(
                    OrderState.RESERVED, PaymentState.NOT_STARTED, Instant.parse("2026-11-16T12:00:00Z")));
            assertEquals(NextAction.RETRY_PAYMENT, service.nextAction(
                    OrderState.RESERVED, null, Instant.parse("2026-11-16T12:00:00Z")));
        }

        @Test
        void expiredCheckoutNoLongerOffersRetry() {
            assertEquals(NextAction.CONTACT_SUPPORT, service.nextAction(
                    OrderState.RESERVED, PaymentState.NOT_STARTED, Instant.parse("2026-11-16T10:00:00Z")));
            assertEquals(NextAction.CONTACT_SUPPORT, service.nextAction(
                    OrderState.RESERVED, PaymentState.NOT_STARTED, NOW));
        }

        @Test
        void missingPaymentOnNonReservedOrderNeedsSupport() {
            assertEquals(NextAction.CONTACT_SUPPORT, service.nextAction(OrderState.PAYMENT_UNKNOWN, null, null));
        }

    }

    @Nested
    static class ClaimCompensationOperatorServiceTest {

        @Test
        void retryCountsStartedAndCompletedOperations() {
            UUID checkoutId = UUID.randomUUID();
            UUID operationId = UUID.randomUUID();
            CheckoutPaymentService checkouts = mock(CheckoutPaymentService.class);
            CheckoutFinalizationService finalizer = mock(CheckoutFinalizationService.class);
            OrderRefundService refunds = mock(OrderRefundService.class);
            PaymentService payments = mock(PaymentService.class);
            SimpleMeterRegistry meters = new SimpleMeterRegistry();
            CheckoutResponse checkout = mock(CheckoutResponse.class);
            when(checkout.state()).thenReturn(BuyerCheckoutState.INVENTORY_CLAIM_PENDING);
            when(checkouts.find(checkoutId)).thenReturn(checkout);
            when(refunds.retryClaimRejectedRefunds(checkoutId, "operator-7")).thenReturn(List.of(operationId));
            when(payments.findRefundOperation(operationId)).thenReturn(new PaymentRefundResponse(operationId,
                    UUID.randomUUID(), "capture", 100, "KRW", "refund", PaymentRefundState.COMPLETED, Instant.now()));
            ClaimCompensationOperatorService service = new ClaimCompensationOperatorService(
                    checkouts, finalizer, refunds, payments, meters);

            CheckoutResponse response = service.retry(checkoutId, "operator-7");

            assertThat(response).isSameAs(checkout);
            verify(payments).retryRefundOperation(operationId);
            verify(refunds).reconcilePayPalRefundResult(operationId);
            assertThat(meters.get("atlas.order.inventory.claim_compensation.retry.requests")
                    .tag("result", "started").counter().count()).isEqualTo(1);
            assertThat(meters.get("atlas.order.inventory.claim_compensation.retry.operations")
                    .tag("result", "completed").counter().count()).isEqualTo(1);
        }

    }
}
