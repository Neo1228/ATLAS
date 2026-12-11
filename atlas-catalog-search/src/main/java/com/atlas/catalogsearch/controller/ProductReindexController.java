package com.atlas.catalogsearch.controller;

import com.atlas.catalogsearch.service.ProductReindexService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 원본 전체 스캔 재색인을 시작한다. 실험·운영자 전용이며 원본 DB 접속 설정이 있을 때만 켜진다. 외부에 노출하지 않는다. */
@RestController
@RequestMapping("/internal/reindex")
@ConditionalOnProperty(name = "atlas.catalog-search.source.url")
public class ProductReindexController {
    private final ProductReindexService reindex;

    public ProductReindexController(ProductReindexService reindex) {
        this.reindex = reindex;
    }

    @PostMapping("/scan")
    public ProductReindexService.ReindexResult scan() {
        return reindex.reindex();
    }
}
