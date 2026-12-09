package com.atlas.schema;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.order.persistence.entity.PurchaseOrder;
import com.atlas.order.persistence.projection.ClaimCompensationRow;
import com.atlas.order.repository.OrderRefundRepository;
import com.atlas.order.repository.OrderRepository;
import com.atlas.payment.repository.PaymentRefundRepository;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * EXP-178: 큰 표에서 읽는 양이 표 크기나 cursor 깊이에 비례하던 읽기 경로 네 개가 실제 repository 메서드로 좁은 범위만
 * 읽는지 검증한다. 시간 대신 {@code pg_stat_statements} 가 문장별로 센 shared buffer 접근 수를 본다. 같은 메서드가
 * 고치기 전에는 cursor 깊이만큼, 표 전체 scan 만큼 읽어 이 테스트가 실패한다. 문장이 끝나면 곧바로 집계되므로
 * backend 통계처럼 내보내는 시점을 기다릴 필요가 없다.
 *
 * <p>FK 와 trigger 는 시드할 때만 끈다(읽기 계획만 보는 시험이라 행의 관계는 필요 없다).
 */
@Testcontainers
@SpringBootTest
class HotTableReadPathIntegrationTest {
    private static final int SELLER_ORDERS = 30_000;
    private static final int OTHER_ORDERS = 20_000;
    private static final int CURSOR_RANK = 20_000;

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.6")
            .withCommand("postgres", "-c", "shared_preload_libraries=pg_stat_statements")
            .withDatabaseName("atlas")
            .withUsername("atlas")
            .withPassword("atlas");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        registry.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
    }

    @Autowired private JdbcTemplate jdbc;
    @Autowired private OrderRepository orders;
    @Autowired private OrderRefundRepository orderRefunds;
    @Autowired private PaymentRefundRepository paymentRefunds;

    @BeforeEach
    void enableStatementStatistics() {
        jdbc.execute("CREATE EXTENSION IF NOT EXISTS pg_stat_statements");
    }

    @Test
    void sellerAndBuyerOrderPagesReadOnlyThePageNotTheRowsBeforeTheCursor() {
        UUID sellerId = UUID.randomUUID();
        String buyerRef = "keyset-buyer-" + UUID.randomUUID();
        seed("""
                INSERT INTO purchase_order (order_id, seller_id, campaign_id, ticket_id, buyer_ref, state,
                                            checkout_expires_at, created_at, updated_at, order_source)
                SELECT gen_random_uuid(), '%s', gen_random_uuid(), gen_random_uuid(), '%s', 'PAID',
                       now(), timestamptz '2026-01-01' + (g / 2) * interval '1 second', now(), 'CAMPAIGN'
                FROM generate_series(1, %d) g
                """.formatted(sellerId, buyerRef, SELLER_ORDERS), """
                INSERT INTO purchase_order (order_id, seller_id, campaign_id, ticket_id, buyer_ref, state,
                                            checkout_expires_at, created_at, updated_at, order_source)
                SELECT gen_random_uuid(), gen_random_uuid(), gen_random_uuid(), gen_random_uuid(), 'other-' || g,
                       'PAID', now(), timestamptz '2026-01-01' + (g / 2) * interval '1 second', now(), 'CAMPAIGN'
                FROM generate_series(1, %d) g
                """.formatted(OTHER_ORDERS));
        jdbc.execute("ANALYZE purchase_order");
        Cursor cursor = jdbc.queryForObject("""
                SELECT created_at, order_id FROM purchase_order WHERE seller_id = ?
                ORDER BY created_at DESC, order_id DESC OFFSET ? LIMIT 1
                """, (rs, row) -> new Cursor(rs.getTimestamp("created_at").toInstant(),
                rs.getObject("order_id", UUID.class)), sellerId, CURSOR_RANK);
        // created_at 이 두 건씩 같으므로 같은 시각 행의 순서(order_id)까지 지켜야 한 건도 빠지거나 겹치지 않는다
        List<UUID> expected = jdbc.queryForList("""
                SELECT order_id FROM purchase_order WHERE seller_id = ?
                  AND (created_at < ? OR (created_at = ? AND order_id < ?))
                ORDER BY created_at DESC, order_id DESC LIMIT 11
                """, UUID.class, sellerId, Timestamp.from(cursor.createdAt()),
                Timestamp.from(cursor.createdAt()), cursor.orderId());
        resetStatements();
        List<UUID> sellerPage = orders.findSellerOrdersBefore(
                sellerId, cursor.createdAt(), cursor.orderId(), PageRequest.of(0, 11)).stream()
                .map(PurchaseOrder::orderId).toList();

        assertThat(sellerPage).isEqualTo(expected);
        assertThat(blocksRead("%from purchase_order%seller_id=$1%"))
                .as("판매자 다음 페이지가 접근한 buffer 수(고치기 전 1,279)").isLessThan(200);

        Cursor buyerCursor = jdbc.queryForObject("""
                SELECT created_at, order_id FROM purchase_order WHERE buyer_ref = ?
                ORDER BY created_at DESC, order_id DESC OFFSET ? LIMIT 1
                """, (rs, row) -> new Cursor(rs.getTimestamp("created_at").toInstant(),
                rs.getObject("order_id", UUID.class)), buyerRef, CURSOR_RANK);
        resetStatements();
        List<PurchaseOrder> buyerPage = orders.findBuyerOrdersBefore(
                buyerRef, buyerCursor.createdAt(), buyerCursor.orderId(), PageRequest.of(0, 11));

        assertThat(buyerPage).hasSize(11);
        assertThat(buyerPage).allSatisfy(order -> assertThat(order.buyerRef()).isEqualTo(buyerRef));
        assertThat(blocksRead("%from purchase_order%buyer_ref=$1%"))
                .as("구매자 다음 페이지가 접근한 buffer 수").isLessThan(200);
    }

    @Test
    void pendingClaimCompensationDoesNotScanTheRefundTablePerCheckout() {
        seed("""
                INSERT INTO order_refund_request (refund_id, order_id, seller_id, idempotency_key, amount_won,
                                                  refund_status, created_at, payment_refund_status)
                SELECT gen_random_uuid(), gen_random_uuid(), gen_random_uuid(), 'order-refund-' || g, 3000,
                       'FULLY_RECORDED', now(), 'COMPLETED'
                FROM generate_series(1, 60000) g
                """, """
                INSERT INTO buyer_checkout (checkout_id, buyer_ref, idempotency_key, state, total_won, created_at,
                                            updated_at)
                SELECT ('00000000-0000-7000-8000-' || lpad(g::text, 12, '0'))::uuid, 'claim-buyer-' || g,
                       'claim-' || g, 'INVENTORY_CLAIM_PENDING', 1000, now(),
                       timestamptz '2026-01-01' + g * interval '1 minute'
                FROM generate_series(1, 40) g
                """, """
                INSERT INTO purchase_order (order_id, seller_id, buyer_ref, state, checkout_expires_at, created_at,
                                            updated_at, order_source, checkout_id)
                SELECT ('10000000-0000-7000-8000-' || lpad(g::text, 12, '0'))::uuid, gen_random_uuid(),
                       'claim-buyer-' || g, 'INVENTORY_CLAIM_PENDING', now(), now(), now(), 'CART',
                       ('00000000-0000-7000-8000-' || lpad(g::text, 12, '0'))::uuid
                FROM generate_series(1, 40) g
                """, """
                INSERT INTO order_refund_request (refund_id, order_id, seller_id, idempotency_key, amount_won,
                                                  refund_status, created_at, payment_refund_status)
                SELECT gen_random_uuid(), ('10000000-0000-7000-8000-' || lpad(g::text, 12, '0'))::uuid,
                       gen_random_uuid(), 'claim-rejected:00000000-0000-7000-8000-' || lpad(g::text, 12, '0')
                       || CASE WHEN g % 5 = 0 THEN '-r1' ELSE '' END,
                       3000, 'FULLY_RECORDED', now(),
                       CASE g % 4 WHEN 0 THEN 'PENDING' WHEN 1 THEN 'UNKNOWN' ELSE 'COMPLETED' END
                FROM generate_series(1, 20) g
                """);
        jdbc.execute("ANALYZE order_refund_request, buyer_checkout, purchase_order");
        resetStatements();

        List<ClaimCompensationRow> rows = orderRefunds.findPendingClaimCompensations(100);

        assertThat(rows).hasSize(40);
        // 1~20번 checkout 에는 claim-rejected 환불이 있고, 21~40번에는 없다
        assertThat(rows.subList(0, 20)).extracting(ClaimCompensationRow::refundStatus)
                .containsExactly("UNKNOWN", "COMPLETED", "COMPLETED", "PENDING", "UNKNOWN", "COMPLETED", "COMPLETED",
                        "PENDING", "UNKNOWN", "COMPLETED", "COMPLETED", "PENDING", "UNKNOWN", "COMPLETED",
                        "COMPLETED", "PENDING", "UNKNOWN", "COMPLETED", "COMPLETED", "PENDING");
        assertThat(rows.subList(20, 40)).extracting(ClaimCompensationRow::refundStatus)
                .containsOnly("NOT_STARTED");
        assertThat(blocksRead("%order_refund_request refund%from buyer_checkout checkout%"))
                .as("checkout 마다 환불 표를 처음부터 읽은 buffer 수(고치기 전 68,841)").isLessThan(1_000);
    }

    @Test
    void providerReconciliationCandidatesAreServedByThePendingPartialIndex() {
        seed("""
                INSERT INTO payment_refund_operation (refund_operation_id, attempt_id, capture_id, idempotency_key,
                       amount_won, currency, provider_request_id, refund_state, created_at, updated_at)
                SELECT ('01900000-0000-7000-8000-' || lpad(g::text, 12, '0'))::uuid, gen_random_uuid(),
                       'CAP-' || g, 'op-' || g, 3000, 'KRW', gen_random_uuid(),
                       CASE WHEN g IN (30000, 59000) THEN 'PENDING' WHEN g = 45000 THEN 'UNKNOWN' ELSE 'COMPLETED' END,
                       now(), now()
                FROM generate_series(1, 60000) g
                """);
        jdbc.execute("ANALYZE payment_refund_operation");
        resetStatements();

        var candidates = paymentRefunds.listPendingForProviderReconciliation(null, 100);

        assertThat(candidates).hasSize(3);
        assertThat(candidates).extracting(operation -> operation.state().name())
                .containsExactly("PENDING", "UNKNOWN", "PENDING");
        assertThat(blocksRead("%FROM payment_refund_operation%ORDER BY refund_operation_id%"))
                .as("표 전체를 훑은 buffer 수(고치기 전 1,090, V39 없이)").isLessThan(50);
    }

    @Test
    void claimRejectedGaugesReadTheClaimRejectedPartialIndex() {
        seed("""
                INSERT INTO order_refund_request (refund_id, order_id, seller_id, idempotency_key, amount_won,
                                                  refund_status, created_at, payment_refund_status)
                SELECT gen_random_uuid(), gen_random_uuid(), gen_random_uuid(),
                       CASE WHEN g <= 30 THEN 'claim-rejected:gauge-' || g ELSE 'gauge-refund-' || g END,
                       3000, 'FULLY_RECORDED', now(), CASE WHEN g % 3 = 0 THEN 'FAILED' ELSE 'COMPLETED' END
                FROM generate_series(1, 30000) g
                """);
        jdbc.execute("ANALYZE order_refund_request");
        resetStatements();

        long failed = orderRefunds.countClaimRejectedByPaymentStatus("FAILED");

        assertThat(failed).isEqualTo(10);
        assertThat(blocksRead("%count(*) FROM order_refund_request WHERE idempotency_key LIKE%"))
                .as("claim-rejected 가 아닌 FAILED 행까지 읽은 buffer 수(고치기 전 566, V39 없이)").isLessThan(20);
    }

    private void seed(String... statements) {
        jdbc.execute((ConnectionCallback<Void>) connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("SET session_replication_role = replica");
                for (String sql : statements) {
                    statement.execute(sql);
                }
                statement.execute("RESET session_replication_role");
            }
            return null;
        });
    }

    private void resetStatements() {
        jdbc.execute("SELECT pg_stat_statements_reset()");
    }

    private long blocksRead(String queryPattern) {
        Long blocks = jdbc.queryForObject("""
                SELECT COALESCE(sum(shared_blks_hit + shared_blks_read), 0) FROM pg_stat_statements
                WHERE dbid = (SELECT oid FROM pg_database WHERE datname = current_database()) AND regexp_replace(query, '\\s+', ' ', 'g') ILIKE ?
                """, Long.class, queryPattern);
        assertThat(blocks).as("pg_stat_statements 에 %s 문장이 있어야 한다", queryPattern).isPositive();
        return blocks;
    }

    private record Cursor(Instant createdAt, UUID orderId) {
    }
}
