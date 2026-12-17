package com.atlas.order;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.admission.dto.request.AdmissionRequest;
import com.atlas.admission.service.AdmissionService;
import com.atlas.admission.service.CampaignService;
import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.inventory.dto.response.InventoryResponse;
import com.atlas.inventory.model.ReservationStatus;
import com.atlas.inventory.service.InventoryService;
import com.atlas.order.dto.response.OrderViewResponse;
import com.atlas.order.model.OrderState;
import com.atlas.order.model.PaymentProcessOutcome;
import com.atlas.order.model.PaymentProcessStatus;
import com.atlas.order.persistence.projection.PaymentProcessRecord;
import com.atlas.order.repository.PaymentProcessRepository;
import com.atlas.order.service.OrderFulfillmentService;
import com.atlas.order.service.OrderPaymentProcessService;
import com.atlas.order.service.OrderService;
import com.atlas.payment.PayPalIntegrationTestSupport;
import com.atlas.payment.dto.response.PaymentResponse;
import com.atlas.payment.service.PaymentService;
import com.atlas.support.SharedPostgresContainer;
import java.math.BigDecimal;
import java.time.Duration;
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
        "atlas.order.payment-process.enabled=true",
        "atlas.scheduling.enabled=false",
        "atlas.admission.expiry-poll-interval=PT24H",
        "atlas.orders.expiry-poll-interval=PT24H"
})
class OrderPaymentProcessIntegrationTest extends PayPalIntegrationTestSupport {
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

