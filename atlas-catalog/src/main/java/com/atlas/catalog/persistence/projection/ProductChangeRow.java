package com.atlas.catalog.persistence.projection;

import java.time.Instant;
import java.util.UUID;

/** outbox 행 하나와 그 상품의 읽은 시점 상태입니다. {@code version}은 변경 시점이 아니라 읽은 시점의 값입니다. */
public record ProductChangeRow(long eventId, Instant occurredAt, UUID productId, long version, UUID sellerId,
        UUID primaryCategoryId, String name, String description, String status, boolean onlineAvailable) {
}
