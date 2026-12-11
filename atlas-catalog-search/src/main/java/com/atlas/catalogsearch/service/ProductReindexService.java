package com.atlas.catalogsearch.service;

import com.atlas.catalogsearch.persistence.projection.ProductSearchDocument;
import com.atlas.catalogsearch.repository.ProductSearchRepository;
import com.atlas.catalogsearch.repository.ProductSourceScanRepository;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * 원본을 처음부터 끝까지 읽어 검색 저장소를 다시 채운다(ADR-0168). 이벤트 소비와 겹쳐 돌아도 안전하다. 두 경로 모두 version이 더
 * 높을 때만 반영하므로, 스캔이 읽은 뒤 바뀐 상품은 이벤트의 새 version이 이기고 스캔의 낡은 값은 무시된다.
 */
@Service
@ConditionalOnProperty(name = "atlas.catalog-search.source.url")
public class ProductReindexService {
    private static final int SCAN_BATCH = 2000;

    private final ProductSourceScanRepository source;
    private final ProductSearchRepository store;

    public ProductReindexService(ProductSourceScanRepository source, ProductSearchRepository store) {
        this.source = source;
        this.store = store;
    }

    /** @return 원본에서 읽은 상품 수와 실제로 반영된 수 */
    public ReindexResult reindex() {
        long scanned = 0;
        long applied = 0;
        UUID last = null;
        List<ProductSearchDocument> batch;
        while (!(batch = source.scan(last, SCAN_BATCH)).isEmpty()) {
            scanned += batch.size();
            applied += store.upsertIfNewer(batch);
            last = batch.getLast().productId();
        }
        return new ReindexResult(scanned, applied);
    }

    public record ReindexResult(long scanned, long applied) {
    }
}
