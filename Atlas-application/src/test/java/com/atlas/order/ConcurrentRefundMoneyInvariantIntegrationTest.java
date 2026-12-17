package com.atlas.order;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerCouponService;
import com.atlas.catalog.service.SellerService;
import com.atlas.inventory.service.InventoryService;
import com.atlas.order.dto.request.OrderRequest;
import com.atlas.order.dto.request.SellerCouponRequest;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.dto.response.OrderViewResponse;
import com.atlas.order.dto.response.RefundResponse;
import com.atlas.order.exception.OrderException;
import com.atlas.order.model.OrderState;
import com.atlas.order.service.CartCheckoutService;
import com.atlas.order.service.CartService;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.order.service.OrderFulfillmentService;
import com.atlas.order.service.OrderRefundService;
import com.atlas.order.service.OrderReturnService;
import com.atlas.order.service.OrderShipmentService;
import com.atlas.order.dto.response.ReturnResponse;
import com.atlas.payment.PayPalIntegrationTestSupport;
import com.atlas.payment.exception.PaymentException;
import com.atlas.settlement.service.SettlementLedgerAuditService;
import com.atlas.support.SharedPostgresContainer;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
 * 쿠폰 할인이 안분된 줄을 서로 다른 idempotency key 로 동시에 환불해도 주문 환불, 결제 환불, 정산 분개, 재고, PayPal
 * 누계가 같은 금액으로 닫히는지 실제 PostgreSQL 에서 본다.
 *
 * <p>기존 시험은 같은 key 의 동시 재시도 2개, 같은 수량을 노리는 반품 요청 2개까지만 겨뤘다. 여기서는 여러 스레드가
 * 서로 다른 key 로 같은 줄과 같은 결제 시도(여러 판매자가 공유)를 동시에 환불한다. 환불 합이 줄 합계(정가 합 − 쿠폰 할인)와
 * 정확히 같아야 하고(원 단위 반올림 잔차 0), 수량 상한을 넘는 요청은 CONFLICT 로 거절돼야 한다.
 */
