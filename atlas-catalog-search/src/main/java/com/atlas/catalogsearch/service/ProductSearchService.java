package com.atlas.catalogsearch.service;

import com.atlas.catalogsearch.dto.response.ProductSearchResponse;
import com.atlas.catalogsearch.repository.ProductSearchRepository;
import org.springframework.stereotype.Service;

@Service
public class ProductSearchService {
    private static final int DEFAULT_LIMIT = 10;
    private static final int MAX_LIMIT = 20;
    private static final int MAX_QUERY_LENGTH = 100;

    private final ProductSearchRepository store;

    public ProductSearchService(ProductSearchRepository store) {
        this.store = store;
    }

    /** limit은 1~20(기본 10)이다. 빈 검색어나 100자 초과 검색어는 {@link IllegalArgumentException}이다. */
    public ProductSearchResponse search(String query, Integer limit) {
        if (query == null || query.isBlank() || query.length() > MAX_QUERY_LENGTH) {
            throw new IllegalArgumentException("Invalid search query");
        }
        int size = limit == null ? DEFAULT_LIMIT : Math.min(Math.max(limit, 1), MAX_LIMIT);
        return new ProductSearchResponse(store.search(query, size).stream()
                .map(hit -> new ProductSearchResponse.Item(hit.productId(), hit.sellerId(), hit.primaryCategoryId(),
                        hit.name(), hit.description(), hit.score()))
                .toList());
    }
}
