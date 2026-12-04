package com.atlas.application.service;

import java.util.UUID;

public record ReservationWebhookDelivery(long outboxId, UUID workflowId, String callbackUrl,
        String workflowState, String lastErrorCode, int attempts) {
}
