package com.atlas.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.inventory.dto.response.InventoryResponse;
import com.atlas.inventory.model.ReservationStatus;
import com.atlas.inventory.service.InventoryService;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.exception.OrderException;
import com.atlas.order.model.BuyerCheckoutState;
import com.atlas.order.model.OrderState;
import com.atlas.order.model.PaymentProcessOutcome;
import com.atlas.order.model.PaymentProcessStatus;
import com.atlas.order.persistence.projection.CheckoutPaymentProcessRecord;
import com.atlas.order.repository.CheckoutPaymentProcessRepository;
import com.atlas.order.service.CartCheckoutService;
import com.atlas.order.service.CartService;
import com.atlas.order.service.CheckoutPaymentProcessService;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.payment.dto.response.PaymentResponse;
import com.atlas.payment.service.PaymentService;
import com.atlas.support.SharedPostgresContainer;
import java.math.BigDecimal;
import java.time.Instant;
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

@Testcontainers
@SpringBootTest(properties = {
        "atlas.checkout.payment-process.enabled=true",
        "atlas.scheduling.enabled=false",
        "atlas.admission.expiry-poll-interval=PT24H",
        "atlas.orders.expiry-poll-interval=PT24H"
})
class CheckoutPaymentProcessIntegrationTest {
    @Container
    private static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create()
            .withDatabaseName("atlas");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("spring.datasource.hikari.connection-init-sql", () -> "SET lock_timeout TO '2s'");
    }

    @Autowired private CheckoutPaymentProcessService processes;
    @Autowired private CheckoutPaymentService checkoutPayments;
    @Autowired private CheckoutPaymentProcessRepository processRepository;
    @Autowired private PaymentService payments;
    @Autowired private CartService carts;
    @Autowired private CartCheckoutService cartCheckouts;
    @Autowired private SellerService sellers;
    @Autowired private ProductService products;
    @Autowired private InventoryService inventory;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void captureProcessCompletesSettlementInventoryAndIsIdempotent() {
        TestCheckout fixture = createCheckout();
        PaymentResponse attempt = payments.prepareCheckout(fixture.checkoutId(),
                BigDecimal.valueOf(fixture.totalWon()));
        processes.schedule(fixture.checkoutId(), attempt.attemptId(), PaymentProcessOutcome.PAID, Instant.now());

        assertThat(processes.process(fixture.checkoutId())).isTrue();
        CheckoutPaymentProcessRecord done = processRepository.find(fixture.checkoutId()).orElseThrow();
        assertThat(done.status()).isEqualTo(PaymentProcessStatus.DONE);
        assertThat(done.completedSteps()).isEqualTo(done.requiredSteps());
        assertThat(checkoutState(fixture.checkoutId())).isEqualTo(BuyerCheckoutState.PAID);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM purchase_order WHERE order_id = ? AND state = 'PAID'",
                Integer.class, fixture.orderId())).isEqualTo(1);
        assertThat(inventory.findReservations(fixture.orderId()))
                .extracting(InventoryResponse.Reservation::status)
                .containsOnly(ReservationStatus.CLAIMED);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM settlement_journal WHERE checkout_id = ? AND source_attempt_id = ?",
                Integer.class, fixture.checkoutId(), attempt.attemptId())).isEqualTo(1);

        assertThat(processes.process(fixture.checkoutId())).isFalse();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM settlement_journal WHERE checkout_id = ? AND source_attempt_id = ?",
                Integer.class, fixture.checkoutId(), attempt.attemptId())).isEqualTo(1);
    }

    @Test
    void failedStepStaysPendingAndRecoversAfterReschedulingFacts() {
        TestCheckout fixture = createCheckout();
        Instant now = Instant.now();
        processes.schedule(fixture.checkoutId(), null, PaymentProcessOutcome.PAID, now);

        assertThat(processes.process(fixture.checkoutId())).isFalse();
        CheckoutPaymentProcessRecord pending = processRepository.find(fixture.checkoutId()).orElseThrow();
        assertThat(pending.status()).isEqualTo(PaymentProcessStatus.PENDING);
        assertThat(pending.attempts()).isEqualTo(1);
        assertThat(pending.completedSteps()).isZero();
        assertThat(pending.lastErrorCode()).isNotBlank();
        assertThat(processes.process(fixture.checkoutId())).isFalse();

        PaymentResponse attempt = payments.prepareCheckout(fixture.checkoutId(),
                BigDecimal.valueOf(fixture.totalWon()));
        processes.schedule(fixture.checkoutId(), attempt.attemptId(), PaymentProcessOutcome.PAID, now);
        assertThat(processes.process(fixture.checkoutId())).isTrue();
        assertThat(checkoutState(fixture.checkoutId())).isEqualTo(BuyerCheckoutState.PAID);
    }

    @Test
    void replayingCompletedStepsAfterLostLeaseDoesNotRepeatFinancialEffects() {
        TestCheckout fixture = createCheckout();
        PaymentResponse attempt = payments.prepareCheckout(fixture.checkoutId(),
                BigDecimal.valueOf(fixture.totalWon()));
        processes.schedule(fixture.checkoutId(), attempt.attemptId(), PaymentProcessOutcome.PAID, Instant.now());
        assertThat(processes.process(fixture.checkoutId())).isTrue();

        jdbc.update("""
                UPDATE checkout_payment_process
                SET status = 'PENDING', completed_steps = 0, lease_token = NULL, lease_until = NULL,
                    next_attempt_at = now() - interval '1 minute'
                WHERE checkout_id = ?
                """, fixture.checkoutId());
        assertThat(processes.process(fixture.checkoutId())).isTrue();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM settlement_journal WHERE checkout_id = ? AND source_attempt_id = ?",
                Integer.class, fixture.checkoutId(), attempt.attemptId())).isEqualTo(1);
        assertThat(checkoutState(fixture.checkoutId())).isEqualTo(BuyerCheckoutState.PAID);
    }

    @Test
    void localReservedCancellationCompletesThroughProcessManager() {
        TestCheckout fixture = createCheckout();

        CheckoutResponse cancelled = checkoutPayments.cancel(fixture.checkoutId(), "cancel-process-key");

        assertThat(cancelled.state()).isEqualTo(BuyerCheckoutState.CANCELLED);
        assertThat(checkoutState(fixture.checkoutId())).isEqualTo(BuyerCheckoutState.CANCELLED);
        assertThat(jdbc.queryForObject("SELECT state FROM purchase_order WHERE order_id = ?",
                String.class, fixture.orderId())).isEqualTo("CANCELLED");
        assertThat(inventory.findReservations(fixture.orderId()))
                .extracting(InventoryResponse.Reservation::status)
                .containsOnly(ReservationStatus.RELEASED);
        assertThat(processRepository.find(fixture.checkoutId()).orElseThrow().status())
                .isEqualTo(PaymentProcessStatus.DONE);
    }

    @Test
    void expiredCheckoutSubmissionCompletesExpiryThroughProcessManager() {
        TestCheckout fixture = createCheckout();
        jdbc.update("UPDATE purchase_order SET checkout_expires_at = now() - interval '1 second' WHERE order_id = ?",
                fixture.orderId());

        assertThatThrownBy(() -> checkoutPayments.submit(fixture.checkoutId()))
                .isInstanceOf(OrderException.class);

        assertThat(checkoutState(fixture.checkoutId())).isEqualTo(BuyerCheckoutState.EXPIRED);
        assertThat(jdbc.queryForObject("SELECT state FROM purchase_order WHERE order_id = ?",
                String.class, fixture.orderId())).isEqualTo("EXPIRED");
        assertThat(inventory.findReservations(fixture.orderId()))
                .extracting(InventoryResponse.Reservation::status)
                .containsOnly(ReservationStatus.RELEASED);
        assertThat(processRepository.find(fixture.checkoutId()).orElseThrow().status())
                .isEqualTo(PaymentProcessStatus.DONE);
    }

    @Test
    void localCheckoutExpiryCompletesThroughProcessManager() {
        TestCheckout fixture = createCheckout();
        jdbc.update("UPDATE purchase_order SET checkout_expires_at = now() - interval '1 second' WHERE order_id = ?",
                fixture.orderId());

        assertThat(checkoutPayments.expireDueCheckouts()).isPositive();

        assertThat(checkoutState(fixture.checkoutId())).isEqualTo(BuyerCheckoutState.EXPIRED);
        assertThat(jdbc.queryForObject("SELECT state FROM purchase_order WHERE order_id = ?",
                String.class, fixture.orderId())).isEqualTo("EXPIRED");
        assertThat(inventory.findReservations(fixture.orderId()))
                .extracting(InventoryResponse.Reservation::status)
                .containsOnly(ReservationStatus.RELEASED);
        assertThat(processRepository.find(fixture.checkoutId()).orElseThrow().status())
                .isEqualTo(PaymentProcessStatus.DONE);
    }

    @Test
    void cancelledProcessReleasesInventoryAndFinalizesCheckout() {
        TestCheckout fixture = createCheckout();
        processes.schedule(fixture.checkoutId(), null, PaymentProcessOutcome.CANCELLED, Instant.now());

        assertThat(processes.process(fixture.checkoutId())).isTrue();
        assertThat(checkoutState(fixture.checkoutId())).isEqualTo(BuyerCheckoutState.CANCELLED);
        assertThat(jdbc.queryForObject("SELECT state FROM purchase_order WHERE order_id = ?",
                String.class, fixture.orderId())).isEqualTo("CANCELLED");
        assertThat(inventory.findReservations(fixture.orderId()))
                .extracting(InventoryResponse.Reservation::status)
                .containsOnly(ReservationStatus.RELEASED);
        assertThat(processRepository.find(fixture.checkoutId()).orElseThrow().status())
                .isEqualTo(PaymentProcessStatus.DONE);
    }

    private TestCheckout createCheckout() {
        UUID sellerId = sellers.createSeller().sellerId();
        String skuId = "sku-" + UUID.randomUUID();
        CatalogResponse.Product product = products.createProduct(sellerId,
                new ProductRequest.CreateProduct("checkout process product " + skuId, null));
        products.registerSku(sellerId, product.productId(),
                new ProductRequest.RegisterSellerSku(skuId, 1000, 10));
        String buyerRef = "buyer-" + UUID.randomUUID();
        carts.setItemQuantity(sellerId, buyerRef, skuId, 1);
        CheckoutResponse checkout = cartCheckouts.checkout(buyerRef, "checkout-" + UUID.randomUUID());
        return new TestCheckout(checkout.checkoutId(), checkout.orders().getFirst().orderId(), checkout.totalWon());
    }

    private BuyerCheckoutState checkoutState(UUID checkoutId) {
        return BuyerCheckoutState.valueOf(jdbc.queryForObject(
                "SELECT state FROM buyer_checkout WHERE checkout_id = ?", String.class, checkoutId));
    }

    private record TestCheckout(UUID checkoutId, UUID orderId, long totalWon) {
    }
}
