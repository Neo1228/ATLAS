package com.atlas.catalog.service.impl;

import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.exception.CatalogException;
import com.atlas.catalog.exception.CatalogException.Code;
import com.atlas.catalog.persistence.entity.Product;
import com.atlas.catalog.persistence.entity.ProductCategoryAssignment;
import com.atlas.catalog.persistence.entity.ProductCategory;
import com.atlas.catalog.persistence.entity.SellerSku;
import com.atlas.catalog.persistence.projection.CatalogProjections.ProductListingRow;
import com.atlas.catalog.repository.ProductCategoryRepository;
import com.atlas.catalog.repository.ProductCategoryAssignmentRepository;
import com.atlas.catalog.repository.ProductChangeEventRepository;
import com.atlas.catalog.repository.ProductListingProjectionRepository;
import com.atlas.catalog.repository.ProductRepository;
import com.atlas.catalog.repository.SellerRepository;
import com.atlas.catalog.repository.SellerSkuRepository;
import com.atlas.catalog.service.CatalogReadCache;
import com.atlas.catalog.service.ProductInventoryPoolOutboxService;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.model.ProductSalesChannel;
import com.atlas.catalog.model.ProductStatus;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ProductServiceImpl implements ProductService {
    private static final int DEFAULT_PAGE_SIZE = 10;
    private static final int MAX_PAGE_SIZE = 100;
    private static final int DEFAULT_SEARCH_LIMIT = 10;
    private static final int MAX_SEARCH_LIMIT = 20;
    private static final int MAX_SEARCH_QUERY_LENGTH = 100;
    private static final String SEARCH_TRANSACTION_NAME = ProductServiceImpl.class.getName() + ".searchProducts";
    private final SellerRepository sellers;
    private final ProductRepository products;
    private final ProductCategoryRepository categories;
    private final ProductCategoryAssignmentRepository categoryAssignments;
    private final SellerSkuRepository sellerSkus;
    private final ProductInventoryPoolOutboxService inventoryPoolOutbox;
    private final TransactionTemplate writeTransactions;
    private final Clock clock;
    private final ProductListingProjectionRepository listingProjections;
    private final ProductChangeEventRepository changeEvents;
    private final TransactionTemplate searchTransactions;
    private final TransactionTemplate priceFilteredTransactions;
    private CatalogReadCache readCache = CatalogReadCache.noop();
    private boolean stageOneHitsKnown;
    private boolean saleFreshness;

    public ProductServiceImpl(SellerRepository sellers, ProductRepository products,
            ProductCategoryRepository categories, ProductCategoryAssignmentRepository categoryAssignments,
            SellerSkuRepository sellerSkus, ProductInventoryPoolOutboxService inventoryPoolOutbox, Clock clock,
            ProductListingProjectionRepository listingProjections, ProductChangeEventRepository changeEvents,
            PlatformTransactionManager transactionManager) {
        this.sellers = sellers;
        this.products = products;
        this.categories = categories;
        this.categoryAssignments = categoryAssignments;
        this.sellerSkus = sellerSkus;
        this.inventoryPoolOutbox = Objects.requireNonNull(inventoryPoolOutbox);
        this.clock = clock;
        this.listingProjections = listingProjections;
        this.changeEvents = changeEvents;
        this.writeTransactions = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setReadOnly(true);
        template.setName(SEARCH_TRANSACTION_NAME);
        this.searchTransactions = template;
        // 가격 필터 SQL과 SKU 응답 SQL 사이의 취소·변경도 한 스냅샷으로 읽는다.
        this.priceFilteredTransactions = new TransactionTemplate(transactionManager, template);
        this.priceFilteredTransactions.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    @Autowired(required = false)
    void setReadCache(CatalogReadCache readCache) {
        this.readCache = readCache == null ? CatalogReadCache.noop() : readCache;
    }

    @Autowired
    void setSaleFreshness(@Value("${atlas.catalog.search.sale-freshness:false}") boolean enabled) {
        this.saleFreshness = enabled;
    }

    /** 검색 SQL 변형 선택(EXP-190, #1259). 기본 꺼짐이면 {@code searchPublic}을 그대로 쓴다. */
    @Autowired(required = false)
    void setStageOneHitsKnown(@Value("${atlas.catalog.search.stage-one-hits-known:false}") boolean stageOneHitsKnown) {
        this.stageOneHitsKnown = stageOneHitsKnown;
    }

    @Override
    @Transactional
    public CatalogResponse.Product createProduct(UUID sellerId, ProductRequest.CreateProduct request) {
        if (sellerId == null || request == null || request.name() == null || request.name().isBlank()) {
            throw new CatalogException(Code.INVALID_REQUEST, "Invalid product configuration");
        }
        if (!sellers.existsById(sellerId)) throw new CatalogException(Code.NOT_FOUND, "Unknown seller: " + sellerId);
        List<UUID> categoryIds = resolveCategoryIds(sellerId, request.categoryIds(), true);
        Product product = products.saveAndFlush(new Product(sellerId, categoryIds.getFirst(), request.name(), request.description()));
        List<UUID> additionalCategoryIds = categoryIds.subList(1, categoryIds.size());
        categoryAssignments.saveAll(toAssignments(sellerId, product.getProductId(), additionalCategoryIds));
        // JdbcTemplate 투영 갱신이 방금 저장한 category_assignment를 보도록 JPA flush를 먼저 끝낸다.
        categoryAssignments.flush();
        // 목록 읽기 모델을 같은 트랜잭션에서 갱신한다. 별도 배치로 미루면 목록이
        // 신규 상품을 놓치는 창이 생긴다.
        listingProjections.refresh(product.getProductId(), clock.instant());
        changeEvents.record(product.getProductId(), clock.instant());
        readCache.invalidateAfterCommit();
        return toResponse(product, additionalCategoryIds, product.getChannelAvailability().entrySet().stream()
                .filter(Map.Entry::getValue).map(Map.Entry::getKey).sorted().toList());
    }

    @Override
    @Transactional
    public CatalogResponse.Product updateProductCategories(UUID sellerId, UUID productId, List<UUID> categoryIds) {
        if (sellerId == null || productId == null) {
            throw new CatalogException(Code.INVALID_REQUEST, "Invalid product category assignment");
        }
        Product product = requireOwnedProduct(sellerId, productId);
        List<UUID> resolvedCategoryIds = resolveCategoryIds(sellerId, categoryIds, false);
        UUID primaryCategoryId = resolvedCategoryIds.contains(product.getPrimaryCategoryId())
                ? product.getPrimaryCategoryId() : resolvedCategoryIds.getFirst();
        product.assignPrimaryCategory(primaryCategoryId);
        products.saveAndFlush(product);
        List<UUID> additionalCategoryIds = resolvedCategoryIds.stream()
                .filter(categoryId -> !categoryId.equals(primaryCategoryId)).toList();
        categoryAssignments.deleteAllBySellerIdAndProductId(sellerId, productId);
        categoryAssignments.saveAll(toAssignments(sellerId, productId, additionalCategoryIds));
        categoryAssignments.flush();
        listingProjections.refresh(productId, clock.instant());
        // 검색 read model 문서의 primaryCategoryId도 바뀐다. 상태·채널 변경과 같은 outbox 계약을 쓴다.
        changeEvents.record(productId, clock.instant());
        readCache.invalidateAfterCommit();
        return toResponse(product, additionalCategoryIds, product.getChannelAvailability().entrySet().stream()
                .filter(Map.Entry::getValue).map(Map.Entry::getKey).sorted().toList());
    }

    @Override
    @Transactional
    public CatalogResponse.Product updateStatus(UUID sellerId, UUID productId, ProductStatus status) {
        if (sellerId == null || productId == null || status == null)
            throw new CatalogException(Code.INVALID_REQUEST, "Invalid product status update");
        Product product = requireOwnedProduct(sellerId, productId);
        product.updateStatus(status);
        // @ElementCollection 은 flush 시점에 반영된다. 투영 갱신이 원본을 읽으므로
        // 먼저 flush 해야 방금 바꾼 값이 투영에 들어간다(측정으로 확인한 버그).
        Product saved = products.saveAndFlush(product);
        listingProjections.refresh(productId, clock.instant());
        // 검색 read model 동기화용 outbox. 상태·채널 노출이 검색 결과에 영향을 주는 변경이다(ADR-0168).
        changeEvents.record(productId, clock.instant());
        readCache.invalidateAfterCommit();
        return toResponse(saved);
    }

    @Override
    @Transactional
    public CatalogResponse.Product updateChannelAvailability(UUID sellerId, UUID productId, ProductSalesChannel channel,
            boolean available) {
        if (sellerId == null || productId == null || channel == null)
            throw new CatalogException(Code.INVALID_REQUEST, "Invalid product channel availability update");
        Product product = requireOwnedProduct(sellerId, productId);
        product.updateChannelAvailability(channel, available);
        // @ElementCollection 은 flush 시점에 반영된다. 투영 갱신이 원본을 읽으므로
        // 먼저 flush 해야 방금 바꾼 채널 상태가 투영에 들어간다.
        Product saved = products.saveAndFlush(product);
        listingProjections.refresh(productId, clock.instant());
        // 검색 read model 동기화용 outbox. 상태·채널 노출이 검색 결과에 영향을 주는 변경이다(ADR-0168).
        changeEvents.record(productId, clock.instant());
        readCache.invalidateAfterCommit();
        return toResponse(saved);
    }


    /**
     * SKU 행과 pool 생성 outbox 행을 한 catalog transaction 에 넣는다. inventory 호출은 이 transaction 에 없다.
     * commit 뒤 곧바로 outbox 행을 처리하므로 호출자는 반환 직후 pool 을 본다. 처리가 실패하면 행이 PENDING 으로
     * 남아 worker 가 lease 와 backoff 로 재시도한다. afterCommit 훅은 이미 끝난 transaction 에 참여해 inventory
     * 쓰기가 commit 되지 않으므로 쓰지 않고, transaction 이 끝난 뒤의 별도 단계로 실행한다.
     */
    @Override
    public CatalogResponse.SellerSku registerSku(UUID sellerId, UUID productId, ProductRequest.RegisterSellerSku request) {
        CatalogResponse.SellerSku registered = writeTransactions.execute(status -> {
            if (sellerId == null || productId == null || request == null || request.skuId() == null
                    || request.skuId().isBlank() || request.skuId().length() > 128
                    || request.priceWon() <= 0 || request.initialStock() < 0)
                throw new CatalogException(Code.INVALID_REQUEST, "Invalid seller SKU configuration");
            Product product = products.findById(productId).filter(candidate -> candidate.getSellerId().equals(sellerId))
                    .orElseThrow(() -> new CatalogException(Code.NOT_FOUND, "Unknown seller product: " + productId));
            if (sellerSkus.findBySellerIdAndSkuId(sellerId, request.skuId()).isPresent()) {
                throw new CatalogException(Code.CONFLICT, "Seller SKU is already registered");
            }
            SellerSku sku = sellerSkus.saveAndFlush(new SellerSku(sellerId, productId, request.skuId(),
                    request.priceWon(), clock.instant()));
            inventoryPoolOutbox.enqueue(sellerId, request.skuId(), request.initialStock(), clock.instant());
            readCache.invalidateAfterCommit();
            return toResponse(product, sku, clock.instant());
        });
        inventoryPoolOutbox.processNow(sellerId, request.skuId());
        return registered;
    }

    @Override
    @Transactional
    public CatalogResponse.SellerSku updateSkuPrice(UUID sellerId, UUID productId, String skuId, long priceWon) {
        if (sellerId == null || productId == null || skuId == null || skuId.isBlank() || priceWon <= 0) {
            throw new CatalogException(Code.INVALID_REQUEST, "Invalid seller SKU price update");
        }
        Product product = requireOwnedProduct(sellerId, productId);
        SellerSku sku = requireOwnedSku(sellerId, productId, skuId);
        if (sku.getSalePriceWon() != null && sku.getSalePriceWon() >= priceWon) {
            throw new CatalogException(Code.INVALID_REQUEST, "Regular price must exceed the sale price");
        }
        sku.updatePrice(priceWon);
        CatalogResponse.SellerSku response = toResponse(product, sellerSkus.save(sku), clock.instant());
        readCache.invalidateAfterCommit();
        return response;
    }

    @Override
    @Transactional
    public CatalogResponse.SellerSku setSkuSalePrice(UUID sellerId, UUID productId, String skuId, long salePriceWon,
            Instant startsAt, Instant endsAt) {
        if (sellerId == null || productId == null || skuId == null || skuId.isBlank() || salePriceWon <= 0
                || startsAt == null || endsAt == null || !startsAt.isBefore(endsAt)) {
            throw new CatalogException(Code.INVALID_REQUEST, "Invalid SKU sale price window");
        }
        Product product = requireOwnedProduct(sellerId, productId);
        SellerSku sku = requireOwnedSku(sellerId, productId, skuId);
        if (salePriceWon >= sku.getPriceWon()) {
            throw new CatalogException(Code.INVALID_REQUEST, "Sale price must be below regular price");
        }
        sku.setSalePrice(salePriceWon, startsAt, endsAt);
        CatalogResponse.SellerSku response = toResponse(product, sellerSkus.save(sku), clock.instant());
        readCache.invalidateAfterCommit();
        return response;
    }

    @Override
    @Transactional
    public CatalogResponse.SellerSku clearSkuSalePrice(UUID sellerId, UUID productId, String skuId) {
        if (sellerId == null || productId == null || skuId == null || skuId.isBlank()) {
            throw new CatalogException(Code.INVALID_REQUEST, "Invalid SKU sale price cancellation");
        }
        Product product = requireOwnedProduct(sellerId, productId);
        SellerSku sku = requireOwnedSku(sellerId, productId, skuId);
        sku.clearSalePrice();
        CatalogResponse.SellerSku response = toResponse(product, sellerSkus.save(sku), clock.instant());
        readCache.invalidateAfterCommit();
        return response;
    }

    /**
     * 목록 조회는 하나의 커넥션을 페이지 조립 전체에 재사용합니다.
     *
     * <p>{@code readOnly} 트랜잭션을 걸지 않으면 쿼리 4개(목록·SKU·채널·카테고리)가
     * 각각 커넥션을 빌리고 반납합니다. 실측(160 VU, 20초 창)에서 HTTP 요청 1건당
     * 커넥션 획득 횟수가 <b>3.09회(트랜잭션 있음) 대비 6.43회(없음)</b> 였습니다.
     * 획득 1회마다 풀 대기가 붙으므로 요청당 대기가 약 2배가 됩니다.
     *
     * <p>앞서 "유휴 커넥션 비율"을 근거로 이 트랜잭션을 제거한 적이 있는데,
     * 그 지표는 대리 지표였습니다. 유휴 비율은 62%에서 28%로 줄었지만 커넥션 획득
     * 횟수가 2배가 되어 실제 비용은 늘었습니다. 커넥션 비용은 점유율이 아니라
     * <b>획득 횟수 x 대기 시간</b>으로 판단해야 합니다.
     *
     * <p>쿼리 사이에 앱 매핑이 끼어 커넥션이 유휴로 보이지만, 그 유휴를 없애려고
     * 트랜잭션을 빼면 획득 횟수가 늘어 손해입니다. 한 번 빌려 여러 쿼리에 쓰는 편이
     * 여러 번 빌리는 것보다 쌉니다.
     */
    @Override
    @Transactional(readOnly = true)
    public CatalogResponse.ProductListingPage listProductsPage(UUID sellerId, UUID categoryId, String query,
            Integer requestedLimit, String cursor) {
        return listProductsPage(sellerId, categoryId, query, null, null, requestedLimit, cursor);
    }

    @Override
    @Transactional(readOnly = true)
    public CatalogResponse.ProductListingPage listProductsPage(UUID sellerId, UUID categoryId, String query,
            Long minPriceWon, Long maxPriceWon, Integer requestedLimit, String cursor) {
        return listProductsPageInternal(
                sellerId, categoryId, query, minPriceWon, maxPriceWon, requestedLimit, cursor, false);
    }

    @Override
    @Transactional(readOnly = true)
    public CatalogResponse.ProductListingPage listSellerProductsPage(UUID sellerId, UUID categoryId, String query,
            Integer requestedLimit, String cursor) {
        if (sellerId == null) throw new CatalogException(Code.INVALID_REQUEST, "Seller ID required");
        return listProductsPageInternal(sellerId, categoryId, query, null, null, requestedLimit, cursor, true);
    }

    private CatalogResponse.ProductListingPage listProductsPageInternal(
            UUID sellerId, UUID categoryId, String query, Long minPriceWon, Long maxPriceWon,
            Integer requestedLimit, String cursor, boolean managementScope) {
        ListingCursor position = decodeCursor(cursor);
        int limit = requestedLimit == null ? DEFAULT_PAGE_SIZE : requestedLimit;
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw new CatalogException(Code.INVALID_REQUEST, "Product page limit is out of range");
        }
        if (minPriceWon != null && minPriceWon < 0 || maxPriceWon != null && maxPriceWon < 0
                || minPriceWon != null && maxPriceWon != null && minPriceWon > maxPriceWon) {
            throw new CatalogException(Code.INVALID_REQUEST, "Invalid product price range");
        }
        Instant asOf = clock.instant().truncatedTo(ChronoUnit.MICROS);
        String keyword = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (categoryId != null && sellerId == null) {
            throw new CatalogException(Code.INVALID_REQUEST, "Category filter requires seller scope");
        }
        if (position != null && position.version() < 4 && position.categoryFiltered()) {
            throw new CatalogException(Code.INVALID_REQUEST, "Legacy category cursor is not supported");
        }
        if (position != null && (!Objects.equals(position.filterSellerId(), sellerId)
                || position.version() >= 3 && position.managementScope() != managementScope
                || !position.keyword().equals(keyword) || !Objects.equals(position.categoryId(), categoryId)
                || position.categoryFiltered() != (categoryId != null)
                || !Objects.equals(position.minPriceWon(), minPriceWon)
                || !Objects.equals(position.maxPriceWon(), maxPriceWon))) {
            throw new CatalogException(Code.INVALID_REQUEST, "Invalid product cursor");
        }
        if (sellerId != null && !sellers.existsById(sellerId)) {
            throw new CatalogException(Code.NOT_FOUND, "Unknown seller: " + sellerId);
        }
        if (categoryId != null) requireOwnedCategory(sellerId, categoryId);
        UUID cursorSeller = position == null ? null : position.positionSellerId();
        UUID cursorProduct = position == null ? null : position.productId();
        if (sellerId != null && cursorSeller != null && !sellerId.equals(cursorSeller)) {
            throw new CatalogException(Code.INVALID_REQUEST, "Invalid product cursor");
        }
        List<Product> fetched = managementScope
                ? products.findListingPageByScope(sellerId, categoryId, keyword,
                        cursorSeller, cursorProduct, limit + 1, minPriceWon, maxPriceWon, asOf, true)
                : products.findListingPage(sellerId, categoryId, keyword, cursorSeller, cursorProduct, limit + 1,
                        minPriceWon, maxPriceWon, asOf);
        boolean hasMore = fetched.size() > limit;
        List<Product> page = fetched.stream().limit(limit).toList();
        if (page.isEmpty()) return new CatalogResponse.ProductListingPage(List.of(), null);
        List<CatalogResponse.ProductListing> items = toListings(page, asOf);
        String nextCursor = null;
        if (hasMore) {
            Product last = page.getLast();
            nextCursor = encodeCursor(sellerId, categoryId, keyword, minPriceWon, maxPriceWon,
                    last.getSellerId(), last.getProductId(), managementScope);
        }
        return new CatalogResponse.ProductListingPage(items, nextCursor);
    }

    /**
     * 공개 상품 관련도 검색(EXP-120, ADR-0109). 상품명·설명의 한글 2-gram과 영숫자 3-gram 겹침으로 순위를 매긴다.
     * 목록 API의 커서 페이지와 달리 상위 {@code limit}건만 돌려준다(관련도 순서는 커서로 이어 받을 안정 키가 없다).
     */
    @Override
    public CatalogResponse.ProductListingPage searchProducts(String query, Long minPriceWon, Long maxPriceWon,
            Integer requestedLimit) {
        String text = query == null ? "" : query.strip();
        if (text.isEmpty() || text.length() > MAX_SEARCH_QUERY_LENGTH) {
            throw new CatalogException(Code.INVALID_REQUEST, "Search query must be 1-" + MAX_SEARCH_QUERY_LENGTH
                    + " characters");
        }
        int limit = requestedLimit == null ? DEFAULT_SEARCH_LIMIT : requestedLimit;
        if (limit < 1 || limit > MAX_SEARCH_LIMIT) {
            throw new CatalogException(Code.INVALID_REQUEST, "Search limit is out of range");
        }
        if (minPriceWon != null && minPriceWon < 0 || maxPriceWon != null && maxPriceWon < 0
                || minPriceWon != null && maxPriceWon != null && minPriceWon > maxPriceWon) {
            throw new CatalogException(Code.INVALID_REQUEST, "Invalid product price range");
        }
        if (saleFreshness && (minPriceWon != null || maxPriceWon != null)) {
            readCache.recordPriceFilterBypass();
            return searchInTransaction(text, minPriceWon, maxPriceWon, limit);
        }
        if (saleFreshness && TransactionSynchronizationManager.isActualTransactionActive()) {
            // 외부 쓰기 트랜잭션 안에서 보이는 미커밋 상품을 공유하지 않는다.
            return searchInTransaction(text, null, null, limit);
        }
        long version = readCache.version();
        if (version <= 0) return searchInTransaction(text, minPriceWon, maxPriceWon, limit);
        String queryKey = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(text.getBytes(StandardCharsets.UTF_8));
        if (!saleFreshness) {
            String key = "catalog:search:v1:" + version + ":" + queryKey + ":" + minPriceWon
                    + ":" + maxPriceWon + ":" + limit;
            return readCache.getOrLoad(key, () -> searchInTransaction(text, minPriceWon, maxPriceWon, limit));
        }
        // 가격을 조건으로 쓰지 않는 검색만 순위가 가격과 독립적이다. Redis 대기 중 DB 연결을 보유하지 않는다.
        String key = "catalog:search:v2:" + version + ":" + queryKey + ":" + limit;
        CatalogResponse.ProductListingPage rank = readCache.getOrLoadRank(key, version,
                () -> searchTransactions.execute(status -> {
                    List<Product> ranked = searchRows(text, null, null, pricingInstant(), limit);
                    return new CatalogResponse.ProductListingPage(listingMetadata(ranked), null);
                }));
        if (rank.items().isEmpty() && rank.nextCursor() == null) return rank;
        if (rank.nextCursor() == null && rank.items().size() <= limit) {
            Optional<List<CatalogResponse.ProductListing>> refreshed = searchTransactions.execute(
                    status -> attachVariants(rank.items(), pricingInstant(), true));
            if (refreshed.isPresent()) return new CatalogResponse.ProductListingPage(refreshed.get(), null);
        }
        // 식별자가 맞지 않거나 SKU가 없는 상품은 원문 조회 한 번으로 판정한다. 재귀·재적재하지 않는다.
        return searchInTransaction(text, null, null, limit);
    }

    private Instant pricingInstant() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private List<Product> searchRows(String text, Long minPriceWon, Long maxPriceWon, Instant asOf, int limit) {
        return stageOneHitsKnown
                ? products.searchPublicKnownStageOneHits(text, minPriceWon, maxPriceWon, asOf, limit)
                : products.searchPublic(text, minPriceWon, maxPriceWon, asOf, limit);
    }

    private CatalogResponse.ProductListingPage searchInTransaction(String text, Long minPriceWon,
            Long maxPriceWon, int limit) {
        TransactionTemplate reads = saleFreshness && (minPriceWon != null || maxPriceWon != null)
                ? priceFilteredTransactions : searchTransactions;
        return reads.execute(status -> {
            Instant asOf = pricingInstant();
            List<Product> ranked = searchRows(text, minPriceWon, maxPriceWon, asOf, limit);
            return new CatalogResponse.ProductListingPage(
                    ranked.isEmpty() ? List.of() : toListings(ranked, asOf), null);
        });
    }

    private List<CatalogResponse.ProductListing> toListings(List<Product> page, Instant asOf) {
        return attachVariants(listingMetadata(page), asOf, false).orElseThrow(
                () -> new IllegalStateException("Catalog SKU does not belong to the listed product"));
    }

    private List<CatalogResponse.ProductListing> listingMetadata(List<Product> page) {
        if (page.isEmpty()) return List.of();
        List<UUID> productIds = page.stream().map(Product::getProductId).toList();
        // 채널·카테고리는 읽기 모델에서 한 번에 읽는다. 원본 3개 테이블을 다시 읽으면
        // buffer 1,132, 이 투영을 쓰면 103 이다(로컬 2M 상품 실측, 이슈 #389).
        // 목록은 준실시간이면 충분하고, 상세·주문 가능 판정은 원본을 계속 본다.
        Map<UUID, List<ProductSalesChannel>> availableChannelsByProductId = new HashMap<>();
        Map<UUID, List<UUID>> categoryIdsByProductId = new HashMap<>();
        for (ProductListingRow row : listingProjections.findPage(productIds)) {
            // 응답 계약은 enum 선언 순서(ONLINE_STORE, CAMPAIGN)를 따른다.
            // 투영에는 이름순으로 저장되므로, 노출 순서를 enum 순서로 맞춘다.
            availableChannelsByProductId.put(row.productId(),
                    row.channels().stream().map(ProductSalesChannel::valueOf)
                            .sorted().toList());
            categoryIdsByProductId.put(row.productId(), row.categories());
        }
        return page.stream().map(product -> new CatalogResponse.ProductListing(
                toResponse(product, categoryIdsByProductId.getOrDefault(product.getProductId(), List.of()),
                        availableChannelsByProductId.getOrDefault(product.getProductId(), List.of())),
                List.of())).toList();
    }

    /** 한 번의 IN 조회로 모든 변형을 가격 판정한다. 입력 순위와 SKU ID 순서를 보존한다. */
    private Optional<List<CatalogResponse.ProductListing>> attachVariants(
            List<CatalogResponse.ProductListing> rank, Instant asOf, boolean cachedRank) {
        Map<UUID, CatalogResponse.Product> byId = new HashMap<>();
        List<UUID> ids = new ArrayList<>(rank.size());
        for (CatalogResponse.ProductListing item : rank) {
            CatalogResponse.Product product = item.product();
            if (product == null || product.productId() == null || !item.variants().isEmpty()) {
                return Optional.empty();
            }
            if (byId.put(product.productId(), product) != null
                    || cachedRank && product.sellerId() == null) return Optional.empty();
            ids.add(product.productId());
        }
        Map<UUID, List<CatalogResponse.SellerSku>> variants = new HashMap<>();
        for (SellerSku sku : sellerSkus.findAllByProductIdIn(ids)) {
            CatalogResponse.Product product = byId.get(sku.getProductId());
            if (product == null || cachedRank && !product.sellerId().equals(sku.getSellerId())) {
                return Optional.empty();
            }
            variants.computeIfAbsent(sku.getProductId(), ignored -> new ArrayList<>())
                    .add(toResponse(product.name(), sku, asOf));
        }
        if (cachedRank && variants.size() != ids.size()) return Optional.empty();
        return Optional.of(rank.stream().map(item -> new CatalogResponse.ProductListing(item.product(),
                variants.getOrDefault(item.product().productId(), List.of()).stream()
                        .sorted(Comparator.comparing(CatalogResponse.SellerSku::skuId)).toList())).toList());
    }

    @Override
    @Transactional(readOnly = true)
    public boolean isPublicOrderable(UUID productId) {
        if (productId == null) throw new CatalogException(Code.INVALID_REQUEST, "Product ID required");
        return products.existsPublicOrderableByProductId(productId);
    }

    @Override
    @Transactional(readOnly = true)
    public CatalogResponse.ProductListing findProduct(UUID productId) {
        if (productId == null) throw new CatalogException(Code.INVALID_REQUEST, "Product ID required");
        Product product = products.findPublicOrderableByProductId(productId)
                .orElseThrow(() -> new CatalogException(Code.NOT_FOUND, "Unknown product: " + productId));
        return toListing(product);
    }


    private Product requireOwnedProduct(UUID sellerId, UUID productId) {
        return products.findByProductIdAndSellerIdForUpdate(productId, sellerId)
                .orElseThrow(() -> new CatalogException(Code.NOT_FOUND, "Unknown seller product: " + productId));
    }
    private SellerSku requireOwnedSku(UUID sellerId, UUID productId, String skuId) {
        return sellerSkus.findBySellerIdAndSkuId(sellerId, skuId)
                .filter(candidate -> candidate.getProductId().equals(productId))
                .orElseThrow(() -> new CatalogException(Code.NOT_FOUND, "Unknown seller SKU: " + skuId));
    }
    private ProductCategory requireOwnedCategory(UUID sellerId, UUID categoryId) {
        return categories.findByCategoryIdAndSellerId(categoryId, sellerId)
                .orElseThrow(() -> new CatalogException(Code.NOT_FOUND, "Unknown seller category: " + categoryId));
    }

    private List<UUID> resolveCategoryIds(UUID sellerId, List<UUID> requestedCategoryIds, boolean defaultWhenEmpty) {
        if (requestedCategoryIds == null || requestedCategoryIds.isEmpty()) {
            if (!defaultWhenEmpty) {
                throw new CatalogException(Code.INVALID_REQUEST, "At least one product category is required");
            }
            UUID defaultCategoryId = categories.findBySellerIdAndCode(sellerId, ProductCategory.UNCATEGORIZED_CODE)
                    .orElseThrow(() -> new CatalogException(Code.NOT_FOUND, "Seller default category is missing"))
                    .getCategoryId();
            return List.of(defaultCategoryId);
        }
        if (requestedCategoryIds.stream().anyMatch(Objects::isNull)
                || requestedCategoryIds.stream().distinct().count() != requestedCategoryIds.size()) {
            throw new CatalogException(Code.INVALID_REQUEST, "Invalid product category assignment");
        }
        List<ProductCategory> ownedCategories = categories
                .findAllBySellerIdAndCategoryIdInOrderByCategoryIdAsc(sellerId, requestedCategoryIds);
        if (ownedCategories.size() != requestedCategoryIds.size()) {
            throw new CatalogException(Code.NOT_FOUND, "Unknown seller category assignment");
        }
        boolean includesUncategorized = ownedCategories.stream()
                .anyMatch(category -> ProductCategory.UNCATEGORIZED_CODE.equals(category.getCode()));
        if (includesUncategorized && ownedCategories.size() > 1) {
            throw new CatalogException(Code.INVALID_REQUEST, "Uncategorized cannot be combined with other categories");
        }
        return ownedCategories.stream().map(ProductCategory::getCategoryId).sorted().toList();
    }

    private static List<ProductCategoryAssignment> toAssignments(UUID sellerId, UUID productId,
            List<UUID> categoryIds) {
        return categoryIds.stream().map(categoryId ->
                new ProductCategoryAssignment(sellerId, productId, categoryId)).toList();
    }

    private CatalogResponse.ProductListing toListing(Product product) {
        Instant pricingAt = clock.instant();
        List<CatalogResponse.SellerSku> variants = sellerSkus.findAllByProductId(product.getProductId()).stream()
                .map(sku -> toResponse(product, sku, pricingAt))
                .sorted(Comparator.comparing(CatalogResponse.SellerSku::skuId)).toList();
        return new CatalogResponse.ProductListing(toResponse(product), variants);
    }

    private CatalogResponse.Product toResponse(Product product) {
        List<UUID> categoryIds = categoryAssignments
                .findAllBySellerIdAndProductIdOrderByCategoryIdAsc(product.getSellerId(), product.getProductId())
                .stream().map(ProductCategoryAssignment::getCategoryId).toList();
        return toResponse(product, categoryIds, product.getChannelAvailability().entrySet().stream()
                .filter(Map.Entry::getValue).map(Map.Entry::getKey).sorted().toList());
    }

    private static CatalogResponse.Product toResponse(Product product, List<UUID> categoryIds,
            List<ProductSalesChannel> availableChannels) {
        List<UUID> allCategoryIds = new ArrayList<>(categoryIds);
        allCategoryIds.add(product.getPrimaryCategoryId());
        return new CatalogResponse.Product(product.getProductId(), product.getSellerId(), product.getName(),
                product.getDescription(), allCategoryIds, product.getStatus(), availableChannels);
    }

    private static CatalogResponse.SellerSku toResponse(Product product, SellerSku sku, Instant asOf) {
        return toResponse(product.getName(), sku, asOf);
    }

    private static CatalogResponse.SellerSku toResponse(String name, SellerSku sku, Instant asOf) {
        return new CatalogResponse.SellerSku(sku.getSellerId(), sku.getProductId(), sku.getSkuId(),
                name, sku.getPriceWon(), sku.getSalePriceWon(), sku.getSaleStartsAt(),
                sku.getSaleEndsAt(), sku.effectivePriceAt(asOf));

    }
    private static ListingCursor decodeCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) return null;
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            String[] parts = decoded.split(":", -1);
            if (parts.length == 5 && "v1".equals(parts[0])) {
                UUID filterSellerId = "-".equals(parts[1]) ? null : UUID.fromString(parts[1]);
                String keyword = new String(Base64.getUrlDecoder().decode(parts[2]), StandardCharsets.UTF_8);
                return new ListingCursor(1, false, filterSellerId, null, keyword, null, null,
                        UUID.fromString(parts[3]), UUID.fromString(parts[4]));
            }
            if (parts.length == 6 && "v2".equals(parts[0])) {
                UUID filterSellerId = UUID.fromString(parts[1]);
                UUID categoryId = "-".equals(parts[2]) ? null : UUID.fromString(parts[2]);
                String keyword = new String(Base64.getUrlDecoder().decode(parts[3]), StandardCharsets.UTF_8);
                return new ListingCursor(2, false, filterSellerId, categoryId, keyword, null, null,
                        UUID.fromString(parts[4]), UUID.fromString(parts[5]));
            }
            if (parts.length == 7 && ("v3".equals(parts[0]) || "v4".equals(parts[0]))) {
                boolean managementScope = decodeManagementScope(parts[1]);
                UUID filterSellerId = "-".equals(parts[2]) ? null : UUID.fromString(parts[2]);
                UUID categoryId = "-".equals(parts[3]) ? null : UUID.fromString(parts[3]);
                String keyword = new String(Base64.getUrlDecoder().decode(parts[4]), StandardCharsets.UTF_8);
                return new ListingCursor("v4".equals(parts[0]) ? 4 : 3, managementScope, filterSellerId,
                        categoryId, keyword, null, null, UUID.fromString(parts[5]), UUID.fromString(parts[6]));
            }
            if (parts.length == 9 && "v5".equals(parts[0])) {
                boolean managementScope = decodeManagementScope(parts[1]);
                UUID filterSellerId = "-".equals(parts[2]) ? null : UUID.fromString(parts[2]);
                UUID categoryId = "-".equals(parts[3]) ? null : UUID.fromString(parts[3]);
                String keyword = new String(Base64.getUrlDecoder().decode(parts[4]), StandardCharsets.UTF_8);
                return new ListingCursor(5, managementScope, filterSellerId, categoryId, keyword,
                        decodePriceBound(parts[5]), decodePriceBound(parts[6]),
                        UUID.fromString(parts[7]), UUID.fromString(parts[8]));
            }
            throw new IllegalArgumentException("Malformed cursor");
        } catch (IllegalArgumentException exception) {
            throw new CatalogException(Code.INVALID_REQUEST, "Invalid product cursor");
        }
    }

    private static boolean decodeManagementScope(String value) {
        return switch (value) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("Malformed cursor scope");
        };
    }

    private static Long decodePriceBound(String value) {
        if ("-".equals(value)) return null;
        long price = Long.parseLong(value);
        if (price < 0) throw new IllegalArgumentException("Malformed cursor price");
        return price;
    }

    private static String encodeCursor(UUID filterSellerId, UUID categoryId, String keyword,
            Long minPriceWon, Long maxPriceWon, UUID positionSellerId, UUID productId, boolean managementScope) {
        String encodedKeyword = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(keyword.getBytes(StandardCharsets.UTF_8));
        String value = "v5:" + managementScope + ":" + (filterSellerId == null ? "-" : filterSellerId) + ":"
                + (categoryId == null ? "-" : categoryId) + ":" + encodedKeyword + ":"
                + (minPriceWon == null ? "-" : minPriceWon) + ":" + (maxPriceWon == null ? "-" : maxPriceWon) + ":"
                + positionSellerId + ":" + productId;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private record ListingCursor(int version, boolean managementScope, UUID filterSellerId, UUID categoryId,
            String keyword, Long minPriceWon, Long maxPriceWon, UUID positionSellerId, UUID productId) {
        boolean categoryFiltered() { return categoryId != null; }
    }
}