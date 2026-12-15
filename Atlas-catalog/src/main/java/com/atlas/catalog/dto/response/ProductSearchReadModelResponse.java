package com.atlas.catalog.dto.response;

import java.util.List;
import java.util.UUID;

/**
 * 상품 검색 read model(ADR-0168)의 응답 묶음. 검색 결과의 필드 이름은 {@code GET /api/products/search}와 맞춰 같은 부하 스크립트를
 * 쓴다.
 */
public final class ProductSearchReadModelResponse {
    private ProductSearchReadModelResponse() {
    }

    public record Search(List<Item> items) {
    }

    public record Item(UUID productId, UUID sellerId, UUID primaryCategoryId, String name, String description,
            double score) {
    }

    /** 재색인 결과: 원본에서 읽은 상품 수와 실제로 반영된 수. */
    public record Reindex(long scanned, long applied) {
    }
}
