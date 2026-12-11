package com.atlas.catalogsearch.persistence.projection;

import java.util.UUID;

/** 검색 결과 한 건. {@code score}는 2 x 이름 n-gram 겹침 + 전체 n-gram 겹침이다(ADR-0109와 같은 정의). */
public record ProductSearchHit(UUID productId, UUID sellerId, UUID primaryCategoryId, String name, String description,
        double score) {
}
