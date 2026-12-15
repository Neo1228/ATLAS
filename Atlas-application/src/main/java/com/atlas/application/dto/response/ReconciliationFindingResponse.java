package com.atlas.application.dto.response;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class ReconciliationFindingResponse {
    private ReconciliationFindingResponse() {
    }

    public record Finding(
            UUID findingId,
            String check,
            String sourceType,
            String sourceId,
            Instant firstSeenAt,
            Instant lastSeenAt,
            String status,
            String resolvedBy,
            Instant resolvedAt,
            String resolutionNote) {
    }

    public record Page(List<Finding> items, int limit, int offset, long total) {
    }
}
