package com.atlas;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.order.dto.response.RefundResponse;
import com.atlas.order.dto.request.OrderRequest;
import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.order.service.CartService;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerCouponService;
import com.atlas.catalog.service.SellerService;
import com.atlas.catalog.exception.CatalogException;
import com.atlas.inventory.service.InventoryService;
import com.atlas.order.dto.request.SellerCouponRequest;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.model.BuyerCheckoutState;
import com.atlas.order.service.CartCheckoutService;
import com.atlas.order.service.OrderRefundService;
import com.atlas.order.service.impl.CheckoutPaymentServiceImpl;
import com.atlas.payment.PayPalIntegrationTestSupport;
import com.atlas.payment.model.PaymentState;
import com.atlas.support.SharedPostgresContainer;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
class SellerCouponRedemptionIntegrationTest extends PayPalIntegrationTestSupport {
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
        properties.add("spring.datasource.hikari.maximum-pool-size", () -> "32");
        properties.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
    }

    @Autowired private SellerService sellers;
    @Autowired private ProductService products;
    @Autowired private SellerCouponService coupons;
    @Autowired private CartService carts;
    @Autowired private CartCheckoutService checkouts;
    @Autowired private CheckoutPaymentServiceImpl checkoutPayments;
    @Autowired private OrderRefundService refunds;
    @Autowired private InventoryService inventory;
    @Autowired private JdbcTemplate jdbc;

    private CheckoutResponse completePayPalCheckout(UUID checkoutId) {
        CheckoutResponse pending = checkoutPayments.submit(checkoutId);
        return checkoutPayments.completeApproval(checkoutId, approvalToken(pending.paymentApprovalUrl()));
    }

    @Test
    void concurrentCheckoutsCannotExceedCouponCapAndRefundDoesNotRestoreUses() throws Exception {
        int cap = 4;
        int attempts = 12;
        SkuFixture sku = createSku(sellers.createSeller().sellerId(), 1_000, attempts);
        String code = createCoupon(sku.sellerId(), 100, cap);
        List<String> buyers = new ArrayList<>(attempts);
        for (int index = 0; index < attempts; index++) {
            String buyer = "cap-race-buyer-" + UUID.randomUUID();
            buyers.add(buyer);
            carts.setItemQuantity(sku.sellerId(), buyer, sku.skuId(), 1);
        }

        ExecutorService workers = Executors.newFixedThreadPool(attempts);
        CountDownLatch ready = new CountDownLatch(attempts);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<CheckoutResponse>> attemptsInFlight = new ArrayList<>(attempts);
        try {
            for (int index = 0; index < attempts; index++) {
                int attempt = index;
                attemptsInFlight.add(workers.submit(() -> {
                    ready.countDown();
                    if (!start.await(30, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Coupon race did not start");
                    }
                    try {
                        return checkouts.checkout(buyers.get(attempt), "cap-race-key-" + attempt,
                                List.of(new SellerCouponRequest(sku.sellerId(), code)));
                    } catch (CatalogException conflict) {
                        if (conflict.code() == CatalogException.Code.CONFLICT
                                && conflict.getMessage().contains("usage limit")) return null;
                        throw conflict;
                    }
                }));
            }
            assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<CheckoutResponse> reserved = new ArrayList<>(cap);
            int rejected = 0;
            for (Future<CheckoutResponse> attempt : attemptsInFlight) {
                try {
                    CheckoutResponse checkout = attempt.get(60, TimeUnit.SECONDS);
                    if (checkout == null) rejected++;
                    else reserved.add(checkout);
                } catch (ExecutionException failure) {
                    throw new AssertionError("Unexpected coupon checkout failure", failure.getCause());
                }
            }
            assertThat(reserved).hasSize(cap);
            assertThat(rejected).isEqualTo(attempts - cap);
            assertThat(counts(sku.sellerId(), code)).isEqualTo(new CouponCounts(cap, 0, cap, 0, 0));
            var reservedUsage = coupons.find(sku.sellerId(), code);
            assertThat(reservedUsage.maxRedemptions()).isEqualTo((long) cap);
            assertThat(reservedUsage.reservedCount()).isEqualTo((long) cap);
            assertThat(reservedUsage.remainingCount()).isZero();

            List<CheckoutResponse> paid = reserved.stream()
                    .map(checkout -> completePayPalCheckout(checkout.checkoutId())).toList();
            assertThat(paid).allSatisfy(checkout -> assertThat(checkout.paymentState()).isEqualTo(PaymentState.CAPTURED));
            assertThat(counts(sku.sellerId(), code)).isEqualTo(new CouponCounts(0, cap, 0, cap, 0));
            var redeemedUsage = coupons.find(sku.sellerId(), code);
            assertThat(redeemedUsage.reservedCount()).isZero();
            assertThat(redeemedUsage.redeemedCount()).isEqualTo((long) cap);
            assertThat(redeemedUsage.remainingCount()).isZero();

            var order = paid.getFirst().orders().getFirst();
            UUID orderItemId = orderItemId(order.orderId(), sku.skuId());
            RefundResponse.Refund refund = refunds.refund(new OrderRequest.Refund(sku.sellerId(), order.orderId(),
                    "cap-refund-" + UUID.randomUUID(), List.of(new OrderRequest.Refund.Item(orderItemId, 1))));
            assertThat(refund.refundAmountWon()).isEqualTo(900);
            assertThat(counts(sku.sellerId(), code)).isEqualTo(new CouponCounts(0, cap, 0, cap, 0));

            String nextBuyer = "cap-exhausted-buyer-" + UUID.randomUUID();
            carts.setItemQuantity(sku.sellerId(), nextBuyer, sku.skuId(), 1);
            assertThatThrownBy(() -> checkouts.checkout(nextBuyer, "cap-exhausted-key-" + UUID.randomUUID(),
                    List.of(new SellerCouponRequest(sku.sellerId(), code))))
                    .isInstanceOf(CatalogException.class)
                    .satisfies(error -> assertThat(((CatalogException) error).code())
                            .isEqualTo(CatalogException.Code.CONFLICT));
            assertThat(counts(sku.sellerId(), code)).isEqualTo(new CouponCounts(0, cap, 0, cap, 0));
        } finally {
            start.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void approvalPendingHoldsCouponUntilCaptureIsConfirmedAfterDeactivation() {
        SkuFixture sku = createSku(sellers.createSeller().sellerId(), 1_000, 2);
        String code = createCoupon(sku.sellerId(), 100, 1);
        String buyer = "cap-unknown-buyer-" + UUID.randomUUID();
        CheckoutResponse reserved = checkout(buyer, sku, code);

        CheckoutResponse awaitingApproval = checkoutPayments.submit(reserved.checkoutId());
        assertThat(awaitingApproval.paymentState()).isEqualTo(PaymentState.AUTHORIZATION_PENDING);
        assertThat(awaitingApproval.paymentApprovalUrl()).contains("localhost");
        assertThat(counts(sku.sellerId(), code)).isEqualTo(new CouponCounts(1, 0, 1, 0, 0));

        coupons.deactivate(sku.sellerId(), code);
        String providerOrderId = awaitingApproval.paymentApprovalUrl()
                .substring(awaitingApproval.paymentApprovalUrl().lastIndexOf('/') + 1);
        CheckoutResponse captured = checkoutPayments.completeApproval(reserved.checkoutId(), providerOrderId);
        assertThat(captured.paymentState()).isEqualTo(PaymentState.CAPTURED);
        assertThat(counts(sku.sellerId(), code)).isEqualTo(new CouponCounts(0, 1, 0, 1, 0));

        CheckoutResponse replay = checkoutPayments.reconcile(reserved.checkoutId(), "cap-reconcile-replay");
        assertThat(replay.paymentState()).isEqualTo(PaymentState.CAPTURED);
        assertThat(counts(sku.sellerId(), code)).isEqualTo(new CouponCounts(0, 1, 0, 1, 0));
    }

    @Test
    void cancellationAndPrePaymentExpiryReleaseCapacityExactlyOnce() {
        SkuFixture sku = createSku(sellers.createSeller().sellerId(), 1_000, 3);
        String code = createCoupon(sku.sellerId(), 100, 1);
        CheckoutResponse reserved = checkout("cap-cancel-buyer-" + UUID.randomUUID(), sku, code);
        CheckoutResponse cancelled = checkoutPayments.cancel(reserved.checkoutId(), "cap-cancel");
        assertThat(cancelled.state()).isEqualTo(BuyerCheckoutState.CANCELLED);
        assertThat(counts(sku.sellerId(), code)).isEqualTo(new CouponCounts(0, 0, 0, 0, 1));

        CheckoutResponse expires = checkout("cap-expire-buyer-" + UUID.randomUUID(), sku, code);
        jdbc.update("UPDATE purchase_order SET checkout_expires_at = ? WHERE checkout_id = ?",
                Timestamp.from(Instant.now().minusSeconds(1)), expires.checkoutId());
        assertThat(checkoutPayments.expireDueCheckouts()).isEqualTo(1);
        assertThat(counts(sku.sellerId(), code)).isEqualTo(new CouponCounts(0, 0, 0, 0, 2));

        CheckoutResponse next = checkout("cap-after-release-buyer-" + UUID.randomUUID(), sku, code);
        assertThat(next.state()).isEqualTo(BuyerCheckoutState.RESERVED);
        assertThat(counts(sku.sellerId(), code)).isEqualTo(new CouponCounts(1, 0, 1, 0, 2));
    }

    @Test
    void exhaustedCouponInLaterSellerOrderRollsBackEarlierSellerReservation() {
        UUID sellerA = sellers.createSeller().sellerId();
        UUID sellerB = sellers.createSeller().sellerId();
        UUID firstSeller = List.of(sellerA, sellerB).stream().min(Comparator.naturalOrder()).orElseThrow();
        UUID secondSeller = sellerA.equals(firstSeller) ? sellerB : sellerA;
        SkuFixture firstSku = createSku(firstSeller, 1_000, 2);
        SkuFixture secondSku = createSku(secondSeller, 1_000, 2);
        String firstCode = createCoupon(firstSeller, 100, 1);
        String secondCode = createCoupon(secondSeller, 100, 1);

        CheckoutResponse consumed = checkout("cap-preconsume-buyer-" + UUID.randomUUID(), secondSku, secondCode);
        assertThat(completePayPalCheckout(consumed.checkoutId()).paymentState()).isEqualTo(PaymentState.CAPTURED);
        assertThat(counts(secondSeller, secondCode)).isEqualTo(new CouponCounts(0, 1, 0, 1, 0));

        String buyer = "cap-multiseller-buyer-" + UUID.randomUUID();
        carts.setItemQuantity(firstSeller, buyer, firstSku.skuId(), 1);
        carts.setItemQuantity(secondSeller, buyer, secondSku.skuId(), 1);
        assertThatThrownBy(() -> checkouts.checkout(buyer, "cap-multiseller-key",
                List.of(new SellerCouponRequest(firstSeller, firstCode),
                        new SellerCouponRequest(secondSeller, secondCode))))
                .isInstanceOf(CatalogException.class)
                .satisfies(error -> assertThat(((CatalogException) error).code())
                        .isEqualTo(CatalogException.Code.CONFLICT));

        assertThat(counts(firstSeller, firstCode)).isEqualTo(new CouponCounts(0, 0, 0, 0, 0));
        assertThat(counts(secondSeller, secondCode)).isEqualTo(new CouponCounts(0, 1, 0, 1, 0));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM buyer_checkout WHERE buyer_ref = ?",
                Integer.class, buyer)).isZero();
        assertThat(carts.find(buyer).items()).hasSize(2);
        assertThat(inventory.find(firstSeller, firstSku.skuId()).reserved()).isZero();
    }

    @Test
    void couponRedemptionTerminalTransitionsAreIdempotent() {
        UUID sellerId = sellers.createSeller().sellerId();
        SkuFixture sku = createSku(sellerId, 1_000, 2);
        String code = createCoupon(sellerId, 100, 2);
        UUID couponId = coupons.find(sellerId, code).couponId();
        Instant recordedAt = Instant.now();
        UUID releasedOrderId = checkout("terminal-release-" + UUID.randomUUID(), sku, code)
                .orders().getFirst().orderId();
        UUID redeemedOrderId = checkout("terminal-redeem-" + UUID.randomUUID(), sku, code)
                .orders().getFirst().orderId();

        coupons.reserveRedemption(sellerId, couponId, releasedOrderId, recordedAt);
        coupons.reserveRedemption(sellerId, couponId, releasedOrderId, recordedAt);
        assertThat(coupons.find(sellerId, code).reservedCount()).isEqualTo(2L);
        coupons.releaseRedemption(sellerId, couponId, releasedOrderId, recordedAt);
        coupons.releaseRedemption(sellerId, couponId, releasedOrderId, recordedAt);
        assertThat(coupons.find(sellerId, code).reservedCount()).isEqualTo(1L);
        assertThatThrownBy(() -> coupons.reserveRedemption(sellerId, couponId, releasedOrderId, recordedAt))
                .isInstanceOf(CatalogException.class)
                .satisfies(error -> assertThat(((CatalogException) error).code())
                        .isEqualTo(CatalogException.Code.CONFLICT));

        coupons.reserveRedemption(sellerId, couponId, redeemedOrderId, recordedAt);
        coupons.redeemRedemption(sellerId, couponId, redeemedOrderId, recordedAt);
        coupons.redeemRedemption(sellerId, couponId, redeemedOrderId, recordedAt);
        assertThatThrownBy(() -> coupons.releaseRedemption(sellerId, couponId, redeemedOrderId, recordedAt))
                .isInstanceOf(CatalogException.class)
                .satisfies(error -> assertThat(((CatalogException) error).code())
                        .isEqualTo(CatalogException.Code.CONFLICT));

        var coupon = coupons.find(sellerId, code);
        assertThat(coupon.reservedCount()).isZero();
        assertThat(coupon.redeemedCount()).isEqualTo(1L);
        assertThat(coupon.remainingCount()).isEqualTo(1L);
    }

    private CheckoutResponse checkout(String buyer, SkuFixture sku, String code) {
        carts.setItemQuantity(sku.sellerId(), buyer, sku.skuId(), 1);
        return checkouts.checkout(buyer, "coupon-cap-key-" + UUID.randomUUID(),
                List.of(new SellerCouponRequest(sku.sellerId(), code)));
    }

    @Test
    void autoApplyCouponDiscountsCheckoutWithoutABuyerCode() {
        SkuFixture sku = createSku(sellers.createSeller().sellerId(), 10_000, 5);
        Instant now = Instant.now();
        String code = "AUTO" + UUID.randomUUID().toString().replace("-", "").substring(0, 26).toUpperCase(Locale.ROOT);
        coupons.create(sku.sellerId(), code, 1_000, now.minus(Duration.ofMinutes(1)),
                now.plus(Duration.ofHours(1)), null, 5_000, null, 10, true);
        String buyer = "auto-promotion-" + UUID.randomUUID();
        carts.setItemQuantity(sku.sellerId(), buyer, sku.skuId(), 1);

        CheckoutResponse checkout = checkouts.checkout(buyer, "auto-promotion-" + UUID.randomUUID());

        assertThat(checkout.totalWon()).isEqualTo(9_000);
        assertThat(jdbc.queryForObject("""
                SELECT seller_coupon_code FROM purchase_order WHERE checkout_id = ?
                """, String.class, checkout.checkoutId())).isEqualTo(code);
    }

    private SkuFixture createSku(UUID sellerId, long priceWon, int initialStock) {
        String skuId = "redemption-" + UUID.randomUUID();
        var product = products.createProduct(sellerId,
                new ProductRequest.CreateProduct("Coupon redemption " + skuId, "local integration fixture"));
        products.registerSku(sellerId, product.productId(),
                new ProductRequest.RegisterSellerSku(skuId, priceWon, initialStock));
        return new SkuFixture(sellerId, skuId);
    }

    private String createCoupon(UUID sellerId, long discountWon, long maxRedemptions) {
        String code = ("CAP" + UUID.randomUUID().toString().replace("-", "").substring(0, 29))
                .toUpperCase(Locale.ROOT);
        Instant now = Instant.now();
        coupons.create(sellerId, code, discountWon, now.minus(Duration.ofMinutes(1)),
                now.plus(Duration.ofHours(1)), maxRedemptions);
        return code;
    }

    private CouponCounts counts(UUID sellerId, String code) {
        return jdbc.queryForObject("""
                SELECT coupon.reserved_count,
                       coupon.redeemed_count,
                       (SELECT count(*) FROM seller_coupon_redemption redemption
                         WHERE redemption.seller_id = coupon.seller_id
                           AND redemption.coupon_id = coupon.coupon_id
                           AND redemption.state = 'RESERVED'),
                       (SELECT count(*) FROM seller_coupon_redemption redemption
                         WHERE redemption.seller_id = coupon.seller_id
                           AND redemption.coupon_id = coupon.coupon_id
                           AND redemption.state = 'REDEEMED'),
                       (SELECT count(*) FROM seller_coupon_redemption redemption
                         WHERE redemption.seller_id = coupon.seller_id
                           AND redemption.coupon_id = coupon.coupon_id
                           AND redemption.state = 'RELEASED')
                  FROM seller_coupon coupon
                 WHERE coupon.seller_id = ? AND coupon.code = ?
                """, (resultSet, rowNum) -> new CouponCounts(resultSet.getLong(1), resultSet.getLong(2),
                resultSet.getLong(3), resultSet.getLong(4), resultSet.getLong(5)), sellerId, code);
    }

    private UUID orderItemId(UUID orderId, String skuId) {
        return jdbc.queryForObject("SELECT order_item_id FROM order_item WHERE order_id = ? AND sku_id = ?",
                UUID.class, orderId, skuId);
    }

    private record SkuFixture(UUID sellerId, String skuId) { }
    private record CouponCounts(long reserved, long redeemed, long reservedRows, long redeemedRows,
                                long releasedRows) { }
}
