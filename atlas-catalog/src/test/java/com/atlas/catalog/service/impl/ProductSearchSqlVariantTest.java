package com.atlas.catalog.service.impl;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.catalog.repository.ProductCategoryAssignmentRepository;
import com.atlas.catalog.repository.ProductCategoryRepository;
import com.atlas.catalog.repository.ProductChangeEventRepository;
import com.atlas.catalog.repository.ProductListingProjectionRepository;
import com.atlas.catalog.repository.ProductRepository;
import com.atlas.catalog.repository.SellerRepository;
import com.atlas.catalog.repository.SellerSkuRepository;
import com.atlas.inventory.service.InventoryService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

class ProductSearchSqlVariantTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private final ProductRepository products = mock(ProductRepository.class);
    private final ProductServiceImpl service = new ProductServiceImpl(
            mock(SellerRepository.class), products, mock(ProductCategoryRepository.class),
            mock(ProductCategoryAssignmentRepository.class), mock(SellerSkuRepository.class),
            mock(InventoryService.class), Clock.fixed(NOW, ZoneOffset.UTC),
            mock(ProductListingProjectionRepository.class), mock(ProductChangeEventRepository.class));

    @Test
    void usesTheCurrentSearchSqlByDefault() {
        when(products.searchPublic("shoe", null, null, NOW, 10)).thenReturn(List.of());

        service.searchProducts("shoe", null, null, null);

        verify(products).searchPublic("shoe", null, null, NOW, 10);
        verify(products, never()).searchPublicKnownStageOneHits(any(), any(), any(), any(), anyInt());
    }

    @Test
    void usesTheKnownStageOneHitsSqlWhenEnabled() {
        service.setStageOneHitsKnown(true);
        when(products.searchPublicKnownStageOneHits("shoe", null, null, NOW, 10)).thenReturn(List.of());

        service.searchProducts("shoe", null, null, null);

        verify(products).searchPublicKnownStageOneHits("shoe", null, null, NOW, 10);
        verify(products, never()).searchPublic(any(), any(), any(), any(), anyInt());
    }
}
