package com.atlas.catalog.service.impl;

import com.atlas.catalog.persistence.projection.ProductInventoryPoolOutboxRow;
import com.atlas.catalog.repository.ProductInventoryPoolOutboxRepository;
import com.atlas.catalog.service.ProductInventoryPoolOutboxService;
import com.atlas.inventory.dto.request.InventoryRequest;
import com.atlas.inventory.service.InventoryService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ProductInventoryPoolOutboxServiceImpl implements ProductInventoryPoolOutboxService {
    private static final Logger LOGGER = LoggerFactory.getLogger(ProductInventoryPoolOutboxServiceImpl.class);
    private final ProductInventoryPoolOutboxRepository outbox;
    private final InventoryService inventory;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final boolean enabled;
    private final Duration retryBase;

    public ProductInventoryPoolOutboxServiceImpl(ProductInventoryPoolOutboxRepository outbox,
            InventoryService inventory, PlatformTransactionManager transactionManager, Clock clock,
            @Value("${atlas.catalog.inventory-pool-outbox.enabled:false}") boolean enabled,
            @Value("${atlas.catalog.inventory-pool-outbox.retry-base:PT1S}") Duration retryBase) {
        this.outbox = Objects.requireNonNull(outbox);
        this.inventory = Objects.requireNonNull(inventory);
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.clock = Objects.requireNonNull(clock);
        if (retryBase == null || retryBase.isNegative() || retryBase.isZero()) {
            throw new IllegalArgumentException("inventory pool outbox retry base must be positive");
        }
        this.enabled = enabled;
        this.retryBase = retryBase;
    }

    @Override
    public boolean enabled() {
        return enabled;
    }

    @Override
    public void enqueue(UUID sellerId, String skuId, int initialStock, Instant now) {
        if (sellerId == null || skuId == null || skuId.isBlank()) {
            throw new IllegalArgumentException("Invalid inventory pool event");
        }
        transactions.executeWithoutResult(status -> outbox.enqueue(sellerId, skuId, initialStock, now));
    }

    @Override
    public int processDue(int batchSize, Duration leaseDuration) {
        if (batchSize < 1 || leaseDuration == null || leaseDuration.isNegative() || leaseDuration.isZero()) {
            throw new IllegalArgumentException("Invalid inventory pool outbox settings");
        }
        UUID leaseToken = UUID.randomUUID();
        Instant now = clock.instant();
        List<ProductInventoryPoolOutboxRow> batch = transactions.execute(status ->
                outbox.claimDue(leaseToken, now, now.plus(leaseDuration), batchSize));
        if (batch == null || batch.isEmpty()) return 0;
        int completed = 0;
        for (ProductInventoryPoolOutboxRow row : batch) {
            try {
                inventory.createInventoryPool(new InventoryRequest.CreateInventoryPool(
                        row.sellerId(), row.skuId(), row.initialStock()));
                if (Boolean.TRUE.equals(transactions.execute(status ->
                        outbox.markDone(row.sellerId(), row.skuId(), leaseToken, clock.instant())))) {
                    completed++;
                }
            } catch (RuntimeException failure) {
                Instant retryAt = retryAt(row.attempts());
                String code = errorCode(failure);
                transactions.executeWithoutResult(status -> outbox.defer(row.sellerId(), row.skuId(), leaseToken,
                        code, retryAt, clock.instant()));
                LOGGER.warn("Inventory pool outbox failed sellerId={} skuId={} failureType={}",
                        row.sellerId(), row.skuId(), failure.getClass().getSimpleName());
            }
        }
        return completed;
    }

    @Override
    public long pendingCount() {
        return outbox.pendingCount();
    }

    @Override
    public double oldestPendingAgeSeconds() {
        return outbox.oldestPendingAgeSeconds();
    }

    private Instant retryAt(int attempts) {
        int exponent = Math.min(6, Math.max(0, attempts - 1));
        return clock.instant().plus(retryBase.multipliedBy(1L << exponent));
    }

    private static String errorCode(RuntimeException failure) {
        String code = failure.getClass().getSimpleName().toUpperCase(Locale.ROOT);
        return code.length() > 64 ? code.substring(0, 64) : code;
    }
}
