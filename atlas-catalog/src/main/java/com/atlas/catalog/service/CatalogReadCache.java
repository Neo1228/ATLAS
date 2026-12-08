package com.atlas.catalog.service;

import com.atlas.catalog.dto.response.CatalogResponse;
import java.time.Duration;
import java.util.Optional;

/**
 * 공개 상품 검색 read path의 cache port. catalog module은 Redis를 모르고,
 * application이 Redis adapter를 제공한다. 구현이 없으면 no-op으로 DB를 그대로 읽는다.
 */
public interface CatalogReadCache {
    /** 상품/SKU 변경 때 증가하는 catalog version. cache key에 넣어 write 직후 stale 응답을 막는다. */
    long version();

    Optional<CatalogResponse.ProductListingPage> find(String key);

    void put(String key, CatalogResponse.ProductListingPage page, Duration ttl);

    default Duration ttl() { return Duration.ofSeconds(2); }

    /** 현재 transaction이 commit된 뒤 version을 올린다. rollback이면 cache를 건드리지 않는다. */
    void invalidateAfterCommit();

    static CatalogReadCache noop() {
        return new CatalogReadCache() {
            @Override public long version() { return 0L; }
            @Override public Optional<CatalogResponse.ProductListingPage> find(String key) { return Optional.empty(); }
            @Override public void put(String key, CatalogResponse.ProductListingPage page, Duration ttl) { }
            @Override public Duration ttl() { return Duration.ofSeconds(2); }
            @Override public void invalidateAfterCommit() { }
        };
    }
}
