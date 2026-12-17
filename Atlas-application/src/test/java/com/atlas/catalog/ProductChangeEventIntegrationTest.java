package com.atlas.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.dto.response.ProductChangeResponse;
import com.atlas.catalog.model.ProductSalesChannel;
import com.atlas.catalog.model.ProductStatus;
import com.atlas.catalog.repository.ProductChangeEventRepository;
import com.atlas.catalog.service.ProductChangeEventService;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.support.SharedPostgresContainer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 상품 변경 outbox의 불변식(ADR-0168): 변경이 있으면 같은 트랜잭션에서 outbox 행이 생기고, product.version이 변경마다
 * 올라가며, relay는 같은 상품의 밀린 행을 최신 상태의 이벤트 하나로 합쳐 보낸다. 전송이 실패하면 행은 나간 것으로 표시되지 않는다.
 */
@Testcontainers
@SpringBootTest
class ProductChangeEventIntegrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
    }

    @Autowired ProductService productService;
    @Autowired SellerService sellerService;
    @Autowired ProductChangeEventService events;
    @Autowired ProductChangeEventRepository eventRows;
    @Autowired JdbcTemplate jdbc;

    @Test
    void everyStatusAndChannelChangeRecordsOneEventAndRaisesTheVersion() {
        UUID productId = newProduct("outbox-version-probe");
        UUID sellerId = jdbc.queryForObject("SELECT seller_id FROM product WHERE product_id = ?", UUID.class, productId);

        productService.updateStatus(sellerId, productId, ProductStatus.INACTIVE);
        productService.updateChannelAvailability(sellerId, productId, ProductSalesChannel.ONLINE_STORE, false);
        productService.updateStatus(sellerId, productId, ProductStatus.ACTIVE);

        assertThat(eventCount(productId)).as("create + 3 changes").isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT version FROM product WHERE product_id = ?", Long.class, productId))
                .as("@Version이 변경한 트랜잭션마다 1씩 올린다(create 0)").isEqualTo(3L);
    }

    @Test
    void relayCoalescesBacklogPerProductIntoOneLatestStateEventAndMarksRowsPublished() {
        UUID productId = newProduct("outbox-coalesce-probe");
        UUID sellerId = jdbc.queryForObject("SELECT seller_id FROM product WHERE product_id = ?", UUID.class, productId);
        productService.updateStatus(sellerId, productId, ProductStatus.INACTIVE);
        productService.updateChannelAvailability(sellerId, productId, ProductSalesChannel.ONLINE_STORE, false);
        jdbc.update("UPDATE product_change_event SET occurred_at = clock_timestamp() - interval '5 minutes' "
                + "WHERE product_id = ?", productId);
        List<ProductChangeResponse> published = new ArrayList<>();

        assertThat(events.oldestUnpublishedAgeSeconds()).isGreaterThanOrEqualTo(299);
        int relayed = drain(published);

        assertThat(relayed).isGreaterThanOrEqualTo(3);
        List<ProductChangeResponse> mine = published.stream().filter(e -> e.productId().equals(productId)).toList();
        assertThat(mine).hasSize(1);
        assertThat(mine.getFirst().status()).isEqualTo("INACTIVE");
        assertThat(mine.getFirst().onlineAvailable()).isFalse();
        assertThat(mine.getFirst().version()).isEqualTo(2L);
        assertThat(unpublished(productId)).isZero();
    }

    @Test
    void orphanOutboxRowsAreRemovedInsteadOfBecomingPermanentBacklog() {
        UUID orphanProduct = UUID.randomUUID();
        jdbc.update("INSERT INTO product_change_event (product_id) VALUES (?)", orphanProduct);
        UUID productId = newProduct("outbox-orphan-probe");
        List<ProductChangeResponse> published = new ArrayList<>();

        int relayed = drain(published);

        assertThat(relayed).isGreaterThanOrEqualTo(1);
        assertThat(published).extracting(ProductChangeResponse::productId).contains(productId);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM product_change_event WHERE product_id = ?",
                Integer.class, orphanProduct)).as("본문을 만들 수 없는 orphan 행은 남지 않는다").isZero();
        assertThat(events.unpublishedCount()).isZero();
    }

    @Test
    void failedPublishLeavesRowsUnpublishedSoTheNextRelayRetriesThem() {
        UUID productId = newProduct("outbox-retry-probe");

        assertThatThrownBy(() -> events.relay(1000, batch -> {
            throw new IllegalStateException("broker down");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(unpublished(productId)).isEqualTo(1);
        List<ProductChangeResponse> published = new ArrayList<>();
        drain(published);
        assertThat(published).extracting(ProductChangeResponse::productId).contains(productId);
        assertThat(unpublished(productId)).isZero();
    }

    @Test
    void publishRunsOutsideTransactionAndLeaseFencingRejectsStaleWorker() {
        UUID productId = newProduct("outbox-lease-probe");
        UUID lease = UUID.randomUUID();
        var claimed = eventRows.claim(1000, lease, Duration.ofSeconds(30));
        assertThat(claimed).isNotEmpty();
        List<Long> ids = claimed.stream().map(row -> row.eventId()).toList();
        assertThat(eventRows.claim(1000, UUID.randomUUID(), Duration.ofSeconds(30))).isEmpty();
        assertThat(eventRows.markPublished(ids, UUID.randomUUID())).isZero();
        assertThat(eventRows.releaseLease(ids, UUID.randomUUID())).isZero();
        assertThat(eventRows.markPublished(ids, lease)).isEqualTo(ids.size());
        assertThat(unpublished(productId)).isZero();
        newProduct("outbox-tx-probe");

        List<ProductChangeResponse> published = new ArrayList<>();
        events.relay(1000, batch -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            published.addAll(batch);
        });
        assertThat(published).isNotEmpty();
    }

    private int drain(List<ProductChangeResponse> sink) {
        int total = 0;
        int relayed;
        do {
            relayed = events.relay(1000, sink::addAll);
            total += relayed;
        } while (relayed > 0);
        return total;
    }

    private UUID newProduct(String name) {
        UUID sellerId = sellerService.createSeller().sellerId();
        return productService.createProduct(sellerId, new ProductRequest.CreateProduct(name, "desc")).productId();
    }

    private int eventCount(UUID productId) {
        return jdbc.queryForObject("SELECT count(*) FROM product_change_event WHERE product_id = ?", Integer.class,
                productId);
    }

    private int unpublished(UUID productId) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM product_change_event WHERE product_id = ? AND published_at IS NULL",
                Integer.class, productId);
    }
}
