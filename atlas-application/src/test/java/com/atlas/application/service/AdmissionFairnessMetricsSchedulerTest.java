package com.atlas.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.atlas.application.persistence.projection.AdmissionFairnessSnapshot;
import com.atlas.application.repository.AdmissionFairnessMetricsRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import com.atlas.account.dto.response.AccountResponse;
import com.atlas.account.service.AccountNotificationService;
import com.atlas.admission.service.AdmissionService;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.order.service.OrderService;
import com.atlas.settlement.service.SettlementBalanceCheckpointService;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Nested;
import static org.mockito.Mockito.verify;

class AdmissionFairnessMetricsSchedulerTest {
    private final AdmissionFairnessMetricsRepository repository = mock(AdmissionFairnessMetricsRepository.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AdmissionFairnessMetricsScheduler worker =
            new AdmissionFairnessMetricsScheduler(repository, meters);

    @Test
    void publishesWorstJainRepeatShareAndExpiredWaiterRatioWithoutIdentityTags() {
        when(repository.snapshot()).thenReturn(new AdmissionFairnessSnapshot(0.82, 0.25, 0.05));

        worker.refresh();

        assertThat(meters.get("atlas.admission.fairness.jain").gauge().value()).isEqualTo(0.82);
        assertThat(meters.get("atlas.admission.fairness.repeat_share").gauge().value()).isEqualTo(0.25);
        assertThat(meters.get("atlas.admission.fairness.waiter_expired_ratio").gauge().value()).isEqualTo(0.05);
        assertThat(meters.get("atlas.admission.fairness.jain").gauge().getId().getTags()).isEmpty();
    }

    @Test
    void keepsTheLastSnapshotWhenTheScanFails() {
        when(repository.snapshot()).thenReturn(new AdmissionFairnessSnapshot(0.82, 0.25, 0.05));
        worker.refresh();
        when(repository.snapshot()).thenThrow(new DataAccessResourceFailureException("database unavailable"));

        worker.refresh();

        assertThat(meters.get("atlas.admission.fairness.jain").gauge().value()).isEqualTo(0.82);
    }

    @Nested
    static class SettlementBalanceCheckpointSchedulerMetricsTest {

        private final SettlementBalanceCheckpointService checkpoints =
                mock(SettlementBalanceCheckpointService.class);
        private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        private final SettlementBalanceCheckpointScheduler worker =
                new SettlementBalanceCheckpointScheduler(checkpoints, meters, 50_000, 20, Duration.ofMinutes(5));

        @Test
        void publishesTheCursorLagOfTheRunEvenWhenTheFoldDoesNotAdvance() {
            // pending 경계가 끝나지 않으면 foldOnce 는 false 를 돌려준다(예외 아님). 그때도 지연은 자란다.
            when(checkpoints.foldOnce(50_000, Duration.ofMinutes(5))).thenReturn(false);
            when(checkpoints.cursorLagSeconds()).thenReturn(1_237L);

            worker.fold();

            assertThat(meters.get(SettlementBalanceCheckpointScheduler.CURSOR_LAG_METRIC).gauge().value())
                    .isEqualTo(1_237d);
            verify(checkpoints).foldOnce(50_000, Duration.ofMinutes(5));
        }

        @Test
        void keepsTheLastLagWhenReadingTheLagThrows() {
            when(checkpoints.cursorLagSeconds())
                    .thenReturn(42L)
                    .thenThrow(new IllegalStateException("database unavailable"))
                    .thenReturn(600L);
            when(checkpoints.foldOnce(50_000, Duration.ofMinutes(5))).thenReturn(false);

            worker.fold();
            worker.fold();
            assertThat(meters.get(SettlementBalanceCheckpointScheduler.CURSOR_LAG_METRIC).gauge().value()).isEqualTo(42d);

            worker.fold();
            assertThat(meters.get(SettlementBalanceCheckpointScheduler.CURSOR_LAG_METRIC).gauge().value()).isEqualTo(600d);
        }

    }

    @Nested
    static class AccountNotificationSchedulerMetricsTest {

        private static final String LAST_SUCCESS_METRIC =
                "atlas.account.notification.outbox.metrics_last_success_epoch_seconds";
        private static final String OUTCOMES_METRIC = "atlas.account.notification.outcomes";

        private final AccountNotificationService notifications = mock(AccountNotificationService.class);
        private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        private final AccountNotificationScheduler worker = new AccountNotificationScheduler(
                notifications, meters, 20, Duration.ofNanos(1));

        @Test
        void publishesFreshnessTimestampAfterASuccessfulMetricsRefresh() {
            when(notifications.deliverDue(20)).thenReturn(List.of());
            when(notifications.backlog()).thenReturn(
                    new AccountResponse.NotificationBacklog(0, 0, Duration.ZERO));
            when(notifications.outboxTableStats()).thenReturn(
                    new AccountResponse.NotificationOutboxStats(0, 0));
            long before = System.currentTimeMillis() / 1000;

            worker.deliverDue();

            assertThat(meters.get(LAST_SUCCESS_METRIC).gauge().value())
                    .isGreaterThanOrEqualTo((double) before);
        }

        @Test
        void keepsTheLastFreshnessTimestampWhenThePollFails() {
            when(notifications.deliverDue(20)).thenReturn(List.of());
            when(notifications.backlog()).thenReturn(
                    new AccountResponse.NotificationBacklog(0, 0, Duration.ZERO));
            when(notifications.outboxTableStats()).thenReturn(
                    new AccountResponse.NotificationOutboxStats(0, 0));
            worker.deliverDue();
            double lastSuccess = meters.get(LAST_SUCCESS_METRIC).gauge().value();
            when(notifications.deliverDue(20)).thenThrow(new IllegalStateException("database unavailable"));

            worker.deliverDue();

            assertThat(meters.get(LAST_SUCCESS_METRIC).gauge().value()).isEqualTo(lastSuccess);
            assertThat(meters.counter(OUTCOMES_METRIC, "outcome", "poll_failure").count()).isEqualTo(1);
        }

    }

    @Nested
    static class ScheduledExpiryMetricsSchedulerTest {

        private final AdmissionService admission = mock(AdmissionService.class);
        private final OrderService orders = mock(OrderService.class);
        private final CheckoutPaymentService checkouts = mock(CheckoutPaymentService.class);
        private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        private final ScheduledExpiryMetricsScheduler worker =
                new ScheduledExpiryMetricsScheduler(admission, orders, checkouts, meters);

        @Test
        void recordsDurationRunsAndChangedItemsForSuccessfulSweep() {
            when(admission.expireDueTickets()).thenReturn(7);

            worker.expireAdmissionTickets();

            assertThat(meters.counter("atlas.expiry.sweep.runs", "workflow", "admission", "outcome", "success")
                    .count()).isEqualTo(1);
            assertThat(meters.counter("atlas.expiry.sweep.changed", "workflow", "admission").count()).isEqualTo(7);
            assertThat(meters.timer("atlas.expiry.sweep.duration", "workflow", "admission").count()).isEqualTo(1);
        }

        @Test
        void recordsQueryFailureAndContinuesOnLaterSchedulerTick() {
            when(admission.expireDueTickets())
                    .thenThrow(new DataAccessResourceFailureException("simulated query failure"));

            worker.expireAdmissionTickets();
            worker.expireAdmissionTickets();

            assertThat(meters.counter("atlas.expiry.sweep.runs", "workflow", "admission", "outcome", "failure")
                    .count()).isEqualTo(2);
            assertThat(meters.timer("atlas.expiry.sweep.duration", "workflow", "admission").count()).isEqualTo(2);
        }

        @Test
        void registersZeroChangedCounterForNoOpSweep() {
            when(admission.expireDueTickets()).thenReturn(0);

            worker.expireAdmissionTickets();

            assertThat(meters.find("atlas.expiry.sweep.changed").tag("workflow", "admission").counter())
                    .isNotNull().extracting(counter -> counter.count()).isEqualTo(0.0);
        }

        @Test
        void recordsOrderAndCheckoutWorkflowsWithLowCardinalityTags() {
            when(orders.expireDueOrders()).thenReturn(2);
            when(checkouts.expireDueCheckouts()).thenReturn(3);

            worker.expireOrders();
            worker.expireCheckouts();

            assertThat(meters.counter("atlas.expiry.sweep.changed", "workflow", "orders").count()).isEqualTo(2);
            assertThat(meters.counter("atlas.expiry.sweep.changed", "workflow", "checkouts").count()).isEqualTo(3);
            assertThat(meters.timer("atlas.expiry.sweep.duration", "workflow", "orders").count()).isEqualTo(1);
            assertThat(meters.timer("atlas.expiry.sweep.duration", "workflow", "checkouts").count()).isEqualTo(1);
        }


    }
}
