package com.atlas.application.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.order.dto.response.ReservationWebhookResponse;
import com.atlas.order.service.ReservationWebhookOutboxService;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ReservationWebhookSchedulerTest {

    @Test
    void terminalCallbackIsPostedAndMarkedDelivered() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(204));
            server.start();
            ReservationWebhookOutboxService outbox = mock(ReservationWebhookOutboxService.class);
            UUID workflowId = UUID.randomUUID();
            ReservationWebhookResponse.Delivery delivery = new ReservationWebhookResponse.Delivery(1L, workflowId,
                    server.url("/reservations").toString(), "RESERVED", null, 0);
            when(outbox.claim(anyInt(), any(), any(), any())).thenReturn(List.of(delivery));
            ReservationWebhookScheduler worker = worker(outbox);

            worker.deliverDue();

            RecordedRequest posted = server.takeRequest(1, TimeUnit.SECONDS);
            assertThat(posted).isNotNull();
            assertThat(posted.getMethod()).isEqualTo("POST");
            assertThat(posted.getPath()).isEqualTo("/reservations");
            assertThat(posted.getBody().readUtf8())
                    .contains("\"workflowId\":\"" + workflowId + "\"")
                    .contains("\"status\":\"RESERVED\"");
            verify(outbox).delivered(eq(1L), any(Instant.class), any());
        }
    }


    @Test
    void claimLeaseCoversSequentialReadTimeouts() {
        ReservationWebhookOutboxService outbox = mock(ReservationWebhookOutboxService.class);
        when(outbox.claim(anyInt(), any(), any(), any())).thenReturn(List.of());
        ReservationWebhookScheduler worker = worker(outbox);

        Instant before = Instant.now();
        worker.deliverDue();

        ArgumentCaptor<Instant> lease = ArgumentCaptor.forClass(Instant.class);
        verify(outbox).claim(eq(200), any(), lease.capture(), any());
        // helper: read timeout 1초 × claim 200 + 10초 여유.
        assertThat(lease.getValue()).isAfter(before.plusSeconds(200));
    }

    @Test
    void retryUsesFullJitterWithinBaseWindow() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(500));
            server.start();
            ReservationWebhookOutboxService outbox = mock(ReservationWebhookOutboxService.class);
            ReservationWebhookResponse.Delivery delivery = new ReservationWebhookResponse.Delivery(1L, UUID.randomUUID(),
                    server.url("/reservations").toString(), "RESERVED", null, 0);
            when(outbox.claim(anyInt(), any(), any(), any())).thenReturn(List.of(delivery));
            ReservationWebhookScheduler worker = worker(outbox);

            Instant before = Instant.now();
            worker.deliverDue();

            ArgumentCaptor<Instant> next = ArgumentCaptor.forClass(Instant.class);
            verify(outbox).retry(eq(1L), eq(1), any(), next.capture(), eq(false), any());
            assertThat(next.getValue()).isBetween(before, before.plusSeconds(1).plusMillis(200));
        }
    }

    @Test
    void retryAtAttemptSixUsesExponentialBaseWindow() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(500));
            server.start();
            ReservationWebhookOutboxService outbox = mock(ReservationWebhookOutboxService.class);
            ReservationWebhookResponse.Delivery delivery = new ReservationWebhookResponse.Delivery(1L, UUID.randomUUID(),
                    server.url("/reservations").toString(), "RESERVED", null, 5);
            when(outbox.claim(anyInt(), any(), any(), any())).thenReturn(List.of(delivery));
            ReservationWebhookScheduler worker = worker(outbox);

            Instant before = Instant.now();
            worker.deliverDue();

            ArgumentCaptor<Instant> next = ArgumentCaptor.forClass(Instant.class);
            verify(outbox).retry(eq(1L), eq(6), any(), next.capture(), eq(false), any());
            assertThat(next.getValue()).isBetween(before, before.plusSeconds(32).plusMillis(200));
        }
    }

    @Test
    void eighthFailureMarksDeliveryDeadWithoutSchedulingAnotherRetry() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(500));
            server.start();
            ReservationWebhookOutboxService outbox = mock(ReservationWebhookOutboxService.class);
            ReservationWebhookResponse.Delivery delivery = new ReservationWebhookResponse.Delivery(1L, UUID.randomUUID(),
                    server.url("/reservations").toString(), "RESERVED", null, 7);
            when(outbox.claim(anyInt(), any(), any(), any())).thenReturn(List.of(delivery));
            ReservationWebhookScheduler worker = worker(outbox);

            worker.deliverDue();

            verify(outbox).retry(eq(1L), eq(8), eq("InternalServerError"), any(Instant.class), eq(true), any());
            verify(outbox, never()).defer(anyLong(), any(), any());
            verify(outbox, never()).delivered(anyLong(), any(), any());
        }
    }

    @Test
    void retryBudgetDefersExcessFailuresWithoutConsumingAttempts() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            for (int i = 0; i < 10; i++) server.enqueue(new MockResponse().setResponseCode(500));
            server.start();
            ReservationWebhookOutboxService outbox = mock(ReservationWebhookOutboxService.class);
            List<ReservationWebhookResponse.Delivery> deliveries = new ArrayList<>();
            for (long i = 1; i <= 10; i++) {
                deliveries.add(new ReservationWebhookResponse.Delivery(i, UUID.randomUUID(),
                        server.url("/reservations").toString(), "RESERVED", null, 0));
            }
            when(outbox.claim(anyInt(), any(), any(), any())).thenReturn(deliveries);
            ReservationWebhookScheduler worker = worker(outbox);

            worker.deliverDue();

            verify(outbox, times(1)).retry(eq(1L), eq(1), any(), any(), eq(false), any());
            verify(outbox, times(9)).defer(anyLong(), any(), any());
            verify(outbox, never()).delivered(anyLong(), any(), any());
        }
    }

    private static ReservationWebhookScheduler worker(ReservationWebhookOutboxService outbox) {
        return new ReservationWebhookScheduler(outbox, Duration.ofSeconds(1), Duration.ofSeconds(1),
                200, 0.1, Duration.ofSeconds(1), Duration.ofSeconds(60));
    }

    @Test
    void rejectsNonPositiveTimeouts() {
        ReservationWebhookOutboxService outbox = mock(ReservationWebhookOutboxService.class);
        assertThatThrownBy(() -> new ReservationWebhookScheduler(outbox, Duration.ZERO, Duration.ofSeconds(1),
                200, 0.1, Duration.ofSeconds(1), Duration.ofSeconds(60)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReservationWebhookScheduler(outbox, Duration.ofSeconds(1), Duration.ZERO,
                200, 0.1, Duration.ofSeconds(1), Duration.ofSeconds(60)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
