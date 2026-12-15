package com.atlas.application.controller.catalog;

import com.atlas.catalog.dto.response.ProductSearchReadModelResponse;
import com.atlas.catalog.service.ProductSearchService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 상품 검색 read model의 검색 API와 재색인 트리거(ADR-0168). {@code atlas.catalog.search-read-model.enabled=true}인 JVM에서만
 * 열리고, 원본 DB를 읽는 {@code GET /api/products/search}와 경로가 겹치지 않도록 {@code /api/read-model} 아래에 둔다.
 * 검색은 공개 조회라 인증이 없고, 재색인은 서비스 토큰으로만 열린다(운영자·실험 전용, 외부에 노출하지 않는다).
 */
@RestController
@ConditionalOnProperty(name = "atlas.catalog.search-read-model.enabled", havingValue = "true")
public class ProductSearchReadModelController {
    private final ProductSearchService search;

    public ProductSearchReadModelController(ProductSearchService search) {
        this.search = search;
    }

    @GetMapping("/api/read-model/products/search")
    public ProductSearchReadModelResponse.Search search(@RequestParam("q") String query,
            @RequestParam(name = "limit", required = false) Integer limit) {
        try {
            return search.search(query, limit);
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, exception.getMessage());
        }
    }

    @PostMapping("/api/internal/read-model/products/reindex")
    public ProductSearchReadModelResponse.Reindex reindex() {
        return search.reindex();
    }
}
