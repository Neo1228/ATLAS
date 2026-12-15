package com.atlas.catalog.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.catalog.model.ProductSalesChannel;
import com.atlas.catalog.model.ProductStatus;
import com.atlas.catalog.persistence.entity.Product;
import com.atlas.catalog.repository.ProductCategoryAssignmentRepository;
import com.atlas.catalog.repository.ProductCategoryRepository;
import com.atlas.catalog.repository.ProductChangeEventRepository;
import com.atlas.catalog.repository.ProductListingProjectionRepository;
import com.atlas.catalog.repository.ProductRepository;
import com.atlas.catalog.repository.SellerRepository;
import com.atlas.catalog.repository.SellerSkuRepository;
import com.atlas.catalog.service.CatalogReadCache;
import com.atlas.inventory.service.InventoryService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Nested;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.never;

class ProductSearchCacheTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private final ProductRepository products = mock(ProductRepository.class);
    private final SellerSkuRepository sellerSkus = mock(SellerSkuRepository.class);
    private final ProductServiceImpl service = new ProductServiceImpl(
            mock(SellerRepository.class), products, mock(ProductCategoryRepository.class),
            mock(ProductCategoryAssignmentRepository.class), sellerSkus, mock(InventoryService.class),
            Clock.fixed(NOW, ZoneOffset.UTC), mock(ProductListingProjectionRepository.class),
            mock(ProductChangeEventRepository.class), new TestTransactionManager());
    private final FakeCache cache = new FakeCache();
    private final UUID sellerId = UUID.randomUUID();
    private final UUID productId = UUID.randomUUID();

    @Test
    void repeatedSearchUsesCachedPageWithoutQueryingProducts() {
        service.setReadCache(cache);
        when(products.searchPublic("shoe", null, null, NOW, 10)).thenReturn(List.of());

        CatalogResponse.ProductListingPage first = service.searchProducts("shoe", null, null, null);
        CatalogResponse.ProductListingPage second = service.searchProducts("shoe", null, null, null);

        assertEquals(first, second);
        verify(products, times(1)).searchPublic("shoe", null, null, NOW, 10);
        assertEquals(1, cache.puts);
    }

    @Test
    void cacheIoRunsOutsideSearchTransactionAndLoaderRunsAsNamedReadOnlyTransaction() {
        service.setReadCache(cache);
        when(products.searchPublic("tx", null, null, NOW, 10)).thenAnswer(invocation -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            assertTrue(TransactionSynchronizationManager.isCurrentTransactionReadOnly());
            assertEquals("com.atlas.catalog.service.impl.ProductServiceImpl.searchProducts",
                    TransactionSynchronizationManager.getCurrentTransactionName());
            return List.of();
        });

        service.searchProducts("tx", null, null, null);

        assertTrue(cache.transactionStates.stream().noneMatch(Boolean::booleanValue));
    }

    @Test
    void productWriteInvalidatesCacheVersion() {
        service.setReadCache(cache);
        Product product = mock(Product.class);
        when(products.findByProductIdAndSellerIdForUpdate(productId, sellerId)).thenReturn(Optional.of(product));
        when(products.saveAndFlush(product)).thenReturn(product);
        when(product.getProductId()).thenReturn(productId);
        when(product.getSellerId()).thenReturn(sellerId);
        when(product.getPrimaryCategoryId()).thenReturn(UUID.randomUUID());
        when(product.getStatus()).thenReturn(ProductStatus.ACTIVE);
        when(product.getChannelAvailability()).thenReturn(Map.of(ProductSalesChannel.ONLINE_STORE, true));

        service.updateStatus(sellerId, productId, ProductStatus.INACTIVE);

        assertEquals(1, cache.invalidations);
    }

    private static final class FakeCache implements CatalogReadCache {
        private final Map<String, CatalogResponse.ProductListingPage> pages = new HashMap<>();
        private final List<Boolean> transactionStates = new ArrayList<>();
        private long version;
        private int puts;
        private int invalidations;

        @Override public long version() {
            transactionStates.add(TransactionSynchronizationManager.isActualTransactionActive());
            return version;
        }
        @Override public Optional<CatalogResponse.ProductListingPage> find(String key) {
            transactionStates.add(TransactionSynchronizationManager.isActualTransactionActive());
            return Optional.ofNullable(pages.get(key));
        }
        @Override public void put(String key, CatalogResponse.ProductListingPage page, Duration ttl) {
            transactionStates.add(TransactionSynchronizationManager.isActualTransactionActive());
            pages.put(key, page);
            puts++;
        }
        @Override public void invalidateAfterCommit() { version++; invalidations++; }
    }

    private static final class TestTransactionManager implements PlatformTransactionManager {
        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            TransactionSynchronizationManager.setActualTransactionActive(true);
            TransactionSynchronizationManager.setCurrentTransactionReadOnly(definition.isReadOnly());
            TransactionSynchronizationManager.setCurrentTransactionName(definition.getName());
            return new SimpleTransactionStatus(true);
        }

        @Override
        public void commit(TransactionStatus status) {
            TransactionSynchronizationManager.clear();
        }

        @Override
        public void rollback(TransactionStatus status) {
            TransactionSynchronizationManager.clear();
        }
    }

    @Nested
    static class ProductSearchSqlVariantTest {

        private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
        private final ProductRepository products = mock(ProductRepository.class);
        private final ProductServiceImpl service = new ProductServiceImpl(
                mock(SellerRepository.class), products, mock(ProductCategoryRepository.class),
                mock(ProductCategoryAssignmentRepository.class), mock(SellerSkuRepository.class),
                mock(InventoryService.class), Clock.fixed(NOW, ZoneOffset.UTC),
                mock(ProductListingProjectionRepository.class), mock(ProductChangeEventRepository.class),
                new TestTransactionManager());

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
}
