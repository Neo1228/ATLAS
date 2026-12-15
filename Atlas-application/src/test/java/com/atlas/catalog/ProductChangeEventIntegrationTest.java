package com.atlas.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.dto.response.ProductChangeResponse;
import com.atlas.catalog.model.ProductSalesChannel;
import com.atlas.catalog.model.ProductStatus;
import com.atlas.catalog.service.ProductChangeEventService;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.support.SharedPostgresContainer;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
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
        List<ProductChangeResponse> published = new ArrayList<>();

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
