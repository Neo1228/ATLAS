package com.atlas.application.persistence.projection;

import java.util.UUID;

public record ReservationWebhookDelivery(long outboxId, UUID workflowId, String callbackUrl,
        String workflowState, String lastErrorCode, int attempts) {
}
