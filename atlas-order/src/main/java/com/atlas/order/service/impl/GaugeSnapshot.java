package com.atlas.order.service.impl;

import java.time.Duration;
import java.util.function.DoubleSupplier;

/** scrape마다 DB를 조회하는 gauge를 짧은 TTL로 접어 scrape 빈도와 DB 부하를 분리한다. */
final class GaugeSnapshot {
    private final long ttlNanos;
    private long refreshedAt;
    private double value;

    GaugeSnapshot(Duration ttl) {
        this.ttlNanos = ttl.toNanos();
    }

    synchronized double get(DoubleSupplier loader) {
        long now = System.nanoTime();
        if (refreshedAt != 0 && now - refreshedAt < ttlNanos) return value;
        value = loader.getAsDouble();
        refreshedAt = now;
        return value;
    }
}
