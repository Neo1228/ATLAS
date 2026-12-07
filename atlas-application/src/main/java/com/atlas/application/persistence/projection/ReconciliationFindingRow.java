package com.atlas.application.persistence.projection;

import java.time.Instant;
import java.util.UUID;

/** 운영자 검토 대상 원장 드리프트 한 건. */
public record ReconciliationFindingRow(
        UUID findingId,
        String checkName,
        String sourceType,
        String sourceId,
        Instant firstSeenAt,
        Instant lastSeenAt,
        String status,
        String resolvedBy,
        Instant resolvedAt,
        String resolutionNote) {
}
