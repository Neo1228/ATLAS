package com.atlas.catalog.service;

import com.atlas.catalog.dto.response.ProductChangeResponse;
import com.atlas.catalog.dto.response.ProductSearchReadModelResponse;
import java.util.List;

/**
 * 상품 검색 read model(ADR-0168)의 검색, 반영, 재색인. 저장소 후보(PostgreSQL 투영, OpenSearch)는
 * {@code atlas.catalog.search-read-model.store}로 고르고, 후보와 무관하게 같은 version 규칙을 따른다.
 */
public interface ProductSearchService {
    /** limit은 1~20(기본 10)이다. 빈 검색어나 100자 초과 검색어는 {@link IllegalArgumentException}이다. */
    ProductSearchReadModelResponse.Search search(String query, Integer limit);

    /**
     * 변경 이벤트 묶음을 저장소에 반영한다. 한 묶음에서 같은 상품은 가장 높은 version 하나만 남기고, 저장소의
     * version-gated upsert가 이미 반영된 version 이하를 무시한다.
     *
     * @return 실제로 반영된 상품 수. 나머지는 중복이거나 낮은 version이라 무시된 것이다
     */
    int index(List<ProductChangeResponse> changes);

    /**
     * 원본({@code product})을 처음부터 끝까지 읽어 저장소를 다시 채운다. 이벤트 소비와 겹쳐 돌아도 안전하다. 두 경로 모두
     * version이 더 높을 때만 반영하므로, 스캔이 읽은 뒤 바뀐 상품은 이벤트의 새 version이 이기고 스캔의 낡은 값은 무시된다.
     */
    ProductSearchReadModelResponse.Reindex reindex();
}
