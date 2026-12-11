package com.atlas.catalogsearch.dto.response;

import java.util.List;
import java.util.UUID;

/** 검색 결과. 필드 이름은 atlas-application의 {@code GET /api/products/search}와 맞춰 같은 부하 스크립트를 쓴다. */
public record ProductSearchResponse(List<Item> items) {
    public record Item(UUID productId, UUID sellerId, UUID primaryCategoryId, String name, String description,
            double score) {
    }
}
