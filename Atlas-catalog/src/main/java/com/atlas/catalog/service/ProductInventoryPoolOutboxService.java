package com.atlas.catalog.service;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/** SKU 등록 뒤 inventory pool 생성을 catalog transaction 밖에서 재시도 가능하게 처리한다. */
public interface ProductInventoryPoolOutboxService {
    /** 호출자의 catalog transaction 안에서 outbox 행을 넣는다. 같은 SKU는 한 행뿐이다. */
    void enqueue(UUID sellerId, String skuId, int initialStock, Instant now);

    /**
     * catalog transaction commit 뒤 방금 넣은 행 하나를 곧바로 처리한다. 실패하면 행을 PENDING으로 두고 예외를
     * 올리지 않는다. 남은 행은 {@link #processDue}가 재시도한다.
     */
    boolean processNow(UUID sellerId, String skuId);

    int processDue(int batchSize, Duration leaseDuration);

    long pendingCount();

    double oldestPendingAgeSeconds();
}
