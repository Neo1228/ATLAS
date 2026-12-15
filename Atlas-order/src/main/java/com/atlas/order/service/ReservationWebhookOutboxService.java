package com.atlas.order.service;

import com.atlas.order.dto.response.ReservationWebhookResponse;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface ReservationWebhookOutboxService {
    List<ReservationWebhookResponse.Delivery> claim(int limit, Instant now, Instant leaseUntil, UUID leaseToken);

    void delivered(long outboxId, Instant now, UUID leaseToken);

    void retry(long outboxId, int attempts, String error, Instant nextAttemptAt, boolean dead, UUID leaseToken);

    void defer(long outboxId, Instant nextAttemptAt, UUID leaseToken);
}
