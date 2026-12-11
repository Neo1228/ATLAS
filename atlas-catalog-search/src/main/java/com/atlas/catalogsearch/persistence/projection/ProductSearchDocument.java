package com.atlas.catalogsearch.persistence.projection;

import java.util.UUID;

/** read model에 쓰는 상품 한 건. {@code version}이 이미 저장된 값보다 클 때만 반영된다. */
public record ProductSearchDocument(UUID productId, long version, UUID sellerId, UUID primaryCategoryId, String name,
        String description, String status, boolean onlineAvailable) {
}
