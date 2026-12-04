package com.atlas.application.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.application.repository.ReservationWebhookOutboxRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;

class ReservationWebhookWorkerTest {

    @Test
    void terminalCallbackIsPostedAndMarkedDelivered() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(204));
            server.start();
            ReservationWebhookOutboxRepository outbox = mock(ReservationWebhookOutboxRepository.class);
            ReservationWebhookDelivery delivery = new ReservationWebhookDelivery(1L, UUID.randomUUID(),
                    server.url("/reservations").toString(), "RESERVED", null, 0);
            when(outbox.claim(anyInt(), any(), any())).thenReturn(List.of(delivery));
            ReservationWebhookWorker worker = new ReservationWebhookWorker(outbox,
                    Duration.ofSeconds(1), Duration.ofSeconds(1));

            worker.deliverDue();

            verify(outbox).delivered(eq(1L), any(Instant.class));
        }
    }
}
