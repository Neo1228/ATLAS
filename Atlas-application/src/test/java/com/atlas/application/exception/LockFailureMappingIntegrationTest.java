package com.atlas.application.exception;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.atlas.admission.repository.QueueRepository;
import com.atlas.application.SingleConnectionPool;
import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.payment.PayPalIntegrationTestSupport;
import com.atlas.support.SharedPostgresContainer;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 실제 PostgreSQL이 낸 잠금 대기 초과(55P03)와 교착(40P01), 그리고 연결 풀 고갈이 Spring을 거쳐 어떤 예외로 올라오는지, 그 예외가
 * {@link GlobalExceptionHandler}에서 500이 아니라 503 + Retry-After가 되는지 확인한다(ADR-0083).
 * JdbcTemplate 경로는 {@link UncategorizedSQLException}, 교착은 {@link PessimisticLockingFailureException}이다.
 */
@Testcontainers
@SpringBootTest
class LockFailureMappingIntegrationTest extends PayPalIntegrationTestSupport {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.payment.recovery.worker.enabled", () -> "false");
        properties.add("atlas.payment.paypal.webhook-retry.worker.enabled", () -> "false");
        // 풀 고갈 시험이 연결을 기다리지 않고 바로 실패하도록 짧게 둔다.
        properties.add("spring.datasource.hikari.connection-timeout", () -> "300");
    }

    @Autowired private SellerService sellers;
    @Autowired private ProductService products;
    @Autowired private QueueRepository queueRepository;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private DataSource dataSource;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private WebApplicationContext context;

    /** 연결 풀이 고갈된 상태의 실제 요청이 500이 아니라 Retry-After가 붙은 503으로 응답한다. */
    @Test
    void exhaustedConnectionPoolAnswersServiceUnavailableWithRetryAfter() throws Exception {
        HikariDataSource original = dataSource.unwrap(HikariDataSource.class);
        int maximumPoolSize = original.getMaximumPoolSize();
        int minimumIdle = original.getMinimumIdle();
        HikariDataSource pool = SingleConnectionPool.shrink(dataSource);
        MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
        try (Connection held = pool.getConnection()) {
            // 유일한 연결을 쥔 채 요청하면 요청은 풀에서 연결을 얻지 못한다.
            assertThat(held.isValid(1)).isTrue();
            var result = mockMvc.perform(get("/api/products").param("limit", "5")).andReturn().getResponse();

            assertThat(result.getStatus()).isEqualTo(503);
            assertThat(result.getHeader(HttpHeaders.RETRY_AFTER)).isNotBlank();
            assertThat(result.getContentAsString()).contains("SERVICE_UNAVAILABLE");
        } finally {
            // 같은 컨텍스트를 쓰는 다른 시험이 연결 여러 개를 쓰므로 풀 크기를 되돌린다.
            pool.setMaximumPoolSize(maximumPoolSize);
            pool.setMinimumIdle(minimumIdle);
        }
    }

    @Test
    void jdbcLockTimeoutBecomesServiceUnavailable() throws Exception {
        SellerSku sku = registerSku();
        UUID sellerId = sku.sellerId();
        queueRepository.createCounterIfAbsent(sellerId, sku.skuId());

        RuntimeException failure;
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            holder.createStatement().execute("SELECT 1 FROM admission_counter WHERE seller_id = '" + sellerId
                    + "' AND sku_id = '" + sku.skuId() + "' FOR UPDATE");
            failure = failureOf(() -> new TransactionTemplate(transactionManager).execute(status -> {
                jdbc.execute("SET LOCAL lock_timeout = '200ms'");
                return queueRepository.lockCounter(sellerId, sku.skuId());
            }));
            holder.rollback();
        }

        assertThat(failure).isInstanceOf(UncategorizedSQLException.class);
        assertServiceUnavailable(failure);
    }

    @Test
    void deadlockBecomesServiceUnavailableForExactlyOneTransaction() throws Exception {
        SellerSku first = registerSku();
        SellerSku second = registerSku();
        queueRepository.createCounterIfAbsent(first.sellerId(), first.skuId());
        queueRepository.createCounterIfAbsent(second.sellerId(), second.skuId());
        CountDownLatch bothHoldTheirFirstLock = new CountDownLatch(2);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            List<Future<RuntimeException>> attempts = new ArrayList<>();
            attempts.add(executor.submit(() -> lockInOrder(first, second, bothHoldTheirFirstLock)));
            attempts.add(executor.submit(() -> lockInOrder(second, first, bothHoldTheirFirstLock)));

            List<RuntimeException> failures = new ArrayList<>();
            for (Future<RuntimeException> attempt : attempts) {
                RuntimeException failure = attempt.get(30, TimeUnit.SECONDS);
                if (failure != null) {
                    failures.add(failure);
                }
            }

            // PostgreSQL은 교착한 두 트랜잭션 중 하나만 중단하고 다른 하나는 이어서 성공한다.
            assertThat(failures).hasSize(1);
            assertThat(failures.get(0)).isInstanceOf(PessimisticLockingFailureException.class);
            assertServiceUnavailable(failures.get(0));
        } finally {
            executor.shutdownNow();
        }
    }

    private SellerSku registerSku() {
        CatalogResponse.Seller seller = sellers.createSeller();
        CatalogResponse.Product product = products.createProduct(seller.sellerId(),
                new ProductRequest.CreateProduct("lock mapping " + UUID.randomUUID(), "description"));
        String skuId = "lock-mapping-" + UUID.randomUUID();
        products.registerSku(seller.sellerId(), product.productId(), new ProductRequest.RegisterSellerSku(skuId, 100, 5));
        return new SellerSku(seller.sellerId(), skuId);
    }

    private record SellerSku(UUID sellerId, String skuId) {}

    private RuntimeException lockInOrder(SellerSku firstSku, SellerSku secondSku, CountDownLatch bothHoldTheirFirstLock) {
        return failureOf(() -> new TransactionTemplate(transactionManager).execute(status -> {
            queueRepository.lockCounter(firstSku.sellerId(), firstSku.skuId());
            bothHoldTheirFirstLock.countDown();
            try {
                assertThat(bothHoldTheirFirstLock.await(10, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
            return queueRepository.lockCounter(secondSku.sellerId(), secondSku.skuId());
        }));
    }

    private static RuntimeException failureOf(Runnable action) {
        try {
            action.run();
            return null;
        } catch (RuntimeException exception) {
            return exception;
        }
    }

    private static void assertServiceUnavailable(RuntimeException failure) throws Exception {
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new FailingController(failure))
                .setControllerAdvice(new GlobalExceptionHandler(new StaticListableBeanFactory().getBeanProvider(MeterRegistry.class)))
                .build();
        mockMvc.perform(get("/fail"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"));
    }

    @RestController
    private static final class FailingController {
        private final RuntimeException failure;

        private FailingController(RuntimeException failure) {
            this.failure = failure;
        }

        @GetMapping("/fail")
        void fail() {
            throw failure;
        }
    }
}
