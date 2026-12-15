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
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ProductChangeEventServiceImpl implements ProductChangeEventService {
    private final ProductChangeEventRepository events;
    private final Clock clock;

    @Override
    @Transactional
    public int relay(int batchSize, ProductChangePublisher publisher) {
        List<ProductChangeRow> claimed = events.claim(batchSize);
        if (claimed.isEmpty()) return 0;
        // 같은 상품의 밀린 행은 모두 같은(최신) 상태를 싣는다. 가장 이른 변경 시각 하나만 남겨 보내고 전부 나간 것으로 표시한다.
        Map<UUID, ProductChangeResponse> byProduct = new LinkedHashMap<>();
        List<Long> eventIds = new ArrayList<>(claimed.size());
        for (ProductChangeRow row : claimed) {
            byProduct.putIfAbsent(row.productId(), toResponse(row));
            eventIds.add(row.eventId());
        }
        publisher.publish(List.copyOf(byProduct.values()));
        events.markPublished(eventIds);
        return claimed.size();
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
    @Transactional
    public int purgePublished(Duration retention, int limit) {
        return events.deletePublishedBefore(clock.instant().minus(retention), limit);
    }
}
