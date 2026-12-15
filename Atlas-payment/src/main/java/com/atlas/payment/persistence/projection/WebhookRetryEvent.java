package com.atlas.payment.persistence.projection;

import com.atlas.payment.model.WebhookRequeueOutcome;
import com.atlas.payment.model.WebhookRetryLeaseState;
import java.math.BigDecimal;
import java.time.Instant;

/** 재시도 큐에 저장하고 읽는 웹훅 이벤트 필드. */
public record WebhookRetryEvent(
        String eventId,
        String eventType,
        String resourceId,
        String resourceStatus,
        String providerOrderId,
        String relatedCaptureId,
        BigDecimal resourceAmount,
        String resourceCurrency) {

    public record Pending(String eventId, String eventType, int attemptCount, Instant nextAttemptAt,
            WebhookRetryLeaseState leaseState) {
    }

    public record TimelineEntry(String category, Instant recordedAt, Integer attemptNumber) {
    }

    public record ExhaustedRow(
            String eventId, String eventType, int attemptCount, Instant createdAt, Instant finishedAt) {
    }

    public record RequeueRecord(String eventId, String actor, String reason, WebhookRequeueOutcome outcome) {
    }
}
