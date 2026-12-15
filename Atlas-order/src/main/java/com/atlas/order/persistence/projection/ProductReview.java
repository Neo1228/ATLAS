package com.atlas.order.persistence.projection;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record ProductReview(UUID reviewId, int rating, String body, Instant createdAt) {
    public record Summary(long reviewCount, BigDecimal averageRating) {
    }
}
