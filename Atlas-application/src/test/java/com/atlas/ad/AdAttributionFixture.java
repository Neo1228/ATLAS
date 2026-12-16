package com.atlas.ad;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.AtlasApplication;
import com.atlas.ad.dto.request.AdRequest;
import com.atlas.ad.dto.response.AdResponse;
import com.atlas.ad.service.AdCampaignService;
import com.atlas.ad.service.AdServingService;
import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.support.SharedPostgresContainer;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 광고만 실제 서비스로 접수한다. 주문은 결제가 끝난 DB 상태에서 시작하며 외부 결제를 호출하지 않는다. */
final class AdAttributionFixture {
    static final Instant CLICK = Instant.parse("2026-12-01T00:00:00Z");
    static final Instant NOW = CLICK.plusSeconds(30);

    @TestConfiguration(proxyBeanMethods = false)
    static class FixedTime {
        @Bean
        @Primary
        Clock adClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }

    record Listing(UUID seller, UUID campaign, UUID product, String mainSku, String secondSku,
            String otherSku, long otherPrice) {
    }

    record Bid(UUID id, String token) {
        AdRequest.Event conversion(UUID order, Instant requestAt) {
            return new AdRequest.Event("explicit:" + id, "CONVERSION", id.toString(), requestAt, order.toString());
        }
    }

    record Purchase(UUID id, UUID first, UUID second) {
    }

    private final SellerService sellers;
    private final ProductService products;
    private final AdCampaignService campaigns;
    private final AdServingService serving;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    AdAttributionFixture(ApplicationContext context) {
        sellers = context.getBean(SellerService.class);
        products = context.getBean(ProductService.class);
        campaigns = context.getBean(AdCampaignService.class);
        serving = context.getBean(AdServingService.class);
        jdbc = context.getBean(JdbcTemplate.class);
        transactions = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
    }

    static ConfigurableApplicationContext application(SharedPostgresContainer database, String mode,
            Class<?>... extraSources) {
        return new SpringApplicationBuilder(AtlasApplication.class, FixedTime.class)
                .sources(extraSources)
                .web(WebApplicationType.SERVLET)
                .run("--spring.datasource.url=" + database.getJdbcUrl(),
                        "--spring.datasource.username=" + database.getUsername(),
                        "--spring.datasource.password=" + database.getPassword(),
                        "--spring.datasource.hikari.maximum-pool-size=32",
                        "--spring.flyway.enabled=false",
                        "--atlas.security.jwt.allow-ephemeral-key=true",
                        "--atlas.ad.conversion-batch-size=200",
                        "--atlas.ad.attribution-window-millis=604800000",
                        "--atlas.ad.attribution-mode=" + mode,
                        "--atlas.ad.internal-deadline-millis=10000",
                        "--atlas.ad.reservation-ttl-millis=300000",
                        "--atlas.ad.frequency-cap.enabled=false",
                        "--atlas.scheduling.enabled=false",
                        "--atlas.payment.provider=disabled",
                        "--server.address=127.0.0.1", "--server.port=0",
                        "--spring.main.banner-mode=off");
    }

    Listing listing() {
        return listing(7_000);
    }

    Listing listing(long otherPrice) {
        UUID seller = sellers.createSeller().sellerId();
        UUID product = products.createProduct(seller, new ProductRequest.CreateProduct(
                "Ad attribution " + seller, null)).productId();
        String primary = "one-" + seller;
        String secondary = "two-" + seller;
        String other = "other-" + seller;
        products.registerSku(seller, product, new ProductRequest.RegisterSellerSku(primary, 10_000, 10));
        products.registerSku(seller, product, new ProductRequest.RegisterSellerSku(secondary, 5_000, 10));
        products.registerSku(seller, product, new ProductRequest.RegisterSellerSku(other, otherPrice, 10));
        UUID campaign = UUID.fromString(campaigns.createCampaign(seller, new AdRequest.CreateCampaign(
                "attribution", 100_000, "1000", CLICK.minusSeconds(864_000), NOW.plusSeconds(86400),
                List.of(seller.toString()), List.of(300), List.of(250))).campaignId());
        campaigns.createCreative(seller, campaign, new AdRequest.CreateCreative(
                "hero", "Product", "https://img.example/ad.png", primary, 300, 250));
        campaigns.activateCampaign(seller, campaign);
        return new Listing(seller, campaign, product, primary, secondary, other, otherPrice);
    }

    Bid charged(Listing listing, Instant click) {
        AdResponse.OpenRtbBid response = serving.bid(new AdRequest.OpenRtbBid(UUID.randomUUID().toString(),
                List.of(new AdRequest.OpenRtbBid.Imp("imp", new AdRequest.OpenRtbBid.Banner(300, 250),
                        BigDecimal.ONE, "KRW")), new AdRequest.OpenRtbBid.Site(listing.seller().toString(),
                "shop.example"), 10_000, List.of("KRW")));
        assertThat(response).isNotNull();
        String id = response.seatbid().getFirst().bid().getFirst().id();
        serving.applyAuctionResults(new AdRequest.AuctionResults(
                List.of(new AdRequest.AuctionResults.Result(id, "WON"))));
        assertThat(serving.collectEvent(new AdRequest.Event("imp:" + id, "IMPRESSION", id,
                click == null ? CLICK : click)).chargedMicros()).isEqualTo(1_000_000L);
        if (click != null) serving.collectEvent(new AdRequest.Event("click:" + id, "CLICK", id, click));
        UUID bid = UUID.fromString(id);
        return new Bid(bid, jdbc.queryForObject(
                "SELECT attribution_token FROM ad_bid_reservation WHERE bid_id = ?", String.class, bid));
    }

