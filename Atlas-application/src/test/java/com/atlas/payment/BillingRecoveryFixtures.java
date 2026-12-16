package com.atlas.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.application.service.PaymentRecoveryScheduler;
import com.atlas.application.service.SubscriptionBillingScheduler;
import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.inventory.service.InventoryService;
import com.atlas.order.dto.request.SubscriptionRequest;
import com.atlas.order.service.CartCheckoutService;
import com.atlas.order.service.CartService;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.order.service.SubscriptionService;
import com.atlas.payment.model.PaymentState;
import com.atlas.payment.provider.paypal.PayPalProperties;
import com.atlas.payment.service.PaymentRecoveryService;
import com.atlas.payment.service.PaymentService;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports.Binding;
import com.zaxxer.hikari.HikariDataSource;
import java.net.InetAddress;
import java.net.URI;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** #1334 전용 서버와 정상 서비스 경로. 측정 구간 전의 약정·시한만 시험 DB에서 조절한다. */
abstract class BillingRecoveryFixtures extends PayPalIntegrationTestSupport {
    static final Duration PERIOD = Duration.ofDays(30);
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;
    @Autowired PlatformTransactionManager transactions;
    @Autowired SubscriptionService subscriptions;
    @Autowired SubscriptionBillingScheduler billing;
    @Autowired PaymentRecoveryScheduler recoveryWorker;
    @Autowired PaymentRecoveryService recovery;
    @Autowired PaymentService payments;
    @Autowired CheckoutPaymentService checkouts;
    @Autowired InventoryService inventory;
    @Autowired private CartCheckoutService checkoutCarts;
    @Autowired private CartService carts;
    @Autowired private SellerService sellers;
    @Autowired private ProductService products;
    @Autowired private PayPalProperties paypal;
    @Autowired private ApplicationContext context;

    static PostgreSQLContainer dedicatedDatabase() {
        return new PostgreSQLContainer("postgres:18.6")
                .withLabel("atlasexp", "dot-exp219-1334")
                .withCreateContainerCmdModifier(command -> command.getHostConfig().withPortBindings(
                        new PortBinding(Binding.bindIp("127.0.0.1"), ExposedPort.tcp(5432))))
                .withCommand("postgres", "-c", "track_commit_timestamp=on",
                        "-c", "lock_timeout=5000", "-c", "statement_timeout=30000", "-c", "timezone=UTC");
    }

