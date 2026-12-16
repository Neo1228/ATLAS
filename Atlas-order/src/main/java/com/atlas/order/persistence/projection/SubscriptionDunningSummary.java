package com.atlas.order.persistence.projection;

public record SubscriptionDunningSummary(int maxFailures, boolean hasFailed, boolean anomalous) {
}
