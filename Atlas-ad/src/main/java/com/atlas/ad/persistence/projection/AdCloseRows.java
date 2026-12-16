package com.atlas.ad.persistence.projection;

import com.atlas.ad.model.AdCloseState;
import com.atlas.ad.model.AdCloseState.Kind;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

public final class AdCloseRows {
    private AdCloseRows() {
    }

    public record Day(UUID campaignId, LocalDate date) {
    }

    public record Work(Day day, long generation, int attempts, AdCloseState state) {
    }

    public record Observation(Instant observedAt, String snapshot, int backend) {
    }

    public record Input(UUID bidId, UUID sellerId, UUID productId, String sku, String token, Instant click,
            boolean closed, String eventId, UUID orderId, Long gross, boolean charged, Instant convertedAt) {
    }

    public record Adjustment(UUID bidId, String type, String reason, String sourceType, String sourceId, long delta) {
    }

    public record Fact(String eventId, Kind kind, String sourceKey) {
    }

    public record Totals(long gross, long adjustment, long net, long count) {
    }

    public record Pending(AdCloseState state, long count, Instant firstDueAt) {
    }
}
