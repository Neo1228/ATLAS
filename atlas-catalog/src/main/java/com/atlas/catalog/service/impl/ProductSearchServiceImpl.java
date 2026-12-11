package com.atlas.catalog.service.impl;

import com.atlas.catalog.dto.response.ProductChangeResponse;
import com.atlas.catalog.dto.response.ProductSearchReadModelResponse;
import com.atlas.catalog.persistence.projection.ProductSearchDocument;
import com.atlas.catalog.repository.ProductChangeEventRepository;
import com.atlas.catalog.repository.ProductSearchRepository;
import com.atlas.catalog.service.ProductSearchService;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name = "atlas.catalog.search-read-model.enabled", havingValue = "true")
public class ProductSearchServiceImpl implements ProductSearchService {
    private static final int DEFAULT_LIMIT = 10;
    private static final int MAX_LIMIT = 20;
    private static final int MAX_QUERY_LENGTH = 100;
    private static final int SCAN_BATCH = 2000;

    private final ProductSearchRepository store;
    private final ProductChangeEventRepository source;

    public ProductSearchServiceImpl(ProductSearchRepository store, ProductChangeEventRepository source) {
        this.store = store;
        this.source = source;
    }

    @Override
    public ProductSearchReadModelResponse.Search search(String query, Integer limit) {
        if (query == null || query.isBlank() || query.length() > MAX_QUERY_LENGTH) {
            throw new IllegalArgumentException("Invalid search query");
        }
        int size = limit == null ? DEFAULT_LIMIT : Math.min(Math.max(limit, 1), MAX_LIMIT);
        return new ProductSearchReadModelResponse.Search(store.search(query, size).stream()
                .map(hit -> new ProductSearchReadModelResponse.Item(hit.productId(), hit.sellerId(),
                        hit.primaryCategoryId(), hit.name(), hit.description(), hit.score()))
                .toList());
    }

    @Override
    public int index(List<ProductChangeResponse> changes) {
        Map<UUID, ProductChangeResponse> latest = new HashMap<>();
        for (ProductChangeResponse change : changes) {
            latest.merge(change.productId(), change, (a, b) -> b.version() > a.version() ? b : a);
        }
        return store.upsertIfNewer(latest.values().stream()
                .map(c -> new ProductSearchDocument(c.productId(), c.version(), c.sellerId(), c.primaryCategoryId(),
                        c.name(), c.description(), c.status(), c.onlineAvailable()))
                .toList());
    }

    @Override
    public ProductSearchReadModelResponse.Reindex reindex() {
        long scanned = 0;
        long applied = 0;
        UUID last = null;
        List<ProductSearchDocument> batch;
        while (!(batch = source.scanProducts(last, SCAN_BATCH)).isEmpty()) {
            scanned += batch.size();
            applied += store.upsertIfNewer(batch);
            last = batch.getLast().productId();
        }
        return new ProductSearchReadModelResponse.Reindex(scanned, applied);
    }
}
