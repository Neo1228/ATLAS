package com.atlas.catalog.service;

import com.atlas.catalog.dto.response.CatalogResponse;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 공개 상품 검색 read path의 cache port. catalog module은 Redis를 모르고,
 * application이 Redis adapter를 제공한다. 구현이 없으면 no-op으로 DB를 그대로 읽는다.
 */
public interface CatalogReadCache {
    /** 상품/SKU 변경 때 증가하는 catalog version. cache key에 넣어 write 직후 stale 응답을 막는다. */
    long version();

    Optional<CatalogResponse.ProductListingPage> find(String key);

    void put(String key, CatalogResponse.ProductListingPage page, Duration ttl);

    default Duration ttl() { return Duration.ofSeconds(30); }

    /**
     * cache miss를 한 loader로 수렴시킨다. 기본 구현은 find→loader→put이고,
     * Redis adapter는 single-flight lease를 덧붙인다.
     */
    default CatalogResponse.ProductListingPage getOrLoad(String key,
            Supplier<CatalogResponse.ProductListingPage> loader) {
        Optional<CatalogResponse.ProductListingPage> cached = find(key);
        if (cached.isPresent()) return cached.get();
        CatalogResponse.ProductListingPage page = loader.get();
        put(key, page, ttl());
        return page;
    }

    /** v2는 현재 세대의 상품 메타데이터만 보관한다. 가격과 SKU는 매 요청 다시 읽는다. */
    default CatalogResponse.ProductListingPage getOrLoadRank(String key, long generation,
            Supplier<CatalogResponse.ProductListingPage> loader) {
        return getOrLoad(key, loader);
    }

    /** 가격 조건은 순위를 바꿀 수 있어 빈 결과조차 저장하지 않는다. */
    default void recordPriceFilterBypass() { }

    /** 현재 transaction이 commit된 뒤 version을 올린다. rollback이면 cache를 건드리지 않는다. */
    void invalidateAfterCommit();

    static CatalogReadCache noop() {
        return new CatalogReadCache() {
            @Override public long version() { return 0L; }
            @Override public Optional<CatalogResponse.ProductListingPage> find(String key) { return Optional.empty(); }
            @Override public void put(String key, CatalogResponse.ProductListingPage page, Duration ttl) { }
            @Override public Duration ttl() { return Duration.ofSeconds(30); }
            @Override public CatalogResponse.ProductListingPage getOrLoad(String key,
                    Supplier<CatalogResponse.ProductListingPage> loader) { return loader.get(); }
            @Override public void invalidateAfterCommit() { }
        };
    }
}
