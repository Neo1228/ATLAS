package com.atlas.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.atlas.application.provider.catalog.RedisCatalogReadCache;
import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.catalog.exception.CatalogException;
import com.atlas.catalog.persistence.entity.Product;
import com.atlas.catalog.repository.ProductRepository;
import com.atlas.catalog.service.CatalogReadCache;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.order.service.CartService;
import com.atlas.support.SharedPostgresContainer;
import io.lettuce.core.RedisClient;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.ObjectMapper;

@Testcontainers
@SpringBootTest(properties = {"atlas.catalog.cache.enabled=true", "atlas.catalog.cache.command-timeout=PT2S"})
@ActiveProfiles("sale-freshness")
@AutoConfigureMockMvc
class ProductSearchFreshnessIntegrationTest {
    private static final Instant START = Instant.parse("2026-12-17T01:00:00Z");
    private static final Instant END = START.plusSeconds(60);

    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("atlas.catalog.cache.redis-uri", () -> "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379));
        properties.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
    }

    @Autowired ProductService products;
    @Autowired ProductRepository repository;
    @Autowired SellerService sellers;
    @Autowired CartService carts;
    @Autowired SaleClock clock;
    @Autowired CatalogReadCache cache;
    @Autowired @Qualifier("catalogCacheRedisClient") RedisClient redis;
    @Autowired ObjectMapper mapper;
    @Autowired PlatformTransactionManager transactions;
    @Autowired MockMvc mvc;

    private UUID seller;

    @BeforeEach
    void setup() {
        clock.now = START.minusNanos(1_000);
        seller = sellers.createSeller().sellerId();
    }

    @Test
    void emptyRangeAndRankOnlyHitTrackHalfOpenSaleWithoutAnotherWrite() throws Exception {
        String q = "skutimewindow";
        UUID id = sale(q);
        String buyer = "boundary-" + UUID.randomUUID();
        carts.setItemQuantity(seller, buyer, "a", 1);
        long version = cache.version();
        assertThat(version).isPositive();
        for (int warm = 0; warm < 2; warm++) {
            assertThat(products.searchProducts(q, null, 10_000L, 5).items()).isEmpty();
            assertPrice(q, id, 12_000);
        }
        String key = "catalog:search:v2:" + version + ":"
                + Base64.getUrlEncoder().withoutPadding().encodeToString(q.getBytes(StandardCharsets.UTF_8)) + ":5";
        assertThat(cache.find(key).orElseThrow().items().getFirst().variants()).isEmpty();

        for (Instant at : List.of(START, START.plusNanos(1_000), END.minusNanos(1_000), END, END.plusNanos(1_000))) {
            clock.now = at;
            long expected = at.isBefore(END) ? 9_000 : 12_000;
            assertPrice(q, id, expected);
            assertThat(carts.find(buyer).items().getFirst().priceWon()).isEqualTo(expected);
            List<CatalogResponse.ProductListing> range = products.searchProducts(q, 9_000L, 9_000L, 5).items();
            if (at.isBefore(END)) {
                assertThat(range).hasSize(1);
                assertThat(range.getFirst().variants()).extracting(CatalogResponse.SellerSku::effectivePriceWon)
                        .containsExactly(9_000L, 15_000L);
            } else {
                assertThat(range).isEmpty();
            }
        }
        assertThat(cache.version()).isEqualTo(version);
        mvc.perform(get("/api/products/search").param("q", q).param("maxPriceWon", "10000"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-cache, no-store, max-age=0, must-revalidate"));
        assertThatThrownBy(() -> products.searchProducts(q, 2L, 1L, 5)).isInstanceOf(CatalogException.class);
    }

    @Test
    void rankBeforeLimitIsReevaluatedAtBothEdgesForBothSqlPaths() {
        String q = "budgetroller";
        UUID preferred = sale(q);
        UUID other = products.createProduct(seller, new ProductRequest.CreateProduct(q + " secondary", "")).productId();
        products.registerSku(seller, other, new ProductRequest.RegisterSellerSku("q", 9_500L, 2));
        for (Instant at : List.of(START.minusNanos(1_000), START, END.minusNanos(1_000), END)) {
            clock.now = at;
            UUID first = at.isBefore(START) || !at.isBefore(END) ? other : preferred;
            for (int k : List.of(1, 5, 20)) {
                List<UUID> expected = repository.searchPublic(q, null, 10_000L, at, k)
                        .stream().map(Product::getProductId).toList();
                assertThat(expected.getFirst()).isEqualTo(first);
                assertThat(repository.searchPublicKnownStageOneHits(q, null, 10_000L, at, k))
                        .extracting(Product::getProductId).containsExactlyElementsOf(expected);
                assertThat(products.searchProducts(q, null, 10_000L, k).items())
                        .extracting(item -> item.product().productId()).containsExactlyElementsOf(expected);
            }
            // 상한 없음: b는 할인 중에도 15,000원이므로 P가 항상 남는다.
            assertThat(products.searchProducts(q, 10_000L, null, 1).items().getFirst().product().productId())
                    .isEqualTo(preferred);
        }
    }

    @Test
    void rollbackDoesNotAdvanceGenerationAndCommitReprices() {
        String q = "rollbackmarker";
        UUID id = sale(q);
        clock.now = START;
        assertPrice(q, id, 9_000);
        long before = cache.version();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            products.clearSkuSalePrice(seller, id, "a");
            status.setRollbackOnly();
        });
        assertThat(cache.version()).isEqualTo(before);
        assertPrice(q, id, 9_000);
        products.clearSkuSalePrice(seller, id, "a");
        assertThat(cache.version()).isGreaterThan(before);
        assertPrice(q, id, 12_000);
    }

