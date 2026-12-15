package com.atlas.order.dto.response;

import java.util.UUID;

public final class ReservationWebhookResponse {
    private ReservationWebhookResponse() {
    }

    public record Delivery(long outboxId, UUID workflowId, String callbackUrl, String workflowState,
            String lastErrorCode, int attempts) {
    }
}
