package com.atlas.catalog.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.catalog.model.ProductSalesChannel;
import com.atlas.catalog.model.ProductStatus;
import com.atlas.catalog.persistence.entity.Product;
import com.atlas.catalog.persistence.entity.SellerSku;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Nested;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class ProductSearchCacheTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private final Clock clock = mock(Clock.class);
    private final ProductRepository products = mock(ProductRepository.class);
    private final SellerSkuRepository sellerSkus = mock(SellerSkuRepository.class);
    private final ProductServiceImpl service = new ProductServiceImpl(
            mock(SellerRepository.class), products, mock(ProductCategoryRepository.class),
            mock(ProductCategoryAssignmentRepository.class), sellerSkus, mock(InventoryService.class),
            clock, mock(ProductListingProjectionRepository.class),
            mock(ProductChangeEventRepository.class), new TestTransactionManager());
    private final FakeCache cache = new FakeCache();
    private final UUID sellerId = UUID.randomUUID();
    private final UUID productId = UUID.randomUUID();

    @BeforeEach
    void setup() {
        when(clock.instant()).thenReturn(NOW);
    }

    @Test
    void baselineRetainsEmptyRangeWhileUncachedOracleAdmitsProductAtStart() {
        // 양성 대조: 동일 상품·버전에서 A와 O가 실제로 갈라지지 않으면 경계 시험이 아니다.
        service.setReadCache(cache);
        Instant start = NOW.plusNanos(1000);
        Product item = product();
        SellerSku sku = new SellerSku(sellerId, productId, "a", 12_000, NOW);
        sku.setSalePrice(9_000, start, start.plusSeconds(60));
        when(sellerSkus.findAllByProductIdIn(List.of(productId))).thenReturn(List.of(sku));
        when(products.searchPublic("shoe", null, 10_000L, NOW, 5)).thenReturn(List.of());
        when(products.searchPublic("shoe", null, 10_000L, start, 5)).thenReturn(List.of(item));

        assertTrue(service.searchProducts("shoe", null, 10_000L, 5).items().isEmpty());
        when(clock.instant()).thenReturn(start);
        assertTrue(service.searchProducts("shoe", null, 10_000L, 5).items().isEmpty());
        service.setReadCache(CatalogReadCache.noop());
        assertEquals(productId, service.searchProducts("shoe", null, 10_000L, 5).items()
                .getFirst().product().productId());
    }

    @Test
    void emptyRangeBeforeSaleCannotHideEntryAndExitEvenWithoutACatalogWrite() {
        service.setSaleFreshness(true);
        service.setReadCache(cache);
        Instant start = NOW.plusNanos(1000);
        Instant end = start.plusSeconds(60);
        Product item = product();
        SellerSku sku = new SellerSku(sellerId, productId, "a", 12_000L, NOW);
        sku.setSalePrice(9_000L, start, end);
        when(sellerSkus.findAllByProductIdIn(List.of(productId))).thenReturn(List.of(sku));
        when(products.searchPublic("shoe", null, 10_000L, NOW, 5)).thenReturn(List.of());
        when(products.searchPublic("shoe", null, 10_000L, start, 5)).thenReturn(List.of(item));
        when(products.searchPublic("shoe", null, 10_000L, end, 5)).thenReturn(List.of());

        assertTrue(service.searchProducts("shoe", null, 10_000L, 5).items().isEmpty());
        assertTrue(service.searchProducts("shoe", null, 10_000L, 5).items().isEmpty());
        when(clock.instant()).thenReturn(start);
        assertEquals(9_000L, service.searchProducts("shoe", null, 10_000L, 5).items()
                .getFirst().variants().getFirst().effectivePriceWon());
        when(clock.instant()).thenReturn(end);
        assertTrue(service.searchProducts("shoe", null, 10_000L, 5).items().isEmpty());
        service.searchProducts("shoe", 0L, null, 5);
        assertTrue(cache.transactionStates.isEmpty(), "zero is a real price condition; no version lookup");
    }

    @Test
    void rankHitUsesOneBatchAtEachBoundaryAndNeverStoresVariants() {
        service.setSaleFreshness(true);
        service.setReadCache(cache);
        Instant start = NOW.plusNanos(1000);
        Instant end = start.plusSeconds(60);
        Product item = product();
        SellerSku a = new SellerSku(sellerId, productId, "a", 12_000L, NOW);
        a.setSalePrice(9_000L, start, end);
        SellerSku b = new SellerSku(sellerId, productId, "b", 15_000L, NOW);
        when(products.searchPublic("shoe", null, null, NOW, 5)).thenReturn(List.of(item));
        when(sellerSkus.findAllByProductIdIn(List.of(productId))).thenReturn(List.of(b, a));

        for (Instant at : List.of(NOW, start, end.minusNanos(1000), end, end.plusNanos(1000))) {
            when(clock.instant()).thenReturn(at);
            List<CatalogResponse.SellerSku> variants = service.searchProducts("shoe", null, null, 5)
                    .items().getFirst().variants();
            assertEquals(List.of("a", "b"), variants.stream().map(CatalogResponse.SellerSku::skuId).toList());
            assertEquals(a.effectivePriceAt(at), variants.getFirst().effectivePriceWon());
            assertEquals(15_000L, variants.getLast().effectivePriceWon());
        }
        verify(products, times(1)).searchPublic(any(), any(), any(), any(), anyInt());
        verify(sellerSkus, times(5)).findAllByProductIdIn(List.of(productId));
        assertEquals(1, cache.puts);
        assertTrue(cache.pages.keySet().iterator().next().startsWith("catalog:search:v2:1:"));
        assertTrue(cache.pages.values().iterator().next().items().getFirst().variants().isEmpty());
        assertTrue(cache.transactionStates.stream().noneMatch(Boolean::booleanValue));
    }

    @Test
    void missingGenerationBypassesAllEntryReadsAndWrites() {
        service.setSaleFreshness(true);
        service.setReadCache(cache);
        cache.version = 0;
        service.searchProducts("shoe", null, null, 5);
        service.searchProducts("shoe", null, null, 5);
        verify(products, times(2)).searchPublic("shoe", null, null, NOW, 5);
        assertEquals(List.of(false, false), cache.transactionStates);
        assertEquals(0, cache.puts);
    }

    @Test
    void mismatchedSellerInCachedRankTriggersOnlyOneUncachedRefresh() {
        service.setReadCache(cache);
        service.setSaleFreshness(true);
        Product item = product();
        SellerSku sku = new SellerSku(sellerId, productId, "a", 12_000L, NOW);
        when(products.searchPublic("shoe", null, null, NOW, 5)).thenReturn(List.of(item));
        when(sellerSkus.findAllByProductIdIn(List.of(productId))).thenReturn(List.of(sku));
        CatalogResponse.ProductListingPage correct = service.searchProducts("shoe", null, null, 5);
        CatalogResponse.Product stale = new CatalogResponse.Product(productId, UUID.randomUUID(), "wrong", null);
        cache.pages.replaceAll((key, value) -> new CatalogResponse.ProductListingPage(
                List.of(new CatalogResponse.ProductListing(stale, List.of())), null));

        assertEquals(correct, service.searchProducts("shoe", null, null, 5));
        verify(products, times(2)).searchPublic("shoe", null, null, NOW, 5);
        assertEquals(1, cache.puts);
    }

    private Product product() {
        Product item = mock(Product.class);
        when(item.getProductId()).thenReturn(productId);
        when(item.getSellerId()).thenReturn(sellerId);
        when(item.getPrimaryCategoryId()).thenReturn(UUID.randomUUID());
        when(item.getName()).thenReturn("shoe");
        when(item.getStatus()).thenReturn(ProductStatus.ACTIVE);
        return item;
    }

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
            assertEquals(ProductServiceImpl.class.getName() + ".searchProducts",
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
        private long version = 1L;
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
    class ProductSearchSqlVariantTest {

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