    static void configure(DynamicPropertyRegistry properties, PostgreSQLContainer postgres) {
        for (String key : List.of("PAYPAL_BASE_URL", "ATLAS_PAYPAL_CAPTURE_BASE_URL", "FX_STUB_LATENCY_MS",
                "ATLAS_PAYMENT_PAYPAL_BASE_URL", "ATLAS_PAYMENT_PAYPAL_CAPTURE_BASE_URL",
                "ATLAS_PAYMENT_BOK_ECOS_BASE_URL", "ATLAS_TEST_SHARD", "ATLAS_DB_SLOW_QUERY_THRESHOLD_MS",
                "SPRING_DATASOURCE_URL", "SPRING_DATASOURCE_HIKARI_JDBC_URL", "SPRING_DATASOURCE_JNDI_NAME",
                "SPRING_FLYWAY_URL", "SPRING_APPLICATION_JSON")) {
            if (!System.getenv().getOrDefault(key, "").isBlank()) {
                throw new IllegalStateException("Unset " + key + " for isolated integration tests");
            }
        }
        paypalTestProperties(properties);
        properties.add("spring.datasource.url", postgres::getJdbcUrl);
        properties.add("spring.datasource.hikari.jdbc-url", postgres::getJdbcUrl);
        properties.add("spring.flyway.url", postgres::getJdbcUrl);
        properties.add("spring.flyway.locations", () -> "classpath:db/migration");
        properties.add("atlas.settlement.projection.enabled", () -> false);
        properties.add("spring.flyway.user", postgres::getUsername);
        properties.add("spring.flyway.password", postgres::getPassword);
        properties.add("spring.datasource.username", postgres::getUsername);
        properties.add("spring.datasource.password", postgres::getPassword);
        properties.add("spring.datasource.hikari.maximum-pool-size", () -> 10);
        properties.add("spring.datasource.hikari.connection-timeout", () -> 500);
        properties.add("spring.datasource.hikari.validation-timeout", () -> 400);
        properties.add("atlas.scheduling.enabled", () -> false);
        properties.add("atlas.order-inventory-reservation.enabled", () -> false);
        properties.add("atlas.payment.paypal.capture-base-url", () -> PAYPAL.url("/").toString());
        properties.add("atlas.payment.paypal.read-timeout", () -> "PT10S");
        properties.add("atlas.payment.paypal.connect-timeout", () -> "PT2S");
        properties.add("atlas.payment.exchange-rate.provider", () -> "bok-ecos");
        properties.add("atlas.payment.approval-ttl", () -> "PT30M");
        properties.add("atlas.payment.recovery.worker.enabled", () -> true);
        properties.add("atlas.payment.recovery.initial-delay", () -> "PT0S");
        properties.add("atlas.payment.recovery.poll-interval", () -> "PT1S");
        properties.add("atlas.payment.recovery.batch-size", () -> 10);
        properties.add("atlas.payment.recovery.lease-duration", () -> "PT60S");
        properties.add("atlas.payment.recovery.max-attempts", () -> 202);
        properties.add("atlas.payment.recovery.max-abandoned-claims", () -> 8);
        properties.add("atlas.payment.recovery.max-age", () -> "PT24H");
        properties.add("atlas.payment.recovery.base-backoff", () -> "PT1S");
        properties.add("atlas.payment.recovery.max-backoff", () -> "PT15M");
        properties.add("atlas.subscription.billing.enabled", () -> true);
        properties.add("atlas.subscription.billing.poll-interval", () -> "PT10S");
        properties.add("atlas.subscription.billing.batch-size", () -> 50);
    }

    @BeforeEach
    void verifyLocalContracts() throws Exception {
        String ecos = context.getEnvironment().getRequiredProperty("atlas.payment.bok-ecos.base-url");
        assertThat(paypal.getBaseUrl()).isEqualTo(PAYPAL.url("/").toString());
        assertThat(paypal.getCaptureBaseUrl()).isEqualTo(PAYPAL.url("/").toString());
        assertThat(ecos).isEqualTo(ECOS.url("/").toString());
        for (String endpoint : List.of(paypal.getBaseUrl(), ecos)) {
            assertThat(InetAddress.getAllByName(URI.create(endpoint).getHost()))
                    .allMatch(InetAddress::isLoopbackAddress);
        }
        assertThat(context.getBeansOfType(ScheduledAnnotationBeanPostProcessor.class)).isEmpty();
        assertThat(jdbc.queryForObject("SHOW track_commit_timestamp", String.class)).isEqualTo("on");
        assertThat(jdbc.queryForObject("SHOW lock_timeout", String.class)).isEqualTo("5s");
        assertThat(jdbc.queryForObject("SHOW statement_timeout", String.class)).isEqualTo("30s");
        assertThat(pool().getJdbcUrl()).isEqualTo(context.getEnvironment().getRequiredProperty("spring.datasource.url"));
        assertThat(pool().getMaximumPoolSize()).isEqualTo(10);
        assertThat(pool().getConnectionTimeout()).isEqualTo(500);
        requireBuyerApproval();
    }

    HikariDataSource pool() throws SQLException {
        return dataSource.unwrap(HikariDataSource.class);
    }

    record Approval(UUID attempt, UUID checkout, UUID order, UUID seller, String sku, String providerId) {
        String route() {
            return "GET /v2/checkout/orders/" + providerId;
        }
    }

