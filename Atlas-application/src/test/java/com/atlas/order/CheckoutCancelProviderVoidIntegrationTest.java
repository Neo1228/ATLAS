package com.atlas.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.inventory.dto.response.InventoryResponse;
import com.atlas.inventory.model.ReservationStatus;
import com.atlas.inventory.service.InventoryService;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.model.BuyerCheckoutState;
import com.atlas.order.model.PaymentProcessOutcome;
import com.atlas.order.model.PaymentProcessStatus;
import com.atlas.order.persistence.projection.CheckoutPaymentProcessRecord;
import com.atlas.order.repository.CheckoutPaymentProcessRepository;
import com.atlas.order.service.CartCheckoutService;
import com.atlas.order.service.CartService;
import com.atlas.order.service.CheckoutPaymentProcessService;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.payment.dto.response.PaymentProviderResponse;
import com.atlas.payment.model.PaymentState;
import com.atlas.payment.provider.PaymentProvider;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** 결제 시도가 있는 취소의 provider void 진행 상태와 캡처 경쟁 재계획을 검증한다. */
@Testcontainers
@SpringBootTest(properties = {
        "atlas.checkout.payment-process.enabled=true",
        "atlas.checkout.payment-process.retry-base=PT0S",
        "atlas.scheduling.enabled=false",
        "atlas.admission.expiry-poll-interval=PT24H",
        "atlas.orders.expiry-poll-interval=PT24H",
        "atlas.payment.recovery.worker.enabled=false"
})
class CheckoutCancelProviderVoidIntegrationTest {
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
    @Autowired private CheckoutPaymentProcessService processes;
    @Autowired private CheckoutPaymentProcessRepository processRepository;
    @Autowired private CheckoutPaymentService checkoutPayments;
    @Autowired private PaymentService payments;
    @Autowired private CartService carts;
    @Autowired private CartCheckoutService cartCheckouts;
    @Autowired private SellerService sellers;
    @Autowired private ProductService products;
    @Autowired private InventoryService inventory;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void cancelWithAuthorizedPaymentDefersWhenProviderVoidIsPendingAndResumes() {
        when(provider.requiresFxSnapshot()).thenReturn(false);
        when(provider.providerCurrency()).thenReturn("KRW");
        when(provider.perform(any())).thenReturn(
                new PaymentProviderResponse(PaymentProviderResponse.Outcome.PENDING, null, null, null, null),
                new PaymentProviderResponse(PaymentProviderResponse.Outcome.VOIDED, null, null, null, null));
        TestCheckout fixture = authorizedCheckout();

        CheckoutResponse pending = checkoutPayments.cancel(fixture.checkoutId(), "cancel-void-pending");

        assertThat(pending.state()).isEqualTo(BuyerCheckoutState.CANCEL_PENDING);
        assertThat(pending.paymentState()).isEqualTo(PaymentState.VOID_PENDING);
        CheckoutPaymentProcessRecord deferred = processRepository.find(fixture.checkoutId()).orElseThrow();
        assertThat(deferred.status()).isEqualTo(PaymentProcessStatus.PENDING);
        assertThat(deferred.outcome()).isEqualTo(PaymentProcessOutcome.CANCELLED);
        assertThat(deferred.requiredSteps() & 128).isEqualTo(128);
        assertThat(deferred.lastErrorCode()).isEqualTo("PROVIDER_VOID_PENDING");
        assertThat(deferred.leaseToken()).isNull();

        jdbc.update("UPDATE checkout_payment_process SET next_attempt_at = now() - interval '1 second' WHERE checkout_id = ?",
                fixture.checkoutId());
        assertThat(processes.process(fixture.checkoutId())).isTrue();

        assertThat(checkoutState(fixture.checkoutId())).isEqualTo(BuyerCheckoutState.CANCELLED);
        assertThat(attemptState(fixture.checkoutId())).isEqualTo(PaymentState.VOIDED);
        assertThat(inventory.findReservations(fixture.orderId()))
                .extracting(InventoryResponse.Reservation::status)
                .containsOnly(ReservationStatus.RELEASED);
        verify(provider, times(2)).perform(any());
        CheckoutPaymentProcessRecord done = processRepository.find(fixture.checkoutId()).orElseThrow();
        assertThat(done.status()).isEqualTo(PaymentProcessStatus.DONE);
        assertThat(done.completedSteps()).isEqualTo(done.requiredSteps());
    }

