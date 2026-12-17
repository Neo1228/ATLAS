package com.atlas.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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
import com.atlas.order.service.OrderPaymentProcessService;
import com.atlas.order.service.OrderService;
import com.atlas.payment.dto.response.PaymentProviderResponse;
import com.atlas.payment.model.PaymentState;
import com.atlas.payment.provider.PaymentProvider;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** 주문 취소의 provider void 진행 상태와 캡처 경쟁 재계획을 검증한다. */
@Testcontainers
@SpringBootTest(properties = {
        "atlas.order.payment-process.enabled=true",
        "atlas.order.payment-process.retry-base=PT0S",
        "atlas.scheduling.enabled=false",
        "atlas.admission.expiry-poll-interval=PT24H",
        "atlas.orders.expiry-poll-interval=PT24H",
        "atlas.payment.recovery.worker.enabled=false"
})
class OrderCancelProviderVoidIntegrationTest {
    @Container
    private static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create()
            .withDatabaseName("atlas");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @MockitoBean private PaymentProvider provider;
    @Autowired private OrderPaymentProcessService processes;
    @Autowired private PaymentProcessRepository processRepository;
    @Autowired private PaymentService payments;
    @Autowired private OrderService orders;
    @Autowired private SellerService sellers;
    @Autowired private ProductService products;
    @Autowired private CampaignService campaigns;
    @Autowired private AdmissionService admission;
    @Autowired private InventoryService inventory;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void cancelWithAuthorizedPaymentDefersWhenProviderVoidIsPendingAndResumes() {
        when(provider.requiresFxSnapshot()).thenReturn(false);
        when(provider.providerCurrency()).thenReturn("KRW");
        when(provider.perform(any())).thenReturn(
                new PaymentProviderResponse(PaymentProviderResponse.Outcome.PENDING, null, null, null, null),
                new PaymentProviderResponse(PaymentProviderResponse.Outcome.VOIDED, null, null, null, null));
        UUID orderId = authorizedOrder();

        OrderViewResponse.Order pending = orders.cancel(orderId, "cancel-order-void-pending");

        assertThat(pending.state()).isEqualTo(OrderState.CANCEL_PENDING);
        PaymentProcessRecord deferred = processRepository.find(orderId).orElseThrow();
        assertThat(deferred.status()).isEqualTo(PaymentProcessStatus.PENDING);
        assertThat(deferred.outcome()).isEqualTo(PaymentProcessOutcome.CANCELLED);
        assertThat(deferred.requiredSteps() & 32).isEqualTo(32);
        assertThat(deferred.lastErrorCode()).isEqualTo("PROVIDER_VOID_PENDING");
        assertThat(deferred.leaseToken()).isNull();
        assertThat(attemptState(orderId)).isEqualTo(PaymentState.VOID_PENDING);

        jdbc.update("UPDATE order_payment_process SET next_attempt_at = now() - interval '1 second' WHERE order_id = ?",
                orderId);
        assertThat(processes.process(orderId)).isTrue();

        assertThat(orders.find(orderId).state()).isEqualTo(OrderState.CANCELLED);
        assertThat(attemptState(orderId)).isEqualTo(PaymentState.VOIDED);
        assertThat(inventory.findReservations(orderId))
                .extracting(InventoryResponse.Reservation::status)
                .containsOnly(ReservationStatus.RELEASED);
        verify(provider, times(2)).perform(any());
        PaymentProcessRecord done = processRepository.find(orderId).orElseThrow();
        assertThat(done.status()).isEqualTo(PaymentProcessStatus.DONE);
        assertThat(done.completedSteps()).isEqualTo(done.requiredSteps());
    }

    @Test
    void providerVoidStepReplansToPaidWhenCaptureAlreadyCompleted() {
        UUID orderId = authorizedOrder();
        UUID attemptId = attemptId(orderId);
        processes.schedule(orderId, attemptId, PaymentProcessOutcome.CANCELLED, true, Instant.now());
        jdbc.update("""
                UPDATE payment_attempt
                SET state = 'CAPTURED', payment_phase = 'CAPTURE', authorization_active = false,
                    provider_capture_id = 'CAP-ALREADY-DONE'
                WHERE order_id = ?
                """, orderId);

        assertThat(processes.process(orderId)).isTrue();

        assertThat(orders.find(orderId).state()).isEqualTo(OrderState.PAID);
        assertThat(attemptState(orderId)).isEqualTo(PaymentState.CAPTURED);
        assertThat(inventory.findReservations(orderId))
                .extracting(InventoryResponse.Reservation::status)
                .containsOnly(ReservationStatus.CLAIMED);
        PaymentProcessRecord done = processRepository.find(orderId).orElseThrow();
        assertThat(done.outcome()).isEqualTo(PaymentProcessOutcome.PAID);
        assertThat(done.status()).isEqualTo(PaymentProcessStatus.DONE);
    }

    private UUID authorizedOrder() {
        UUID sellerId = sellers.createSeller().sellerId();
        String skuId = "sku-" + UUID.randomUUID();
        CatalogResponse.Product product = products.createProduct(sellerId,
                new ProductRequest.CreateProduct("order provider void " + skuId, null));
        products.registerSku(sellerId, product.productId(),
                new ProductRequest.RegisterSellerSku(skuId, 1000, 10));
        admission.configureSellerSkuPolicy(new AdmissionRequest.ConfigureSellerSkuPolicy(sellerId, skuId, 1));
        var campaign = campaigns.create(new AdmissionRequest.CreateCampaign(sellerId, skuId, Duration.ofMinutes(5)));
        campaigns.open(campaign.campaignId());
        var ticket = admission.join(new AdmissionRequest.JoinQueue(campaign.campaignId(), skuId,
                "buyer-" + UUID.randomUUID(), "join-" + UUID.randomUUID()));
        OrderViewResponse.Order order = orders.startCheckout(campaign.campaignId(), ticket.ticketId());
        UUID orderId = order.orderId();
        payments.prepareInitial(orderId, BigDecimal.valueOf(1000));
        jdbc.update("UPDATE purchase_order SET state = 'PAYMENT_PENDING' WHERE order_id = ?", orderId);
        jdbc.update("""
                UPDATE payment_attempt
                SET state = 'AUTHORIZED', payment_phase = 'CAPTURE', authorization_active = true,
                    provider_order_id = ?, provider_authorization_id = ?
                WHERE order_id = ?
                """, "ORDER-" + UUID.randomUUID(), "AUTH-" + UUID.randomUUID(), orderId);
        return orderId;
    }

    private UUID attemptId(UUID orderId) {
        return jdbc.queryForObject("SELECT attempt_id FROM payment_attempt WHERE order_id = ?",
                UUID.class, orderId);
    }

    private PaymentState attemptState(UUID orderId) {
        return PaymentState.valueOf(jdbc.queryForObject(
                "SELECT state FROM payment_attempt WHERE order_id = ?", String.class, orderId));
    }
}