    Approval parked() {
        UUID seller = sellers.createSeller().sellerId();
        String sku = register(seller, 17_200, 1);
        String buyer = "billing-" + UUID.randomUUID();
        carts.setItemQuantity(seller, buyer, sku, 1);
        var reserved = checkoutCarts.checkout(buyer, "isolation-" + UUID.randomUUID());
        assertThat(checkouts.submit(reserved.checkoutId()).paymentState())
                .isEqualTo(PaymentState.AUTHORIZATION_PENDING);
        var attempt = payments.findCheckout(reserved.checkoutId());
        assertThat(attempt.approvalExpiresAt()).isNotNull();
        assertThat(attempt.providerOrderId()).isNotBlank();
        recoveryWorker.poll();
        assertThat(jobStatus(attempt.attemptId())).isEqualTo("WAITING_FOR_BUYER");
        assertThat(inventory.find(seller, sku).reserved()).isOne();
        return new Approval(attempt.attemptId(), reserved.checkoutId(), reserved.orders().getFirst().orderId(),
                seller, sku, attempt.providerOrderId());
    }

    String jobStatus(UUID attempt) {
        return jdbc.queryForObject("SELECT status FROM payment_recovery_job WHERE payment_attempt_id=?",
                String.class, attempt);
    }

    void expire(Approval approval, Instant deadline) {
        assertThat(jdbc.update("UPDATE payment_attempt SET approval_expires_at=? WHERE attempt_id=?",
                Timestamp.from(deadline), approval.attempt())).isOne();
    }

    void stageExpired(Approval approval) {
        // 기준선 준비만 앞당긴다. 만료 판단과 재개 기록에는 같은 트랜잭션의 DB 시계를 사용한다.
        new TransactionTemplate(transactions).executeWithoutResult(transaction -> {
            assertThat(jdbc.update("""
                    UPDATE payment_attempt SET approval_expires_at = CURRENT_TIMESTAMP - INTERVAL '1 microsecond'
                    WHERE attempt_id = ?
                    """, approval.attempt())).isOne();
            assertThat(recovery.resumeExpiredApprovalWaits(1)).isOne();
            assertThat(count("""
                    SELECT count(*) FROM payment_recovery_job
                    WHERE payment_attempt_id = ? AND status = 'PENDING'
                      AND available_at = CURRENT_TIMESTAMP AND retry_window_started_at = CURRENT_TIMESTAMP
                      AND last_error_code = 'APPROVAL_WINDOW_EXPIRED'
                    """, approval.attempt())).isOne();
        });
    }

    UUID plan() {
        UUID seller = sellers.createSeller().sellerId();
        return subscriptions.createPlan(seller, new SubscriptionRequest.CreatePlan(
                register(seller, 39_000, 10), "월간 커피", 39_000, 30)).planId();
    }

    UUID subscribe(UUID plan, String state) {
        String buyer = "invoice-" + UUID.randomUUID();
        UUID id = subscriptions.subscribe(buyer, new SubscriptionRequest.Subscribe(plan, 2)).subscriptionId();
        switch (state) {
            case "PAUSED" -> subscriptions.pause(buyer, id);
            case "CANCELLED" -> subscriptions.cancel(buyer, id);
            case "ACTIVE" -> { }
            default -> throw new IllegalArgumentException(state);
        }
        return id;
    }

    void due(UUID id, Instant due) {
        assertThat(jdbc.update("""
                UPDATE subscription SET current_period_start=?, current_period_end=?, next_billing_at=?
                 WHERE subscription_id=?
                """, Timestamp.from(due.minus(PERIOD)), Timestamp.from(due), Timestamp.from(due), id)).isOne();
    }

    int count(String sql, Object... values) {
        return jdbc.queryForObject(sql, Integer.class, values);
    }

    private String register(UUID seller, long price, int units) {
        var product = products.createProduct(seller, new ProductRequest.CreateProduct("격리 검증", null));
        String sku = "billing-" + UUID.randomUUID();
        products.registerSku(seller, product.productId(), new ProductRequest.RegisterSellerSku(sku, price, units));
        return sku;
    }
}