    @Test
    void providerVoidStepReplansToPaidWhenCaptureAlreadyCompleted() {
        TestCheckout fixture = authorizedCheckout();
        UUID attemptId = jdbc.queryForObject(
                "SELECT attempt_id FROM payment_attempt WHERE checkout_id = ?", UUID.class, fixture.checkoutId());
        processes.schedule(fixture.checkoutId(), attemptId, PaymentProcessOutcome.CANCELLED, Instant.now());
        // 취소 예약 뒤 캡처가 이미 확정된 경쟁 상태. 아직 단계를 적용하지 않았으므로 목표를 PAID로 바꾼다.
        jdbc.update("""
                UPDATE payment_attempt
                SET state = 'CAPTURED', payment_phase = 'CAPTURE', authorization_active = false,
                    provider_capture_id = 'CAP-ALREADY-DONE'
                WHERE checkout_id = ?
                """, fixture.checkoutId());

        assertThat(processes.process(fixture.checkoutId())).isTrue();

        assertThat(checkoutState(fixture.checkoutId())).isEqualTo(BuyerCheckoutState.PAID);
        assertThat(attemptState(fixture.checkoutId())).isEqualTo(PaymentState.CAPTURED);
        assertThat(inventory.findReservations(fixture.orderId()))
                .extracting(InventoryResponse.Reservation::status)
                .containsOnly(ReservationStatus.CLAIMED);
        CheckoutPaymentProcessRecord done = processRepository.find(fixture.checkoutId()).orElseThrow();
        assertThat(done.outcome()).isEqualTo(PaymentProcessOutcome.PAID);
        assertThat(done.status()).isEqualTo(PaymentProcessStatus.DONE);
    }

    private TestCheckout authorizedCheckout() {
        UUID sellerId = sellers.createSeller().sellerId();
        String skuId = "sku-" + UUID.randomUUID();
        CatalogResponse.Product product = products.createProduct(sellerId,
                new ProductRequest.CreateProduct("provider void product " + skuId, null));
        products.registerSku(sellerId, product.productId(),
                new ProductRequest.RegisterSellerSku(skuId, 1000, 10));
        String buyerRef = "buyer-" + UUID.randomUUID();
        carts.setItemQuantity(sellerId, buyerRef, skuId, 1);
        CheckoutResponse checkout = cartCheckouts.checkout(buyerRef, "checkout-" + UUID.randomUUID());
        UUID orderId = checkout.orders().getFirst().orderId();
        payments.prepareCheckout(checkout.checkoutId(), BigDecimal.valueOf(checkout.totalWon()));
        jdbc.update("UPDATE buyer_checkout SET state = 'PAYMENT_PENDING' WHERE checkout_id = ?", checkout.checkoutId());
        jdbc.update("UPDATE purchase_order SET state = 'PAYMENT_SUBMITTED' WHERE checkout_id = ?", checkout.checkoutId());
        jdbc.update("""
                UPDATE payment_attempt
                SET state = 'AUTHORIZED', payment_phase = 'CAPTURE', authorization_active = true,
                    provider_order_id = ?, provider_authorization_id = ?
                WHERE checkout_id = ?
                """, "ORDER-" + UUID.randomUUID(), "AUTH-" + UUID.randomUUID(), checkout.checkoutId());
        return new TestCheckout(checkout.checkoutId(), orderId);
    }

    private BuyerCheckoutState checkoutState(UUID checkoutId) {
        return BuyerCheckoutState.valueOf(jdbc.queryForObject(
                "SELECT state FROM buyer_checkout WHERE checkout_id = ?", String.class, checkoutId));
    }

    private PaymentState attemptState(UUID checkoutId) {
        return PaymentState.valueOf(jdbc.queryForObject(
                "SELECT state FROM payment_attempt WHERE checkout_id = ?", String.class, checkoutId));
    }

    private record TestCheckout(UUID checkoutId, UUID orderId) {
    }
}
