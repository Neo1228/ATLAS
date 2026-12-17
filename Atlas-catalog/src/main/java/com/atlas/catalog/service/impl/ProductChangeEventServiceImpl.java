package com.atlas.catalog.service.impl;

import com.atlas.catalog.dto.response.ProductChangeResponse;
import com.atlas.catalog.persistence.projection.CatalogProjections.ProductChangeRow;
import com.atlas.catalog.repository.ProductChangeEventRepository;
import com.atlas.catalog.service.ProductChangeEventService;
import com.atlas.catalog.service.ProductChangePublisher;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ProductChangeEventServiceImpl implements ProductChangeEventService {
    private final ProductChangeEventRepository events;
    private final Clock clock;
    private final TransactionTemplate transactions;

    public ProductChangeEventServiceImpl(ProductChangeEventRepository events, Clock clock,
            PlatformTransactionManager transactionManager) {
        this.events = events;
        this.clock = clock;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Override
    public int relay(int batchSize, Duration leaseDuration, ProductChangePublisher publisher) {
        if (batchSize < 1 || batchSize > 5000) throw new IllegalArgumentException("Invalid catalog change batch size");
        if (leaseDuration == null || leaseDuration.isZero() || leaseDuration.isNegative()) {
            throw new IllegalArgumentException("Invalid catalog change lease duration");
        }
        UUID leaseToken = UUID.randomUUID();
        List<ProductChangeRow> claimed = transactions.execute(status -> events.claim(batchSize, leaseToken, leaseDuration));
        if (claimed == null || claimed.isEmpty()) return 0;
        Map<UUID, ProductChangeResponse> byProduct = new LinkedHashMap<>();
        List<Long> eventIds = new ArrayList<>(claimed.size());
        for (ProductChangeRow row : claimed) {
            byProduct.putIfAbsent(row.productId(), toResponse(row));
            eventIds.add(row.eventId());
        }
        try {
            publisher.publish(List.copyOf(byProduct.values()));
        } catch (RuntimeException failure) {
            try {
                transactions.executeWithoutResult(status -> events.releaseLease(eventIds, leaseToken));
            } catch (RuntimeException releaseFailure) {
                failure.addSuppressed(releaseFailure);
            }
            throw failure;
        }
        Integer marked = transactions.execute(status -> events.markPublished(eventIds, leaseToken));
        return marked == null ? 0 : marked;
    }

    private static ProductChangeResponse toResponse(ProductChangeRow row) {
        return new ProductChangeResponse(ProductChangeResponse.SCHEMA_VERSION, row.eventId(), row.productId(),
                row.version(), row.sellerId(), row.primaryCategoryId(), row.name(), row.description(), row.status(),
                row.onlineAvailable(), row.occurredAt());
    }

    @Override
    @Transactional(readOnly = true)
    public long unpublishedCount() {
        return events.countUnpublished();
    }

    @Override
    @Transactional(readOnly = true)
    public double oldestUnpublishedAgeSeconds() {
        return events.oldestUnpublishedAgeSeconds();
    }

    @Override
    @Transactional
    public int purgePublished(Duration retention, int limit) {
        return events.deletePublishedBefore(clock.instant().minus(retention), limit);
    }
}