    @Test
    void uncommittedSearchResultIsNotPublishedToOtherRequests() {
        String q = "draftisolation";
        long before = cache.version();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            UUID draft = sale(q);
            assertPrice(q, draft, 12_000);
            status.setRollbackOnly();
        });
        assertThat(cache.version()).isEqualTo(before);
        assertThat(products.searchProducts(q, null, null, 5).items()).isEmpty();
    }

    @Test
    void stoppedLeaderCannotOverwriteNewPayloadOrReleaseSuccessorLease() throws Exception {
        String key = "catalog:search:v2:" + cache.version() + ":barrier:5";
        long generation = cache.version();
        RedisCatalogReadCache peer = new RedisCatalogReadCache(redis, mapper, Duration.ofSeconds(30),
                new SimpleMeterRegistry(), true);
        CatalogResponse.ProductListingPage obsolete = rank("obsolete");
        CatalogResponse.ProductListingPage current = rank("current");
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        try (var connection = redis.connect(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var owner = executor.submit(() -> cache.getOrLoadRank(key, generation, () -> {
                inside.countDown();
                await(resume);
                return obsolete;
            }));
            try {
                await(inside);
                // Redis의 실제 lease 만료를 기다린다. 로더 개수나 스레드 스케줄링을 단정하지 않는다.
                long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
                while (connection.sync().exists(key + ":load") > 0 && System.nanoTime() < deadline) {
                    Thread.sleep(20);
                }
                assertThat(connection.sync().exists(key + ":load")).isZero();
                assertThat(peer.getOrLoadRank(key, generation, () -> current)).isEqualTo(current);
                connection.sync().psetex(key + ":load", 10_000, "next-owner");
            } finally {
                resume.countDown();
            }
            assertThat(owner.get(5, TimeUnit.SECONDS)).isEqualTo(obsolete);
            assertThat(connection.sync().get(key + ":load")).isEqualTo("next-owner");
            assertThat(cache.find(key)).contains(current);
        }
    }

    @Test
    void rankWithAnExpiredLeaseCannotPublishEvenWhenThereIsNoSuccessor() {
        long generation = cache.version();
        String key = "catalog:search:v2:" + generation + ":expired:5";
        try (var connection = redis.connect()) {
            cache.getOrLoadRank(key, generation, () -> {
                assertThat(connection.sync().pexpire(key + ":load", 0)).isTrue();
                return rank("too-late");
            });
            assertThat(connection.sync().get(key)).isNull();
        }
    }

    @Test
    void repeatedWaitTimeoutReturnsFreshOriginWithoutFillingOrReleasingAnothersLease() {
        long generation = cache.version();
        String key = "catalog:search:v2:" + generation + ":follower:5";
        try (var connection = redis.connect()) {
            connection.sync().psetex(key + ":load", 10_000, "owner");
            CatalogResponse.ProductListingPage fresh = rank("fresh");
            assertThat(cache.getOrLoadRank(key, generation, () -> fresh)).isEqualTo(fresh);
            assertThat(connection.sync().get(key)).isNull();
            assertThat(connection.sync().get(key + ":load")).isEqualTo("owner");
        }
    }

    @Test
    void generationChangeWhileLoadingPreventsStaleFillAndVersionLossDoesNotReviveOne() {
        long before = cache.version();
        String key = "catalog:search:v2:" + before + ":old:5";
        cache.getOrLoadRank(key, before, () -> {
            cache.invalidateAfterCommit();
            return rank("obsolete");
        });
        assertThat(cache.find(key)).isEmpty();
        try (var connection = redis.connect()) {
            connection.sync().del("catalog:search:version");
            cache.invalidateAfterCommit();
            assertThat(cache.version()).isGreaterThan(1L).isNotEqualTo(before);
        }
    }

    @Test
    void simultaneousColdSearchAndRetriesConvergeWithoutPriceWrites() throws Exception {
        String q = "simultaneousfresh";
        UUID id = sale(q);
        long before = cache.version();
        clock.now = START;
        CountDownLatch ready = new CountDownLatch(32);
        CountDownLatch fire = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var calls = IntStream.range(0, 32).mapToObj(i -> executor.submit(() -> {
                ready.countDown();
                await(fire);
                assertPrice(q, id, 9_000);
                assertPrice(q, id, 9_000);
            })).toList();
            try {
                await(ready);
            } finally {
                fire.countDown();
            }
            for (var call : calls) call.get(30, TimeUnit.SECONDS);
        }
        assertThat(cache.version()).isEqualTo(before);
    }

    private UUID sale(String q) {
        UUID id = products.createProduct(seller, new ProductRequest.CreateProduct(q, "first")).productId();
        products.registerSku(seller, id, new ProductRequest.RegisterSellerSku("b", 15_000, 2));
        products.registerSku(seller, id, new ProductRequest.RegisterSellerSku("a", 12_000, 2));
        products.setSkuSalePrice(seller, id, "a", 9_000, START, END);
        return id;
    }

    private void assertPrice(String q, UUID id, long expected) {
        CatalogResponse.ProductListing listing = products.searchProducts(q, null, null, 5).items().getFirst();
        assertThat(listing.product().productId()).isEqualTo(id);
        assertThat(listing.variants()).extracting(CatalogResponse.SellerSku::effectivePriceWon)
                .containsExactly(expected, 15_000L);
    }

    private CatalogResponse.ProductListingPage rank(String name) {
        CatalogResponse.Product row = new CatalogResponse.Product(UUID.randomUUID(), seller, name, null);
        return new CatalogResponse.ProductListingPage(List.of(new CatalogResponse.ProductListing(row, List.of())), null);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    @TestConfiguration
    static class ClockConfiguration {
        @Bean
        @Primary
        SaleClock saleClock() { return new SaleClock(); }
    }

    static final class SaleClock extends Clock {
        private volatile Instant now = START;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}