@Testcontainers
@SpringBootTest
class ConcurrentRefundMoneyInvariantIntegrationTest extends PayPalIntegrationTestSupport {
    @Container
    private static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create()
            .withDatabaseName("atlas");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "24");
        registry.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        registry.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
        registry.add("atlas.settlement.balance-checkpoint.enabled", () -> "false");
    }

    @Autowired private SellerService sellers;
    @Autowired private ProductService products;
    @Autowired private SellerCouponService coupons;
    @Autowired private CartService carts;
    @Autowired private CartCheckoutService checkouts;
    @Autowired private CheckoutPaymentService checkoutPayments;
    @Autowired private OrderRefundService refunds;
    @Autowired private InventoryService inventory;
    @Autowired private OrderFulfillmentService fulfillments;
    @Autowired private OrderShipmentService shipments;
    @Autowired private OrderReturnService returns;
    @Autowired private SettlementLedgerAuditService audits;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void couponLineRefundedByConcurrentRacersClosesToTheLineTotalAcrossOrderPaymentAndLedger() throws Exception {
        // 333원 x 7개, 쿠폰 100원: 단위당 할인 14원, 나머지 2원이 앞 2개 단위에 붙는다(OrderItem.refundAmountWon).
        UUID sellerId = sellers.createSeller().sellerId();
        String skuId = sku(sellerId, 333, 20);
        String code = coupon(sellerId, 100);
        String buyerRef = "money-buyer-" + UUID.randomUUID();
        carts.setItemQuantity(sellerId, buyerRef, skuId, 7);
        CheckoutResponse checkout = checkouts.checkout(buyerRef, "money-checkout-" + UUID.randomUUID(),
                List.of(new SellerCouponRequest(sellerId, code)));
        OrderViewResponse.Order paid = pay(checkout.checkoutId()).orders().getFirst();
        UUID orderId = paid.orderId();
        UUID itemId = itemId(orderId, skuId);
        long lineTotal = 333L * 7 - 100;
        assertThat(jdbc.queryForObject("SELECT total_won FROM payment_attempt WHERE attempt_id = ?",
                Long.class, paid.paymentAttemptId())).isEqualTo(lineTotal);

        int racers = 10;
        List<Object> results = race(racers, index -> refunds.refund(new OrderRequest.Refund(sellerId, orderId,
                "unit-refund-" + index, List.of(new OrderRequest.Refund.Item(itemId, 1)))));

        List<Long> accepted = new ArrayList<>();
        int conflicts = 0;
        for (Object result : results) {
            if (result instanceof RefundResponse.Refund refund) {
                accepted.add(refund.refundAmountWon());
            } else if (result instanceof OrderException failure && failure.code() == OrderException.Code.CONFLICT) {
                conflicts++;
            } else {
                throw new AssertionError("unexpected racer result: " + result);
            }
        }
        assertThat(accepted).as("7 units are refundable").hasSize(7);
        assertThat(conflicts).isEqualTo(racers - 7);
        assertThat(accepted).containsExactlyInAnyOrder(318L, 318L, 319L, 319L, 319L, 319L, 319L);
        assertThat(accepted.stream().mapToLong(Long::longValue).sum()).as("rounding residue is zero")
                .isEqualTo(lineTotal);

        assertClosed(paid.paymentAttemptId(), List.of(orderId), lineTotal);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM order_refund_request WHERE order_id = ? AND refund_status = 'FULLY_RECORDED'
                """, Integer.class, orderId)).as("at least one request closes the order").isGreaterThanOrEqualTo(1);
        assertThat(inventory.find(sellerId, skuId).available()).as("all 7 units restocked").isEqualTo(20);
    }

    @Test
    void twoSellersSharingOneCaptureRefundedByConcurrentRacersKeepTheProviderCentsExact() throws Exception {
        UUID sellerA = sellers.createSeller().sellerId();
        UUID sellerB = sellers.createSeller().sellerId();
        String skuA = sku(sellerA, 1_001, 10);
        String skuB = sku(sellerB, 777, 10);
        String code = coupon(sellerA, 50);
        String buyerRef = "money-buyer-" + UUID.randomUUID();
        carts.setItemQuantity(sellerA, buyerRef, skuA, 3);
        carts.setItemQuantity(sellerB, buyerRef, skuB, 2);
        CheckoutResponse checkout = checkouts.checkout(buyerRef, "money-checkout-" + UUID.randomUUID(),
                List.of(new SellerCouponRequest(sellerA, code)));
        List<OrderViewResponse.Order> paidOrders = pay(checkout.checkoutId()).orders();
        assertThat(paidOrders).hasSize(2).allSatisfy(order -> assertThat(order.state()).isEqualTo(OrderState.PAID));
        UUID attemptId = paidOrders.getFirst().paymentAttemptId();
        UUID orderA = orderOf(sellerA, paidOrders);
        UUID orderB = orderOf(sellerB, paidOrders);
        UUID itemA = itemId(orderA, skuA);
        UUID itemB = itemId(orderB, skuB);
        long totalWon = (1_001L * 3 - 50) + 777L * 2;
        assertThat(jdbc.queryForObject("SELECT total_won FROM payment_attempt WHERE attempt_id = ?",
                Long.class, attemptId)).isEqualTo(totalWon);

        int racers = 10;
        List<Object> results = race(racers, index -> index % 2 == 0
                ? refunds.refund(new OrderRequest.Refund(sellerA, orderA, "a-" + index,
                        List.of(new OrderRequest.Refund.Item(itemA, 1))))
                : refunds.refund(new OrderRequest.Refund(sellerB, orderB, "b-" + index,
                        List.of(new OrderRequest.Refund.Item(itemB, 1)))));

        long acceptedA = results.stream().filter(RefundResponse.Refund.class::isInstance)
                .map(RefundResponse.Refund.class::cast).filter(refund -> refund.orderId().equals(orderA)).count();
        long acceptedB = results.stream().filter(RefundResponse.Refund.class::isInstance)
                .map(RefundResponse.Refund.class::cast).filter(refund -> refund.orderId().equals(orderB)).count();
        assertThat(acceptedA).isEqualTo(3);
        assertThat(acceptedB).isEqualTo(2);
        assertThat(results.stream().filter(OrderException.class::isInstance).count()).isEqualTo(racers - 5);

        assertClosed(attemptId, List.of(orderA, orderB), totalWon);
    }

    @Test
    void concurrentReturnRequestersClaimExactlyTheDeliveredUnitsAndConcurrentInspectionsRefundTheLineTotal()
            throws Exception {
        // 100원 x 5개, 쿠폰 12원: 단위당 할인 2원 + 나머지 2원이 앞 2개 단위에 붙는다.
        UUID sellerId = sellers.createSeller().sellerId();
        String skuId = sku(sellerId, 100, 20);
        String code = coupon(sellerId, 12);
        String buyerRef = "money-buyer-" + UUID.randomUUID();
        carts.setItemQuantity(sellerId, buyerRef, skuId, 5);
        CheckoutResponse checkout = checkouts.checkout(buyerRef, "money-checkout-" + UUID.randomUUID(),
                List.of(new SellerCouponRequest(sellerId, code)));
        OrderViewResponse.Order paid = pay(checkout.checkoutId()).orders().getFirst();
        UUID orderId = paid.orderId();
        UUID itemId = itemId(orderId, skuId);
        long lineTotal = 100L * 5 - 12;
        fulfillments.start(sellerId, orderId);
        var shipment = shipments.create(new OrderRequest.Shipment(sellerId, orderId,
                "money-shipment-" + UUID.randomUUID(), null, null,
                List.of(new OrderRequest.Shipment.Item(itemId, 5))));
        shipments.deliver(sellerId, orderId, shipment.shipmentId());

        int racers = 10;
        List<Object> requested = race(racers, index -> returns.request(new OrderRequest.Return(buyerRef, orderId,
                "return-" + index, List.of(new OrderRequest.Return.Item(itemId, 1)), null, null)));
        List<ReturnResponse.OrderReturn> accepted = requested.stream()
                .filter(ReturnResponse.OrderReturn.class::isInstance).map(ReturnResponse.OrderReturn.class::cast).toList();
        assertThat(accepted).as("5 delivered units").hasSize(5);
        assertThat(requested.stream().filter(OrderException.class::isInstance)).hasSize(racers - 5);

        for (ReturnResponse.OrderReturn each : accepted) {
            returns.receive(sellerId, orderId, each.returnId());
        }
        var passed = new OrderRequest.ReturnInspection(List.of(new OrderRequest.ReturnInspection.Item(
                itemId, OrderRequest.ReturnInspection.Result.PASSED)));
        List<Object> inspected = race(accepted.size(), index ->
                returns.inspect(sellerId, orderId, accepted.get(index).returnId(), passed));
        assertThat(inspected).allSatisfy(result -> assertThat(result).isInstanceOf(ReturnResponse.OrderReturn.class));

        assertClosed(paid.paymentAttemptId(), List.of(orderId), lineTotal);
        assertThat(inventory.find(sellerId, skuId).available()).as("returned units are restocked").isEqualTo(20);
    }

    /**
     * 10,000원 항목과 7원 항목으로 이뤄진 주문(capture 10,007원 = 751센트)에서 큰 항목을 먼저 환불하면 누적 반올림이 751센트를
     * 가져가 7원 항목이 환불되지 않았다. 구매자가 낸 돈의 마지막 7원이 provider 에서 환불되지 못하는 결함이다.
     */
    @Test
    void smallItemRefundedAfterTheLargeOneStillReachesTheCaptureExactly() {
        UUID sellerId = sellers.createSeller().sellerId();
        String large = sku(sellerId, 10_000, 5);
        String small = sku(sellerId, 7, 5);
        String buyerRef = "money-buyer-" + UUID.randomUUID();
        carts.setItemQuantity(sellerId, buyerRef, large, 1);
        carts.setItemQuantity(sellerId, buyerRef, small, 1);
        CheckoutResponse checkout = checkouts.checkout(buyerRef, "money-checkout-" + UUID.randomUUID());
        OrderViewResponse.Order paid = pay(checkout.checkoutId()).orders().getFirst();
        UUID orderId = paid.orderId();

        refunds.refund(new OrderRequest.Refund(sellerId, orderId, "large-first",
                List.of(new OrderRequest.Refund.Item(itemId(orderId, large), 1))));
        RefundResponse.Refund last = refunds.refund(new OrderRequest.Refund(sellerId, orderId, "small-last",
                List.of(new OrderRequest.Refund.Item(itemId(orderId, small), 1))));

        assertThat(last.refundAmountWon()).isEqualTo(7);
        assertClosed(paid.paymentAttemptId(), List.of(orderId), 10_007);
    }

    /** 주문 환불 합 = 결제 환불 합 = 정산 환불 분개 합 = 기대 금액이고, PayPal 센트 합이 capture 센트와 같고, 원장 점검이 0이다. */
    private void assertClosed(UUID attemptId, List<UUID> orderIds, long expectedWon) {
        UUID[] orders = orderIds.toArray(UUID[]::new);
        long orderLevel = jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount_won), 0) FROM order_refund_request
                WHERE order_id = ANY (?) AND payment_refund_status <> 'FAILED'
                """, Long.class, (Object) orders);
        long paymentLevel = jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount_won), 0) FROM payment_refund_operation
                WHERE attempt_id = ? AND refund_state <> 'FAILED'
                """, Long.class, attemptId);
        long ledgerLevel = jdbc.queryForObject("""
                SELECT COALESCE(SUM(gross_amount_won), 0) FROM settlement_journal
                WHERE source_refund_id IN (SELECT refund_id FROM order_refund_request WHERE order_id = ANY (?))
                """, Long.class, (Object) orders);
        assertThat(List.of(orderLevel, paymentLevel, ledgerLevel)).as("order/payment/ledger refund sums")
                .containsExactly(expectedWon, expectedWon, expectedWon);
        long captureCents = jdbc.queryForObject(
                "SELECT provider_amount_minor FROM payment_attempt WHERE attempt_id = ?", Long.class, attemptId);
        long refundedCents = jdbc.queryForObject("""
                SELECT COALESCE(SUM(provider_amount_minor), 0) FROM payment_refund_operation
                WHERE attempt_id = ? AND refund_state <> 'FAILED'
                """, Long.class, attemptId);
        assertThat(refundedCents).as("cents after the whole capture is refunded").isEqualTo(captureCents);
        String captureId = jdbc.queryForObject(
                "SELECT provider_capture_id FROM payment_attempt WHERE attempt_id = ?", String.class, attemptId);
        assertThat(refundedTotal(captureId)).isEqualByComparingTo(BigDecimal.valueOf(captureCents, 2));
        assertThat(audits.audit().totalViolations()).as("ledger audit").isZero();
    }

    private interface Call {
        Object run(int index) throws Exception;
    }

    private List<Object> race(int racers, Call call) throws Exception {
        CountDownLatch ready = new CountDownLatch(racers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Object>> futures = new ArrayList<>();
        try (var executor = Executors.newFixedThreadPool(racers)) {
            for (int index = 0; index < racers; index++) {
                int slot = index;
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    try {
                        return call.run(slot);
                    } catch (OrderException | PaymentException rejected) {
                        return rejected;
                    }
                }));
            }
            assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<Object> results = new ArrayList<>();
            for (Future<Object> future : futures) {
                try {
                    results.add(future.get(120, TimeUnit.SECONDS));
                } catch (ExecutionException failure) {
                    throw new AssertionError("racer failed unexpectedly", failure.getCause());
                }
            }
            return results;
        }
    }

    private CheckoutResponse pay(UUID checkoutId) {
        CheckoutResponse pending = checkoutPayments.submit(checkoutId);
        return checkoutPayments.completeApproval(checkoutId, approvalToken(pending.paymentApprovalUrl()));
    }

    private String sku(UUID sellerId, long priceWon, int stock) {
        String skuId = "money-" + UUID.randomUUID();
        var product = products.createProduct(sellerId, new ProductRequest.CreateProduct("Money invariant", null));
        products.registerSku(sellerId, product.productId(),
                new ProductRequest.RegisterSellerSku(skuId, priceWon, stock));
        return skuId;
    }

    private String coupon(UUID sellerId, long discountWon) {
        String code = ("MONEY" + UUID.randomUUID().toString().replace("-", "").substring(0, 20))
                .toUpperCase(Locale.ROOT);
        Instant now = Instant.now();
        coupons.create(sellerId, code, discountWon, now.minus(Duration.ofMinutes(1)),
                now.plus(Duration.ofHours(1)), 10L);
        return code;
    }

    private UUID itemId(UUID orderId, String skuId) {
        return jdbc.queryForObject("SELECT order_item_id FROM order_item WHERE order_id = ? AND sku_id = ?",
                UUID.class, orderId, skuId);
    }

    private UUID orderOf(UUID sellerId, List<OrderViewResponse.Order> orders) {
        return orders.stream().map(OrderViewResponse.Order::orderId)
                .filter(orderId -> sellerId.equals(jdbc.queryForObject(
                        "SELECT seller_id FROM purchase_order WHERE order_id = ?", UUID.class, orderId)))
                .findFirst().orElseThrow();
    }
}
