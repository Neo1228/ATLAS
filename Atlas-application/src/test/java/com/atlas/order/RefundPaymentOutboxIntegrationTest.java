package com.atlas.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.order.dto.request.OrderRequest;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.dto.response.OrderRefundReconciliationResponse;
import com.atlas.order.dto.response.OrderViewResponse;

import com.atlas.order.dto.response.RefundResponse;
import com.atlas.order.model.OrderRefundPaymentStatus;
import com.atlas.order.model.OrderRefundStatus;
import com.atlas.order.model.OrderState;
import com.atlas.order.persistence.projection.RefundPaymentOutboxRow;
import com.atlas.order.repository.OrderRefundRepository;
import com.atlas.order.repository.RefundPaymentOutboxRepository;
import com.atlas.order.service.CartCheckoutService;
import com.atlas.order.service.CartService;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.order.service.OrderRefundService;
import com.atlas.order.service.RefundPaymentOutboxService;
import com.atlas.order.service.RefundPaymentPreparationService;
import com.atlas.order.service.OrderRefundReconciliationQueryService;
import com.atlas.payment.service.PaymentReconciliationQueryService;
import java.util.Set;
import com.atlas.application.service.PaymentRefundResultEventService;
import com.atlas.application.service.RefundPaymentEventService;
import com.atlas.inventory.dto.response.InventoryResponse;
import com.atlas.inventory.service.InventoryService;
import com.atlas.payment.PayPalIntegrationTestSupport;
import com.atlas.payment.dto.response.PaymentRefundResponse;
import com.atlas.payment.model.PaymentRefundResultStatus;
import com.atlas.payment.dto.response.PaymentRefundResultResponse;
import com.atlas.payment.persistence.projection.PaymentRefundResultOutboxRow;
import com.atlas.payment.repository.PaymentRefundResultOutboxRepository;
import com.atlas.payment.service.PaymentRefundResultOutboxService;
import com.atlas.support.SharedPostgresContainer;
import java.time.Duration;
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