    @Autowired private OrderPaymentProcessService processes;
    @Autowired private PaymentProcessRepository processRepository;
    @Autowired private PaymentService payments;
    @Autowired private OrderFulfillmentService fulfillments;
    @Autowired private OrderService orders;
    @Autowired private SellerService sellers;
    @Autowired private ProductService products;
    @Autowired private CampaignService campaigns;
    @Autowired private AdmissionService admission;
    @Autowired private InventoryService inventory;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void captureProcessCompletesSettlementInventoryFinalizeAndIsIdempotent() {
        TestOrder fixture = createOrder();
        PaymentResponse attempt = payments.prepareInitial(fixture.order().orderId(),
                BigDecimal.valueOf(1000));
        Instant now = Instant.now();

        processes.schedule(fixture.order().orderId(), attempt.attemptId(), PaymentProcessOutcome.PAID,
                true, now);
        assertThat(processes.process(fixture.order().orderId())).isTrue();

        PaymentProcessRecord done = processRepository.find(fixture.order().orderId()).orElseThrow();
        assertThat(done.status()).isEqualTo(PaymentProcessStatus.DONE);
        assertThat(done.completedSteps()).isEqualTo(done.requiredSteps());
        assertThat(orders.find(fixture.order().orderId()).state()).isEqualTo(OrderState.PAID);
        assertThat(fulfillments.find(fixture.order().orderId())).isNotNull();
        assertThat(inventory.findReservations(fixture.order().orderId()))
                .extracting(InventoryResponse.Reservation::status)
                .containsOnly(ReservationStatus.CLAIMED);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM settlement_journal WHERE source_order_id = ? AND source_attempt_id = ?",
                Integer.class, fixture.order().orderId(), attempt.attemptId())).isEqualTo(1);

        assertThat(processes.process(fixture.order().orderId())).isFalse();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM settlement_journal WHERE source_order_id = ? AND source_attempt_id = ?",
                Integer.class, fixture.order().orderId(), attempt.attemptId())).isEqualTo(1);
    }

    @Test
    void orderServiceCapturedPaymentCompletesThroughProcessManager() {
        TestOrder fixture = createOrder();

        OrderViewResponse.Order pending = orders.submitPayment(fixture.order().orderId());
        assertThat(pending.state()).isEqualTo(OrderState.PAYMENT_PENDING);
        OrderViewResponse.Order paid = orders.reconcilePayment(fixture.order().orderId(),
                "process-capture-" + fixture.order().orderId());

        assertThat(paid.state()).isEqualTo(OrderState.PAID);
        assertThat(processRepository.find(fixture.order().orderId()).orElseThrow().status())
                .isEqualTo(PaymentProcessStatus.DONE);
        assertThat(inventory.findReservations(fixture.order().orderId()))
                .extracting(InventoryResponse.Reservation::status)
                .containsOnly(ReservationStatus.CLAIMED);
    }

    @Test
    void failedStepStaysPendingAndCanBeRecoveredAfterReschedulingFacts() {
        TestOrder fixture = createOrder();
        Instant now = Instant.now();
        processes.schedule(fixture.order().orderId(), null, PaymentProcessOutcome.PAID, true, now);

        assertThat(processes.process(fixture.order().orderId())).isFalse();
        PaymentProcessRecord pending = processRepository.find(fixture.order().orderId()).orElseThrow();
        assertThat(pending.status()).isEqualTo(PaymentProcessStatus.PENDING);
        assertThat(pending.attempts()).isEqualTo(1);
        assertThat(pending.completedSteps()).isZero();
        assertThat(pending.lastErrorCode()).isNotBlank();
        assertThat(orders.find(fixture.order().orderId()).state()).isEqualTo(OrderState.RESERVED);
        assertThat(processes.process(fixture.order().orderId())).isFalse();

        PaymentResponse attempt = payments.prepareInitial(fixture.order().orderId(),
                BigDecimal.valueOf(1000));
        processes.schedule(fixture.order().orderId(), attempt.attemptId(), PaymentProcessOutcome.PAID,
                true, now);
        assertThat(processes.process(fixture.order().orderId())).isTrue();
        assertThat(orders.find(fixture.order().orderId()).state()).isEqualTo(OrderState.PAID);
        assertThat(processRepository.find(fixture.order().orderId()).orElseThrow().status())
                .isEqualTo(PaymentProcessStatus.DONE);
    }

    @Test
    void replayingCompletedStepsAfterLostLeaseDoesNotRepeatFinancialEffects() {
        TestOrder fixture = createOrder();
        PaymentResponse attempt = payments.prepareInitial(fixture.order().orderId(),
                BigDecimal.valueOf(1000));
        processes.schedule(fixture.order().orderId(), attempt.attemptId(), PaymentProcessOutcome.PAID,
                true, Instant.now());
        assertThat(processes.process(fixture.order().orderId())).isTrue();

        jdbc.update("""
                UPDATE order_payment_process
                SET status = 'PENDING', completed_steps = 0, lease_token = NULL, lease_until = NULL,
                    next_attempt_at = now() - interval '1 minute'
                WHERE order_id = ?
                """, fixture.order().orderId());
        assertThat(processes.process(fixture.order().orderId())).isTrue();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM settlement_journal WHERE source_order_id = ? AND source_attempt_id = ?",
                Integer.class, fixture.order().orderId(), attempt.attemptId())).isEqualTo(1);
        assertThat(orders.find(fixture.order().orderId()).state()).isEqualTo(OrderState.PAID);
    }

    @Test
    void conflictingOutcomeDoesNotRewriteExistingProcess() {
        TestOrder fixture = createOrder();
        Instant now = Instant.now();
        processes.schedule(fixture.order().orderId(), null, PaymentProcessOutcome.PAID, true, now);
        jdbc.update("UPDATE order_payment_process SET completed_steps = 1 WHERE order_id = ?",
                fixture.order().orderId());

        processes.schedule(fixture.order().orderId(), null, PaymentProcessOutcome.CANCELLED, true, now);

        PaymentProcessRecord record = processRepository.find(fixture.order().orderId()).orElseThrow();
        assertThat(record.outcome()).isEqualTo(PaymentProcessOutcome.PAID);
        assertThat(record.completedSteps()).isEqualTo(1);
    }

    @Test
    void cancelledProcessReleasesInventoryAndFinalizesOrder() {
        TestOrder fixture = createOrder();
        processes.schedule(fixture.order().orderId(), null, PaymentProcessOutcome.CANCELLED, true,
                Instant.now());

        assertThat(processes.process(fixture.order().orderId())).isTrue();
        assertThat(orders.find(fixture.order().orderId()).state()).isEqualTo(OrderState.CANCELLED);
        assertThat(inventory.findReservations(fixture.order().orderId()))
                .extracting(InventoryResponse.Reservation::status)
                .containsOnly(ReservationStatus.RELEASED);
        assertThat(processRepository.find(fixture.order().orderId()).orElseThrow().status())
                .isEqualTo(PaymentProcessStatus.DONE);
    }

    private TestOrder createOrder() {
        UUID sellerId = sellers.createSeller().sellerId();
        String skuId = "sku-" + UUID.randomUUID();
        CatalogResponse.Product product = products.createProduct(sellerId,
                new ProductRequest.CreateProduct("process product " + skuId, null));
        products.registerSku(sellerId, product.productId(),
                new ProductRequest.RegisterSellerSku(skuId, 1000, 10));
        admission.configureSellerSkuPolicy(
                new AdmissionRequest.ConfigureSellerSkuPolicy(sellerId, skuId, 1));
        var campaign = campaigns.create(new AdmissionRequest.CreateCampaign(
                sellerId, skuId, Duration.ofMinutes(5)));
        campaigns.open(campaign.campaignId());
        var ticket = admission.join(new AdmissionRequest.JoinQueue(campaign.campaignId(), skuId,
                "buyer-" + UUID.randomUUID(), "join-" + UUID.randomUUID()));
        OrderViewResponse.Order order = orders.startCheckout(campaign.campaignId(), ticket.ticketId());
        return new TestOrder(order, ticket.ticketId());
    }

    private record TestOrder(OrderViewResponse.Order order, UUID ticketId) {
    }
}