    Purchase first(Listing listing, Bid bid) {
        return purchase(listing, bid.token(), UUID.randomUUID(), CLICK.plusSeconds(1), true, 0);
    }

    Purchase other(Listing listing, Bid bid) {
        return purchase(listing, bid.token(), UUID.randomUUID(), CLICK.plusSeconds(2), false, 0);
    }

    Purchase purchase(Listing listing, String token, UUID order, Instant paidAt, boolean twoItems, long discount) {
        Purchase purchase = new Purchase(order, UUID.randomUUID(), twoItems ? UUID.randomUUID() : null);
        UUID checkoutId = UUID.randomUUID();
        long total = (twoItems ? 25_000 : listing.otherPrice()) - discount;
        Timestamp time = Timestamp.from(paidAt);
        transactions.executeWithoutResult(status -> {
            UUID coupon = discount > 0 ? UUID.randomUUID() : null;
            String couponCode = coupon == null ? null : coupon.toString().substring(0, 8);
            if (coupon != null) {
                jdbc.update("""
                        INSERT INTO seller_coupon(coupon_id, seller_id, code, discount_amount_won, starts_at, ends_at)
                        VALUES (?, ?, ?, ?, ?, ?)
                        """, coupon, listing.seller(), couponCode, discount,
                        Timestamp.from(paidAt.minusSeconds(60)), Timestamp.from(paidAt.plusSeconds(60)));
            }
            jdbc.update("""
                    INSERT INTO buyer_checkout(checkout_id, buyer_ref, idempotency_key, state, total_won,
                                                created_at, updated_at)
                    VALUES (?, 'synthetic', ?, 'PAID', ?, ?, ?)
                    """, checkoutId, "cart:" + checkoutId, total, time, time);
            jdbc.update("""
                    INSERT INTO purchase_order(order_id, seller_id, buyer_ref, state, checkout_expires_at,
                                               created_at, updated_at, order_source, checkout_id,
                                               seller_coupon_id, seller_coupon_code, coupon_discount_won)
                    VALUES (?, ?, 'synthetic', 'PAID', ?, ?, ?, 'CART', ?, ?, ?, ?)
                    """, order, listing.seller(), time, time, time, checkoutId, coupon, couponCode, discount);
            line(purchase.first(), listing, order, twoItems ? listing.mainSku() : listing.otherSku(),
                    twoItems ? 2 : 1, twoItems ? 10_000 : listing.otherPrice(), token, discount);
            if (twoItems) line(purchase.second(), listing, order, listing.secondSku(), 1, 5_000, token, 0);
        });
        return purchase;
    }

    private void line(UUID id, Listing listing, UUID order, String sku, int quantity, long unit, String token,
            long discount) {
        jdbc.update("""
                INSERT INTO order_item(order_item_id, order_id, product_id, seller_id, sku_id, product_name,
                                       quantity, unit_price_won, attribution_token, coupon_discount_won)
                VALUES (?, ?, ?, ?, ?, 'Ad product', ?, ?, ?, ?)
                """, id, order, listing.product(), listing.seller(), sku, quantity, unit, token, discount);
    }

    static UUID insertProviderLoss(JdbcTemplate jdbc, UUID orderId, String kind, long amountWon, String status) {
        UUID checkoutId = jdbc.queryForObject(
                "SELECT checkout_id FROM purchase_order WHERE order_id = ?", UUID.class, orderId);
        long total = jdbc.queryForObject("SELECT total_won FROM buyer_checkout WHERE checkout_id = ?",
                Long.class, checkoutId);
        UUID attemptId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO payment_attempt(checkout_id, attempt_id, state, payment_phase, authorization_active,
                                           total_won, provider_amount_minor, provider_currency, fx_rate_won_per_usd,
                                           fx_rate_source, fx_rate_as_of)
                VALUES (?, ?, 'CAPTURED', 'CAPTURE', false, ?, ?, 'USD', 1, 'TEST', current_date)
                """, checkoutId, attemptId, total, total);
        UUID adjustmentId = UUID.randomUUID();
        String resourceId = kind + "-" + adjustmentId;
        jdbc.update("""
                INSERT INTO payment_provider_adjustment(adjustment_id, kind, provider_resource_id, attempt_id,
                                                        provider_amount_minor, provider_currency, amount_won,
                                                        provider_status, status, first_event_id, last_event_id,
                                                        created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, 'USD', ?, 'TEST', ?, ?, ?, now(), now())
                """, adjustmentId, kind, resourceId, attemptId, amountWon, amountWon, status,
                "event-" + adjustmentId, "event-" + adjustmentId);
        return adjustmentId;
    }

    static void insertRefund(JdbcTemplate jdbc, UUID orderId, UUID sellerId, UUID orderItemId,
            UUID refundId, long amountWon, String paymentStatus) {
        jdbc.update("""
                INSERT INTO order_refund_request(refund_id, order_id, seller_id, idempotency_key, amount_won,
                                                 refund_status, created_at, payment_refund_status)
                VALUES (?, ?, ?, ?, ?, 'PARTIALLY_RECORDED', now(), ?)
                """, refundId, orderId, sellerId, "refund-" + refundId, amountWon, paymentStatus);
        jdbc.update("""
                INSERT INTO order_refund_request_item(refund_id, order_item_id, quantity)
                VALUES (?, ?, 1)
                """, refundId, orderItemId);
    }
}
