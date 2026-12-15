package com.atlas.order.service;

import com.atlas.order.dto.response.ReservationWebhookResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

public interface ReservationWebhookOutboxService {
    List<ReservationWebhookResponse.Delivery> claim(int limit, Duration leaseDuration, UUID leaseToken);

    boolean delivered(long outboxId, UUID leaseToken);

    boolean retry(long outboxId, int attempts, String error, Duration delay, boolean dead, UUID leaseToken);

    boolean defer(long outboxId, Duration delay, UUID leaseToken);
}
