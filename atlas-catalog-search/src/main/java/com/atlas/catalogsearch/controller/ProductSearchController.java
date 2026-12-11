package com.atlas.catalogsearch.controller;

import com.atlas.catalogsearch.dto.response.ProductSearchResponse;
import com.atlas.catalogsearch.service.ProductSearchService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/products")
public class ProductSearchController {
    private final ProductSearchService search;

    public ProductSearchController(ProductSearchService search) {
        this.search = search;
    }

    @GetMapping("/search")
    public ProductSearchResponse search(@RequestParam("q") String query,
            @RequestParam(name = "limit", required = false) Integer limit) {
        try {
            return search.search(query, limit);
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, exception.getMessage());
        }
    }
}
