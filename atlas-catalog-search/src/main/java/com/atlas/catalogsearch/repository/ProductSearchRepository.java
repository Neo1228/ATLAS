package com.atlas.catalogsearch.repository;

import com.atlas.catalogsearch.persistence.projection.ProductSearchDocument;
import com.atlas.catalogsearch.persistence.projection.ProductSearchHit;
import java.util.List;

/**
 * 검색 전용 저장소 후보의 공통 계약(ADR-0168). 후보마다 구현이 하나씩 있고 {@code atlas.catalog-search.store}로 고른다.
 * 어느 후보든 같은 version 규칙과 같은 순위 정의를 따라야 비교가 성립한다.
 */
public interface ProductSearchRepository {
    /**
     * version이 이미 저장된 값보다 큰 문서만 반영한다(version-gated upsert). 같은 상품이 한 묶음에 둘 이상 있으면 안 된다.
     *
     * @return 실제로 반영된 문서 수. 나머지는 중복이거나 낮은 version이라 무시된 것이다
     */
    int upsertIfNewer(List<ProductSearchDocument> documents);

    /**
     * 공개 구매 가능(ACTIVE + ONLINE_STORE) 상품을 겹침 점수 내림차순, 이름 n-gram 수 오름차순, product_id 오름차순으로
     * 최대 {@code limit}건 찾는다. 검색어 n-gram 중 40% 이상이 상품명·설명에 있어야 후보다(ADR-0109).
     */
    List<ProductSearchHit> search(String query, int limit);

    long count();
}
