package com.atlas.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.atlas.account.dto.response.AccountResponse;
import com.atlas.account.service.AccountNotificationService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class AccountNotificationWorkerMetricsTest {
    private static final String LAST_SUCCESS_METRIC =
            "atlas.account.notification.outbox.metrics_last_success_epoch_seconds";
    private static final String OUTCOMES_METRIC = "atlas.account.notification.outcomes";

    private final AccountNotificationService notifications = mock(AccountNotificationService.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AccountNotificationWorker worker = new AccountNotificationWorker(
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
