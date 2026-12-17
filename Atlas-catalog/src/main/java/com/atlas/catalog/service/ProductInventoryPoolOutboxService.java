package com.atlas.catalog.service;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/** SKU 등록 뒤 inventory pool 생성을 catalog transaction 밖에서 재시도 가능하게 처리한다. */
public interface ProductInventoryPoolOutboxService {
    boolean enabled();

    void enqueue(UUID sellerId, String skuId, int initialStock, Instant now);

    int processDue(int batchSize, Duration leaseDuration);

    long pendingCount();

    double oldestPendingAgeSeconds();
}