@Testcontainers
@SpringBootTest(properties = {
        "atlas.refund.outbox.enabled=true",
        "atlas.payment.outbox.enabled=true",
        "atlas.refund.preparation.enabled=true",
        "atlas.refund.payment-process.enabled=true",
        "atlas.refund.outbox.relay.enabled=false",
        "atlas.refund.outbox.consumer.enabled=false",
        "atlas.payment.recovery.worker.enabled=false",
        "atlas.admission.expiry-poll-interval=PT24H",
        "atlas.orders.expiry-poll-interval=PT24H"
})
class RefundPaymentOutboxIntegrationTest extends PayPalIntegrationTestSupport {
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
    }

    @Autowired private SellerService sellers;
    @Autowired private ProductService products;
    @Autowired private CartService carts;
    @Autowired private CartCheckoutService checkouts;
    @Autowired private CheckoutPaymentService checkoutPayments;
    @Autowired private OrderRefundService refunds;
    @Autowired private RefundPaymentOutboxService outbox;
    @Autowired private RefundPaymentPreparationService preparation;
    @Autowired private RefundPaymentOutboxRepository outboxRepository;
    @Autowired private OrderRefundRepository refundRepository;
    @Autowired private RefundPaymentEventService eventService;
    @Autowired private PaymentRefundResultOutboxService resultOutbox;
    @Autowired private PaymentRefundResultOutboxRepository resultOutboxRepository;
    @Autowired private PaymentRefundResultEventService resultEventService;
    @Autowired private PaymentReconciliationQueryService paymentReconciliation;
    @Autowired private OrderRefundReconciliationQueryService orderRefundReconciliation;
    @Autowired private InventoryService inventory;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void refundEnqueuesOutboxRelaysAndHandlerCompletesOnce() {
        Fixture fixture = paidOrder();
        RefundResponse.Refund requested = refunds.refund(request(fixture, "refund-outbox-key"));

        assertThat(requested.paymentStatus()).isEqualTo(OrderRefundPaymentStatus.PENDING);
        assertThat(preparation.pendingCount()).isEqualTo(1);
        assertThat(refundRepository.paymentOperationId(requested.refundId())).isEmpty();
        assertThat(outboxRepository.find(requested.refundId())).isEmpty();
        assertThat(preparation.resumePending(10)).isEqualTo(1);
        RefundPaymentOutboxRow pending = outboxRepository.find(requested.refundId()).orElseThrow();
        assertThat(pending.status()).isEqualTo("PENDING");
        assertThat(pending.paymentOperationId()).isNotNull();
        assertThat(pending.orderId()).isEqualTo(fixture.orderId());
        assertThat(pending.amountWon()).isEqualTo(300);
        assertThat(pending.paymentIdempotencyKey())
                .isEqualTo(refundRepository.paymentIdempotencyKey(requested.refundId()));

        List<RefundResponse.RefundEvent> published = new ArrayList<>();
        assertThat(outbox.relay(10, Duration.ofSeconds(30), published::addAll)).isEqualTo(1);
        assertThat(published).singleElement().satisfies(event -> {
            assertThat(event.refundId()).isEqualTo(requested.refundId());
            assertThat(event.paymentOperationId()).isEqualTo(pending.paymentOperationId());
            assertThat(event.amountWon()).isEqualTo(300);
        });
        assertThat(outboxRepository.find(requested.refundId()).orElseThrow().status()).isEqualTo("PUBLISHED");
        assertThat(outbox.relay(10, Duration.ofSeconds(30), ignored -> {
            throw new AssertionError("published row must not relay again");
        })).isZero();

        PaymentRefundResponse first = eventService.apply(published.getFirst());
        assertThat(first.refundOperationId()).isEqualTo(pending.paymentOperationId());
        assertThat(outboxRepository.find(requested.refundId()).orElseThrow().status()).isEqualTo("DONE");
        assertThat(refunds.find(fixture.sellerId(), fixture.orderId()).status()).isEqualTo(OrderRefundStatus.FULLY_RECORDED);
        InventoryResponse.Pool afterRefund = inventory.find(fixture.sellerId(), fixture.skuId());
        assertThat(afterRefund.available()).isEqualTo(5);
        assertThat(afterRefund.claimed()).isZero();
        assertThat(journalCount(requested.refundId())).isEqualTo(1);

        eventService.apply(published.getFirst());
        assertThat(journalCount(requested.refundId())).isEqualTo(1);
        assertThat(inventory.find(fixture.sellerId(), fixture.skuId()).available()).isEqualTo(5);
    }

    @Test
    void refundResultEnqueuesOutboxRelaysAndIsConsumedIdempotently() {
        Fixture fixture = paidOrder();
        RefundResponse.Refund requested = refunds.refund(request(fixture, "refund-result-outbox-key"));
        assertThat(preparation.resumePending(10)).isEqualTo(1);
        assertThat(preparation.pendingCount()).isZero();
        RefundPaymentOutboxRow pending = outboxRepository.find(requested.refundId()).orElseThrow();
        List<RefundResponse.RefundEvent> commands = new ArrayList<>();
        assertThat(outbox.relay(10, Duration.ofSeconds(30), commands::addAll)).isEqualTo(1);
        PaymentRefundResponse payment = eventService.apply(commands.getFirst());
        UUID operationId = pending.paymentOperationId();

        PaymentRefundResultOutboxRow result = resultOutboxRepository.find(operationId).orElseThrow();
        assertThat(result.resultStatus()).isEqualTo("COMPLETED");
        assertThat(result.amountWon()).isEqualTo(300);
        assertThat(result.currency()).isEqualTo("KRW");

        List<PaymentRefundResultResponse.Event> results = new ArrayList<>();
        assertThat(resultOutbox.relay(10, Duration.ofSeconds(30), results::addAll)).isPositive();
        PaymentRefundResultResponse.Event resultEvent = results.stream()
                .filter(event -> operationId.equals(event.refundOperationId())).findFirst().orElseThrow();
        assertThat(resultEvent.attemptId()).isEqualTo(payment.attemptId());
        assertThat(resultEvent.status()).isEqualTo(PaymentRefundResultStatus.COMPLETED);
        assertThat(resultEvent.amountWon()).isEqualTo(300);
        assertThat(resultEvent.currency()).isEqualTo("KRW");
        assertThat(resultEvent.aggregateVersion()).isEqualTo(1);
        assertThat(resultOutboxRepository.find(operationId).orElseThrow().status()).isEqualTo("PUBLISHED");

        resultEventService.apply(resultEvent);
        assertThat(resultOutboxRepository.find(operationId).orElseThrow().status()).isEqualTo("DONE");
        resultEventService.apply(resultEvent);
        assertThat(journalCount(requested.refundId())).isEqualTo(1);
        assertThat(inventory.find(fixture.sellerId(), fixture.skuId()).available()).isEqualTo(5);
        assertThat(paymentReconciliation.deliveredRefundResultDeliveries())
                .anySatisfy(delivery -> assertThat(delivery.refundOperationId()).isEqualTo(operationId));
        assertThat(orderRefundReconciliation.paymentRefundFactsByOperationIds(Set.of(operationId)))
                .containsEntry(operationId, new OrderRefundReconciliationResponse.PaymentRefundFact(requested.refundId(), 300, OrderRefundPaymentStatus.COMPLETED));
    }

    @Test
    void failedRelayDefersOutboxAndRetriesWithoutLosingEvent() {
        Fixture fixture = paidOrder();
        RefundResponse.Refund requested = refunds.refund(request(fixture, "refund-relay-fail-key"));
        assertThat(preparation.resumePending(10)).isEqualTo(1);

        assertThatThrownBy(() -> outbox.relay(10, Duration.ofSeconds(30), ignored -> {
            throw new IllegalStateException("broker down");
        })).isInstanceOf(IllegalStateException.class);

        RefundPaymentOutboxRow deferred = outboxRepository.find(requested.refundId()).orElseThrow();
        assertThat(deferred.status()).isEqualTo("PENDING");
        assertThat(deferred.leaseToken()).isNull();
        assertThat(deferred.attempts()).isZero();
        assertThat(deferred.lastErrorCode()).isEqualTo("ILLEGALSTATEEXCEPTION");

        jdbc.update("UPDATE refund_payment_outbox SET next_attempt_at = now() - interval '1 second' WHERE refund_id = ?",
                requested.refundId());
        List<RefundResponse.RefundEvent> published = new ArrayList<>();
        assertThat(outbox.relay(10, Duration.ofSeconds(30), published::addAll)).isEqualTo(1);
        assertThat(published).hasSize(1);
        assertThat(outboxRepository.find(requested.refundId()).orElseThrow().status()).isEqualTo("PUBLISHED");
    }

    private Fixture paidOrder() {
        UUID sellerId = sellers.createSeller().sellerId();
        var product = products.createProduct(sellerId, new ProductRequest.CreateProduct("Refund outbox product", null));
        String skuId = "refund-outbox-" + UUID.randomUUID();
        products.registerSku(sellerId, product.productId(),
                new ProductRequest.RegisterSellerSku(skuId, 300, 5));
        String buyerRef = "refund-outbox-buyer-" + UUID.randomUUID();
        carts.setItemQuantity(sellerId, buyerRef, skuId, 1);
        CheckoutResponse checkout = checkouts.checkout(buyerRef, "refund-outbox-checkout-" + UUID.randomUUID());
        OrderViewResponse.Order reserved = checkout.orders().getFirst();
        UUID orderItemId = jdbc.queryForObject(
                "SELECT order_item_id FROM order_item WHERE order_id = ?", UUID.class, reserved.orderId());
        CheckoutResponse pending = checkoutPayments.submit(checkout.checkoutId());
        String token = pending.paymentApprovalUrl().substring(pending.paymentApprovalUrl().lastIndexOf('/') + 1);
        OrderViewResponse.Order paid = checkoutPayments.completeApproval(checkout.checkoutId(), token).orders().getFirst();
        assertThat(paid.state()).isEqualTo(OrderState.PAID);
        return new Fixture(sellerId, paid.orderId(), orderItemId, skuId);
    }

    private static OrderRequest.Refund request(Fixture fixture, String key) {
        return new OrderRequest.Refund(fixture.sellerId(), fixture.orderId(), key,
                List.of(new OrderRequest.Refund.Item(fixture.orderItemId(), 1)));
    }

    private int journalCount(UUID refundId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM settlement_journal WHERE source_refund_id = ?",
                Integer.class, refundId);
    }

    private record Fixture(UUID sellerId, UUID orderId, UUID orderItemId, String skuId) {
    }
}
