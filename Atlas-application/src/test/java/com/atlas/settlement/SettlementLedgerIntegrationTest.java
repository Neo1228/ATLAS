package com.atlas.settlement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.settlement.dto.request.SettlementPostingRequest;
import com.atlas.order.dto.response.OrderViewResponse;
import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.order.service.CartService;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.inventory.model.ReservationStatus;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.model.OrderState;
import com.atlas.order.service.CartCheckoutService;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.order.service.OrderService;
import com.atlas.payment.PayPalIntegrationTestSupport;
import com.atlas.payment.model.PaymentState;
import com.atlas.payment.service.PaymentService;
import com.atlas.settlement.service.SettlementService;
import com.atlas.support.SharedPostgresContainer;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest
class SettlementLedgerIntegrationTest extends PayPalIntegrationTestSupport {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create()
            .withDatabaseName("atlas")
            .withUsername("atlas")
            .withPassword("atlas");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
    }

    @Autowired private SellerService sellers;
    @Autowired private ProductService products;
    @Autowired private CartService carts;
    @Autowired private CartCheckoutService checkouts;
    @Autowired private OrderService orders;
    @Autowired private CheckoutPaymentService checkoutPayments;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PaymentService payments;
    @Autowired private SettlementService settlement;

    @Test
    void confirmedCapturePostsBalancedGrossEntriesAndReplayIsIdempotent() {
        UUID sellerId = sellers.createSeller().sellerId();
        String skuId = registerSku(sellerId, 125, 5);
        String buyerRef = "settlement-buyer-" + UUID.randomUUID();
        carts.setItemQuantity(sellerId, buyerRef, skuId, 2);
        CheckoutResponse checkout = checkouts.checkout(buyerRef, "settlement-" + UUID.randomUUID());
        CheckoutResponse authorizationPending = checkoutPayments.submit(checkout.checkoutId());
        assertThat(authorizationPending.paymentState()).isEqualTo(PaymentState.AUTHORIZATION_PENDING);
        String providerOrderId = authorizationPending.paymentApprovalUrl()
                .substring(authorizationPending.paymentApprovalUrl().lastIndexOf('/') + 1);
        CheckoutResponse completed = checkoutPayments.completeApproval(checkout.checkoutId(), providerOrderId);
        OrderViewResponse.Order paid = completed.orders().get(0);

        assertThat(paid.state()).isEqualTo(OrderState.PAID);
        assertThat(paid.paymentState()).isEqualTo(PaymentState.CAPTURED);
        assertThat(journalCount(paid.paymentAttemptId())).isEqualTo(1);
        assertThat(entries(paid.paymentAttemptId())).containsExactly(
                new Entry("PSP_CLEARING", "DEBIT", 250),
                new Entry("SELLER_PAYABLE", "CREDIT", 250));

        OrderViewResponse.Order replayed = checkoutPayments.reconcile(checkout.checkoutId(), "paid-replay-" + checkout.checkoutId()).orders().get(0);

        assertThat(replayed.state()).isEqualTo(OrderState.PAID);
        assertThat(journalCount(paid.paymentAttemptId())).isEqualTo(1);
        assertThat(entries(paid.paymentAttemptId())).hasSize(2);
    }

    @Test
    void declinedPaymentDoesNotCreateSettlementJournal() {
        UUID sellerId = sellers.createSeller().sellerId();
        String skuId = registerSku(sellerId, 300, 2);
        String buyerRef = "declined-settlement-buyer-" + UUID.randomUUID();
        carts.setItemQuantity(sellerId, buyerRef, skuId, 1);
        CheckoutResponse checkout = checkouts.checkout(buyerRef, "declined-settlement-" + UUID.randomUUID());

        CheckoutResponse authorizationPending = checkoutPayments.submit(checkout.checkoutId());
        assertThat(authorizationPending.paymentState()).isEqualTo(PaymentState.AUTHORIZATION_PENDING);
        String providerOrderId = authorizationPending.paymentApprovalUrl()
                .substring(authorizationPending.paymentApprovalUrl().lastIndexOf('/') + 1);
        queueAuthorizationStatus("DENIED");
        CheckoutResponse declinedCheckout = checkoutPayments.completeApproval(checkout.checkoutId(), providerOrderId);
        OrderViewResponse.Order declined = declinedCheckout.orders().get(0);

        assertThat(declined.paymentState()).isEqualTo(PaymentState.DECLINED);
        assertThat(declined.paymentAttemptId()).isNotNull();
        assertThat(journalCount(declined.paymentAttemptId())).isZero();
    }

    @Test
    void failedSecondEntryRollsBackOrderAndLedgerThenReconciliationRetries() {
        UUID sellerId = sellers.createSeller().sellerId();
        String skuId = registerSku(sellerId, 350, 2);
        String buyerRef = "settlement-retry-buyer-" + UUID.randomUUID();
        carts.setItemQuantity(sellerId, buyerRef, skuId, 1);
        CheckoutResponse checkout = checkouts.checkout(buyerRef, "settlement-retry-" + UUID.randomUUID());

        CheckoutResponse authorizationPending = checkoutPayments.submit(checkout.checkoutId());
        assertThat(authorizationPending.paymentState()).isEqualTo(PaymentState.AUTHORIZATION_PENDING);
        String providerOrderId = authorizationPending.paymentApprovalUrl()
                .substring(authorizationPending.paymentApprovalUrl().lastIndexOf('/') + 1);
        OrderViewResponse.Order pending = authorizationPending.orders().get(0);
        assertThat(pending.paymentAttemptId()).isNotNull();
        jdbc.execute("""
                CREATE OR REPLACE FUNCTION fail_seller_payable_entry() RETURNS TRIGGER AS $$
                BEGIN
                    IF NEW.account_code = 'SELLER_PAYABLE' THEN
                        RAISE EXCEPTION 'simulated settlement entry failure';
                    END IF;
                    RETURN NEW;
                END;
                $$ LANGUAGE plpgsql
                """);
        jdbc.execute("""
                CREATE TRIGGER fail_seller_payable_entry
                BEFORE INSERT ON settlement_entry
                FOR EACH ROW EXECUTE FUNCTION fail_seller_payable_entry()
                """);
        try {
        assertThatThrownBy(() -> checkoutPayments.completeApproval(checkout.checkoutId(), providerOrderId))
                .isInstanceOf(RuntimeException.class);
            assertThat(journalCount(pending.paymentAttemptId())).isZero();
            OrderViewResponse.Order unchanged = orders.find(pending.orderId());
            assertThat(unchanged.state()).isEqualTo(OrderState.PAYMENT_PENDING);
            assertThat(unchanged.paymentState()).isEqualTo(PaymentState.CAPTURED);
            assertThat(unchanged.inventoryState()).isEqualTo(ReservationStatus.RESERVED);
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS fail_seller_payable_entry ON settlement_entry");
            jdbc.execute("DROP FUNCTION IF EXISTS fail_seller_payable_entry()");
        }

        OrderViewResponse.Order recovered = checkoutPayments.reconcile(
                checkout.checkoutId(), "settlement-downstream-" + checkout.checkoutId()).orders().get(0);
        assertThat(recovered.state()).isEqualTo(OrderState.PAID);
        assertThat(journalCount(recovered.paymentAttemptId())).isEqualTo(1);
        assertThat(entries(recovered.paymentAttemptId())).containsExactly(
                new Entry("PSP_CLEARING", "DEBIT", 350),
                new Entry("SELLER_PAYABLE", "CREDIT", 350));
    }

    @Test
    void concurrentReplayCreatesOnlyOneBalancedJournal() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        UUID sellerId = UUID.randomUUID();
        SettlementPostingRequest.Capture request = new SettlementPostingRequest.Capture(orderId, attemptId, sellerId, 4_500);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?> first = executor.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Start latch timed out");
                settlement.recordCapture(request);
                return null;
            });
            Future<?> second = executor.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Start latch timed out");
                settlement.recordCapture(request);
                return null;
            });
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }

        assertThat(journalCount(attemptId)).isEqualTo(1);
        assertThat(entries(attemptId)).containsExactly(
                new Entry("PSP_CLEARING", "DEBIT", 4_500),
                new Entry("SELLER_PAYABLE", "CREDIT", 4_500));
    }

    private String registerSku(UUID sellerId, long priceWon, int initialStock) {
        var product = products.createProduct(sellerId, new ProductRequest.CreateProduct("Ledger test product", null));
        String skuId = "ledger-" + UUID.randomUUID();
        products.registerSku(sellerId, product.productId(), new ProductRequest.RegisterSellerSku(skuId, priceWon, initialStock));
        return skuId;
    }

    private int journalCount(UUID attemptId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM settlement_journal WHERE source_attempt_id = ?",
                Integer.class, attemptId);
    }

    private List<Entry> entries(UUID attemptId) {
        return jdbc.query("""
                SELECT entry.account_code, entry.entry_side, entry.amount_won
                FROM settlement_entry entry
                JOIN settlement_journal journal ON journal.journal_id = entry.journal_id
                WHERE journal.source_attempt_id = ?
                ORDER BY entry.account_code
                """, (resultSet, rowNum) -> new Entry(
                resultSet.getString("account_code"), resultSet.getString("entry_side"),
                resultSet.getLong("amount_won")), attemptId);
    }

    private record Entry(String accountCode, String side, long amountWon) { }
}
