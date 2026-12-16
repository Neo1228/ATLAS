package com.atlas.ad;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.atlas.ad.config.AdProperties;
import com.atlas.ad.dto.request.AdRequest;
import com.atlas.ad.dto.response.AdResponse;
import com.atlas.ad.exception.AdException;
import com.atlas.ad.model.AdAttributionCheck;
import com.atlas.ad.model.AdNoBidReason;
import com.atlas.ad.model.AdPacing;
import com.atlas.ad.repository.AdBudgetRepository;
import com.atlas.ad.service.AdCampaignService;
import com.atlas.ad.service.AdServingService;
import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.order.dto.response.CartResponse;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.service.CartCheckoutService;
import com.atlas.order.service.OrderService;
import com.atlas.order.service.CartService;
import com.atlas.support.SharedPostgresContainer;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
@SpringBootTest(properties = {
        "atlas.ad.reservation-ttl-millis=150",
        "atlas.ad.close-mode=guarded", "atlas.ad.close-start-day=2020-01-01",
        "atlas.ad.close-batch-size=100",
        "atlas.ad.attribution-mode=legacy",
        "atlas.scheduling.enabled=false"
})
@AutoConfigureMockMvc
@Import(AdCloseFixture.ClockConfiguration.class)
class AdServingIntegrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create()
            .withDatabaseName("atlas")
            .withUsername("atlas")
            .withPassword("atlas");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("spring.datasource.hikari.maximum-pool-size", () -> "32");
        properties.add("atlas.ad.frequency-cap.enabled", () -> "true");
        properties.add("atlas.ad.frequency-cap.redis-uri", () -> "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379));
    }

    @Autowired private AdCampaignService campaigns;
    @Autowired private AdServingService serving;
    @Autowired private SellerService sellers;
    @Autowired private ProductService products;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AdBudgetRepository budgets;
    @Autowired private CartService carts;
    @Autowired private CartCheckoutService checkout;
    @Autowired private OrderService orders;
    @Autowired private MockMvc mockMvc;
    @Autowired private MeterRegistry meters;
    @MockitoSpyBean private AdProperties adProperties;
    @Autowired private AdCloseFixture.AdjustableClock clock;

    @AfterEach
    void resetClock() {
        clock.set(null);
    }

    private record Fixture(UUID sellerId, UUID campaignId, UUID productId, String skuId) {
    }

    private Fixture createCampaign(long dailyBudgetWon) {
        return createCampaign(dailyBudgetWon, "ASAP", 0, 3600);
    }

    private Fixture createCampaign(long dailyBudgetWon, String pacing, int frequencyCapLimit,
            int frequencyCapWindowSeconds) {
        UUID sellerId = sellers.createSeller().sellerId();
        UUID productId = products.createProduct(sellerId,
                new ProductRequest.CreateProduct("ad-product-" + UUID.randomUUID(), null)).productId();
        String skuId = "ad-sku-" + UUID.randomUUID();
        products.registerSku(sellerId, productId, new ProductRequest.RegisterSellerSku(skuId, 10_000, 10));
        Instant startsAt = Instant.now().minus(Duration.ofMinutes(1));
        AdResponse.Campaign campaign = campaigns.createCampaign(sellerId, new AdRequest.CreateCampaign(
                "sponsored", dailyBudgetWon, "1000", startsAt, startsAt.plus(Duration.ofDays(30)),
                List.of(sellerId.toString()), List.of(300), List.of(250), pacing, frequencyCapLimit,
                frequencyCapWindowSeconds));
        UUID campaignId = UUID.fromString(campaign.campaignId());
        campaigns.createCreative(sellerId, campaignId, new AdRequest.CreateCreative(
                "hero", "Best product", "https://img.example/ad.png", skuId, 300, 250));
        campaigns.activateCampaign(sellerId, campaignId);
        return new Fixture(sellerId, campaignId, productId, skuId);
    }

    private String attributionToken(String bidId) {
        return jdbc.queryForObject("SELECT attribution_token FROM ad_bid_reservation WHERE bid_id = ?",
                String.class, UUID.fromString(bidId));
    }

    private AdRequest.OpenRtbBid bidRequest(UUID sellerId, String requestId) {
        return bidRequest(sellerId, requestId, null, 50);
    }

    private AdRequest.OpenRtbBid bidRequest(UUID sellerId, String requestId, String userId, int tmax) {
        return new AdRequest.OpenRtbBid(sellerId + ":" + requestId,
                List.of(new AdRequest.OpenRtbBid.Imp("imp-1",
                        new AdRequest.OpenRtbBid.Banner(300, 250), new BigDecimal("1"), "KRW")),
                new AdRequest.OpenRtbBid.Site(sellerId.toString(), "shop.example"), tmax, List.of("KRW"),
                userId == null ? null : new AdRequest.OpenRtbBid.User(userId));
    }

    @Test
    void publicBidEndpointReturns204WhenNoCampaignMatchesSite() throws Exception {
        UUID site = UUID.randomUUID();
        mockMvc.perform(post("/api/ad/openrtb2/bid").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"http-1\",\"site\":{\"id\":\"" + site + "\"},"
                                + "\"imp\":[{\"id\":\"imp-1\",\"banner\":{\"w\":300,\"h\":250}}]}"))
                .andExpect(status().isNoContent());
    }

    @Test
    void chargeIsIdempotentAndBudgetInvariantHolds() {
        Fixture fixture = createCampaign(2);
        UUID sellerId = fixture.sellerId();
        UUID campaignId = fixture.campaignId();
        AdResponse.OpenRtbBid first = serving.bid(bidRequest(sellerId, "req-1"));
        AdResponse.OpenRtbBid second = serving.bid(bidRequest(sellerId, "req-2"));
        assertThat(first).isNotNull();
        assertThat(second).isNotNull();
        assertThat(serving.bid(bidRequest(sellerId, "req-1"))).isNull();
        assertThat(serving.bid(bidRequest(sellerId, "req-3"))).isNull();
        assertThat(first.seatbid().getFirst().bid().getFirst().adm())
                .contains("/api/products/" + fixture.productId());

        String bid1 = first.seatbid().getFirst().bid().getFirst().id();
        String bid2 = second.seatbid().getFirst().bid().getFirst().id();
        serving.applyAuctionResults(new AdRequest.AuctionResults(List.of(
                new AdRequest.AuctionResults.Result(bid1, "WON"),
                new AdRequest.AuctionResults.Result(bid2, "WON"))));

        Instant eventAt = Instant.now();
        AdResponse.EventResult charged = serving.collectEvent(
                new AdRequest.Event("evt-1", "IMPRESSION", bid1, eventAt));
        assertThat(charged.charged()).isTrue();
        assertThat(charged.chargedMicros()).isEqualTo(1_000_000L);

        AdResponse.EventResult duplicate = serving.collectEvent(
                new AdRequest.Event("evt-1", "IMPRESSION", bid1, eventAt));
        assertThat(duplicate.duplicate()).isTrue();
        assertThat(duplicate.charged()).isFalse();

        AdResponse.EventResult secondImpression = serving.collectEvent(
                new AdRequest.Event("evt-2", "IMPRESSION", bid1, Instant.now()));
        assertThat(secondImpression.charged()).isFalse();

        AdResponse.Reconciliation reconciliation = campaigns.reconcile(sellerId, campaignId);
        assertThat(reconciliation.matched()).isTrue();
        assertThat(reconciliation.spentMicros()).isEqualTo(1_000_000L);
        assertThat(reconciliation.reservedMicros()).isEqualTo(1_000_000L);

        serving.collectEvent(new AdRequest.Event("evt-click", "CLICK", bid1, Instant.now()));
        List<AdResponse.Stats> stats = campaigns.listStats(sellerId, campaignId, null, null);
        assertThat(stats).singleElement().satisfies(row -> {
            assertThat(row.impressions()).isEqualTo(1);
            assertThat(row.clicks()).isEqualTo(1);
            assertThat(row.spendMicros()).isEqualTo(1_000_000L);
        });
    }

    @Test
    void evenPacingLimitsEarlyDayBudget() {
        Fixture fixture = createCampaign(16);
        UUID campaignId = fixture.campaignId();
        LocalDate date = LocalDate.ofInstant(Instant.now(), ZoneOffset.UTC);
        budgets.ensureBuckets(campaignId, date, 8, 16);
        Instant dayStart = date.atStartOfDay(ZoneOffset.UTC).toInstant();
        long cost = 1_000_000L;
        assertThat(budgets.reserve(campaignId, date, 0, cost, AdPacing.EVEN, dayStart.plus(Duration.ofHours(6))))
                .isFalse();
        assertThat(budgets.reserve(campaignId, date, 0, cost, AdPacing.EVEN, dayStart.plus(Duration.ofHours(12))))
                .isTrue();
        assertThat(budgets.reserve(campaignId, date, 0, cost, AdPacing.EVEN, dayStart.plus(Duration.ofHours(12))))
                .isFalse();
        assertThat(budgets.reserve(campaignId, date, 0, cost, AdPacing.ASAP, dayStart)).isTrue();
    }

    @Test
    void frequencyCapRejectsRepeatBuyerAndReleasesOnLost() {
        // 이 테스트는 Redis 슬롯의 예약·해제 검증이다. 실행기의 지연이 빈도 상한 판정과 섞이지 않게 한다.
        int tmax = 1_000;
        doReturn((long) tmax).when(adProperties).internalDeadlineMillis();
        Fixture fixture = createCampaign(10, "ASAP", 1, 3600);
        UUID sellerId = fixture.sellerId();
        var deadline = meters.get("atlas.ad.no_bid").tag("reason", AdNoBidReason.DEADLINE.name()).counter();
        double exceeded = deadline.count();
        AdResponse.OpenRtbBid first = serving.bid(bidRequest(sellerId, "cap-1", "buyer-a", tmax));
        assertThat(first).as("첫 입찰, DEADLINE 증가 %.0f건", deadline.count() - exceeded).isNotNull();
        var capped = meters.get("atlas.ad.no_bid").tag("reason", AdNoBidReason.FREQUENCY_CAPPED.name()).counter();
        double before = capped.count();
        assertThat(serving.bid(bidRequest(sellerId, "cap-2", "buyer-a", tmax))).isNull();
        assertThat(capped.count()).isEqualTo(before + 1);
        AdResponse.OpenRtbBid otherBuyer = serving.bid(bidRequest(sellerId, "cap-3", "buyer-b", tmax));
        assertThat(otherBuyer).isNotNull();
        String bidId = first.seatbid().getFirst().bid().getFirst().id();
        serving.applyAuctionResults(new AdRequest.AuctionResults(
                List.of(new AdRequest.AuctionResults.Result(bidId, "LOST"))));
        assertThat(serving.bid(bidRequest(sellerId, "cap-4", "buyer-a", tmax))).isNotNull();
    }

    @Test
    void creativeRequiresOrderableCatalogSku() {
        UUID sellerId = sellers.createSeller().sellerId();
        Instant startsAt = Instant.now().minus(Duration.ofMinutes(1));
        AdResponse.Campaign campaign = campaigns.createCampaign(sellerId, new AdRequest.CreateCampaign(
                "invalid-sku", 10, "1000", startsAt, startsAt.plus(Duration.ofDays(1)),
                List.of(sellerId.toString()), List.of(300), List.of(250)));
        assertThatThrownBy(() -> campaigns.createCreative(sellerId, UUID.fromString(campaign.campaignId()),
                new AdRequest.CreateCreative("hero", "Missing", "https://img.example/ad.png",
                        "missing-" + UUID.randomUUID(), 300, 250)))
                .isInstanceOf(AdException.class);
    }

    private Map<AdNoBidReason, Double> noBidCounts() {
        var counts = new EnumMap<AdNoBidReason, Double>(AdNoBidReason.class);
        for (AdNoBidReason reason : AdNoBidReason.values()) {
            counts.put(reason, meters.get("atlas.ad.no_bid").tag("reason", reason.name()).counter().count());
        }
        return counts;
    }

    @Test
    void exhaustedBidDeadlineDoesNotReserveBudget() {
        Fixture fixture = createCampaign(2);
        Map<AdNoBidReason, Double> expected = noBidCounts();
        expected.merge(AdNoBidReason.DEADLINE, 1.0, Double::sum);
        // 유효한 요청도 내부 시간이 이미 소진됐다면 예산 예약 전에 거절한다.
        doReturn(0L).when(adProperties).internalDeadlineMillis();

        assertThat(serving.bid(bidRequest(fixture.sellerId(), "deadline-exhausted"))).isNull();
        assertThat(noBidCounts()).isEqualTo(expected);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ad_bid_reservation WHERE campaign_id = ?",
                Long.class, fixture.campaignId())).isZero();
    }

    @Test
    void conversionRequiresClickPaidMatchingOrderAndIsOncePerBid() {
        // 전환 귀속과 중복 차단을 검증하므로 테스트 실행기의 시간 제한과 분리한다.
        int tmax = 1_000;
        doReturn((long) tmax).when(adProperties).internalDeadlineMillis();
        Fixture fixture = createCampaign(2);
        UUID sellerId = fixture.sellerId();
        Map<AdNoBidReason, Double> beforeBid = noBidCounts();
        AdResponse.OpenRtbBid response = serving.bid(bidRequest(sellerId, "req-conversion", null, tmax));
        Map<AdNoBidReason, Double> increments = noBidCounts();
        increments.replaceAll((reason, count) -> count - beforeBid.get(reason));
        increments.values().removeIf(count -> count == 0);
        assertThat(response).as("전환 검증용 첫 입찰, 미입찰 사유별 증가 %s", increments).isNotNull();
        String bidId = response.seatbid().getFirst().bid().getFirst().id();
        serving.applyAuctionResults(new AdRequest.AuctionResults(
                List.of(new AdRequest.AuctionResults.Result(bidId, "WON"))));
        serving.collectEvent(new AdRequest.Event("conv-imp", "IMPRESSION", bidId, Instant.now()));

        String token = attributionToken(bidId);
        assertThat(token).startsWith("ad_");
        assertThat(response.seatbid().getFirst().bid().getFirst().adm()).contains("ad_click=" + token);
        Instant clickAt = Instant.now().minusSeconds(1);
        UUID orderId = paidOrder(fixture, token);
        assertThatThrownBy(() -> serving.collectEvent(new AdRequest.Event(
                "conv-before-click", "CONVERSION", bidId, clickAt.plusMillis(1), orderId.toString())))
                .isInstanceOfSatisfying(AdException.class,
                        exception -> assertThat(exception.code()).isEqualTo(AdException.Code.EVENT_CONFLICT));

        serving.collectEvent(new AdRequest.Event("conv-click", "CLICK", bidId, clickAt));
        UUID wrongOrder = paidOrder(fixture, "ad_wrong");
        assertThatThrownBy(() -> serving.collectEvent(new AdRequest.Event(
                "conv-wrong-order", "CONVERSION", bidId, clickAt.plusMillis(1), wrongOrder.toString())))
                .isInstanceOfSatisfying(AdException.class,
                        exception -> assertThat(exception.code()).isEqualTo(AdException.Code.EVENT_CONFLICT));
        AdResponse.EventResult conversion = serving.collectEvent(new AdRequest.Event(
                "conv-1", "CONVERSION", bidId, clickAt.plusMillis(2), orderId.toString()));
        assertThat(conversion.type()).isEqualTo("CONVERSION");
        AdResponse.EventResult replay = serving.collectEvent(new AdRequest.Event(
                "conv-1", "CONVERSION", bidId, clickAt.plusMillis(2), orderId.toString()));
        assertThat(replay.duplicate()).isTrue();
        assertThatThrownBy(() -> serving.collectEvent(new AdRequest.Event(
                "conv-2", "CONVERSION", bidId, clickAt.plusMillis(3), orderId.toString())))
                .isInstanceOf(AdException.class);
        assertThatThrownBy(() -> serving.collectEvent(new AdRequest.Event(
                "conv-1", "CONVERSION", bidId, clickAt.plusMillis(2), paidOrder(fixture, token).toString())))
                .isInstanceOf(AdException.class);
        AdResponse.Stats stats = campaigns.listStats(sellerId, fixture.campaignId(), null, null).getFirst();
        assertThat(stats.conversions()).isEqualTo(1);
        assertThat(stats.conversionValueMicros()).isEqualTo(10_000_000_000L);
        assertThat(stats.roas()).isEqualByComparingTo(new BigDecimal("10000"));
    }

    @Test
    void legacyAutomaticCounterexampleMixesTwoOrdersAndAuditDoesNotChangeHistory() {
        Fixture fixture = createCampaign(3);
        String bidId = serving.bid(bidRequest(fixture.sellerId(), "legacy-mixed"))
                .seatbid().getFirst().bid().getFirst().id();
        serving.applyAuctionResults(new AdRequest.AuctionResults(
                List.of(new AdRequest.AuctionResults.Result(bidId, "WON"))));
        Instant click = Instant.now().minusSeconds(10);
        serving.collectEvent(new AdRequest.Event("mixed-imp", "IMPRESSION", bidId, click.minusSeconds(1)));
        serving.collectEvent(new AdRequest.Event("mixed-click", "CLICK", bidId, click));
        String token = attributionToken(bidId);
        UUID orderA = paidOrder(fixture, token, 2);
        UUID orderB = paidOrder(fixture, token);
        jdbc.update("UPDATE purchase_order SET updated_at = ? WHERE order_id = ?",
                Timestamp.from(click.plusSeconds(1)), orderA);
        jdbc.update("UPDATE purchase_order SET updated_at = ? WHERE order_id = ?",
                Timestamp.from(click.plusSeconds(2)), orderB);
        serving.reconcileConversions();
        UUID id = UUID.fromString(bidId);
        var before = jdbc.queryForMap("""
                SELECT e.order_id, e.value_micros, count(*) AS lines
                FROM ad_event e JOIN ad_conversion_item i ON i.conversion_event_id = e.event_id
                WHERE e.bid_id = ? GROUP BY e.order_id, e.value_micros
                """, id);
        assertThat(before).containsEntry("order_id", orderA)
                .containsEntry("value_micros", 30_000_000_000L).containsEntry("lines", 2L);
        assertThat(serving.auditConversionAttribution().get(AdAttributionCheck.MIXED)).isPositive();
        assertThat(jdbc.queryForObject("SELECT value_micros FROM ad_event WHERE event_id = ?",
                Long.class, "order-paid:" + bidId)).isEqualTo(30_000_000_000L);
    }

    @Test
    void legacyNullTokenOrderStillConvertsThroughExplicitApi() {
        Fixture fixture = createCampaign(2);
        UUID sellerId = fixture.sellerId();
        AdResponse.OpenRtbBid response = serving.bid(bidRequest(sellerId, "req-legacy"));
        String bidId = response.seatbid().getFirst().bid().getFirst().id();
        jdbc.update("UPDATE ad_bid_reservation SET attribution_token = NULL WHERE bid_id = ?",
                UUID.fromString(bidId));
        serving.applyAuctionResults(new AdRequest.AuctionResults(
                List.of(new AdRequest.AuctionResults.Result(bidId, "WON"))));
        Instant clickAt = Instant.now();
        serving.collectEvent(new AdRequest.Event("legacy-imp", "IMPRESSION", bidId, clickAt.minusSeconds(1)));
        serving.collectEvent(new AdRequest.Event("legacy-click", "CLICK", bidId, clickAt));
        UUID orderId = paidOrder(fixture, null);

        AdResponse.EventResult conversion = serving.collectEvent(new AdRequest.Event(
                "legacy-conv", "CONVERSION", bidId, clickAt.plusMillis(1), orderId.toString()));
        assertThat(conversion.type()).isEqualTo("CONVERSION");
    }

    @Test
    void cartAttributionTokenSurvivesQuantityUpdateAndCheckoutSnapshot() {
        Fixture fixture = createCampaign(2);
        String buyerRef = "token-buyer-" + UUID.randomUUID();
        String token = "ad_" + UUID.randomUUID();

        CartResponse added = carts.setItemQuantity(fixture.sellerId(), buyerRef, fixture.skuId(), 1, token);
        assertThat(added.items()).singleElement().extracting(item -> item.attributionToken()).isEqualTo(token);
        CartResponse updated = carts.setItemQuantity(fixture.sellerId(), buyerRef, fixture.skuId(), 2);
        assertThat(updated.items()).singleElement().extracting(item -> item.attributionToken()).isEqualTo(token);

        CheckoutResponse response = checkout.checkout(buyerRef, "checkout-" + buyerRef);
        UUID orderId = response.orders().getFirst().orderId();
        assertThat(jdbc.queryForObject("""
                SELECT attribution_token FROM order_item WHERE order_id = ?
                """, String.class, orderId)).isEqualTo(token);
    }

    @Test
    void serverReconcilesPaidOrderFromAttributionTokenOnce() {
        Fixture fixture = createCampaign(2);
        UUID sellerId = fixture.sellerId();
        AdResponse.OpenRtbBid response = serving.bid(bidRequest(sellerId, "req-reconcile"));
        String bidId = response.seatbid().getFirst().bid().getFirst().id();
        String token = attributionToken(bidId);
        serving.applyAuctionResults(new AdRequest.AuctionResults(
                List.of(new AdRequest.AuctionResults.Result(bidId, "WON"))));
        Instant clickAt = Instant.now().minusSeconds(5);
        serving.collectEvent(new AdRequest.Event("rec-imp", "IMPRESSION", bidId, clickAt.minusSeconds(1)));
        serving.collectEvent(new AdRequest.Event("rec-click", "CLICK", bidId, clickAt));
        UUID orderId = paidOrder(fixture, token);

        assertThat(serving.reconcileConversions()).isEqualTo(1);
        assertThat(serving.reconcileConversions()).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM ad_event WHERE bid_id = ? AND event_type = 'CONVERSION'
                """, Integer.class, UUID.fromString(bidId))).isEqualTo(1);
        AdResponse.Stats stats = campaigns.listStats(sellerId, fixture.campaignId(), null, null).getFirst();
        assertThat(stats.conversions()).isEqualTo(1);
        assertThat(stats.conversionValueMicros()).isEqualTo(10_000_000_000L);
        assertThat(jdbc.queryForObject("""
                SELECT order_id FROM ad_event WHERE bid_id = ? AND event_type = 'CONVERSION'
                """, UUID.class, UUID.fromString(bidId))).isEqualTo(orderId);
    }

    private UUID paidOrder(Fixture fixture, String attributionToken) {
        return paidOrder(fixture, attributionToken, 1);
    }

    private UUID paidOrder(Fixture fixture, String attributionToken, int quantity) {
        UUID orderId = UUID.randomUUID();
        UUID checkoutId = UUID.randomUUID();
        long total = 10_000L * quantity;
        jdbc.update("""
                INSERT INTO buyer_checkout(checkout_id, buyer_ref, idempotency_key, state, total_won,
                                           created_at, updated_at)
                VALUES (?, 'ad-buyer', ?, 'PAID', ?, now(), now())
                """, checkoutId, "ad-checkout-" + checkoutId, total);
        jdbc.update("""
                INSERT INTO purchase_order(order_id, seller_id, buyer_ref, state, checkout_expires_at,
                                           created_at, updated_at, order_source, checkout_id)
                VALUES (?, ?, 'ad-buyer', 'PAID', now(), now(), now(), 'CART', ?)
                """, orderId, fixture.sellerId(), checkoutId);
        jdbc.update("""
                INSERT INTO order_item(order_item_id, order_id, product_id, seller_id, sku_id, product_name,
                                       quantity, unit_price_won, attribution_token)
                VALUES (?, ?, ?, ?, ?, 'Ad product', ?, 10000, ?)
                """, UUID.randomUUID(), orderId, fixture.productId(), fixture.sellerId(), fixture.skuId(),
                quantity, attributionToken);
        return orderId;
    }

    @Test
    void refundsAdjustConversionValueIdempotentlyWithoutMutatingOriginalConversion() {
        Fixture fixture = createCampaign(2);
        UUID sellerId = fixture.sellerId();
        AdResponse.OpenRtbBid response = serving.bid(bidRequest(sellerId, "req-adjust"));
        String bidId = response.seatbid().getFirst().bid().getFirst().id();
        String token = attributionToken(bidId);
        serving.applyAuctionResults(new AdRequest.AuctionResults(
                List.of(new AdRequest.AuctionResults.Result(bidId, "WON"))));
        Instant clickAt = Instant.now().minusSeconds(5);
        serving.collectEvent(new AdRequest.Event("adj-imp", "IMPRESSION", bidId, clickAt.minusSeconds(1)));
        serving.collectEvent(new AdRequest.Event("adj-click", "CLICK", bidId, clickAt));
        UUID orderId = paidOrder(fixture, token, 2);
        UUID orderItemId = jdbc.queryForObject(
                "SELECT order_item_id FROM order_item WHERE order_id = ?", UUID.class, orderId);
        assertThat(serving.reconcileConversions()).isEqualTo(1);
        String conversionEventId = jdbc.queryForObject(
                "SELECT event_id FROM ad_event WHERE bid_id = ? AND event_type = 'CONVERSION'",
                String.class, UUID.fromString(bidId));
        AdResponse.Stats initial = campaigns.listStats(sellerId, fixture.campaignId(), null, null).getFirst();
        assertThat(initial.conversions()).isEqualTo(1);
        assertThat(initial.conversionValueMicros()).isEqualTo(20_000_000_000L);

        UUID pendingRefund = UUID.randomUUID();
        AdAttributionFixture.insertRefund(jdbc, orderId, fixture.sellerId(), orderItemId, pendingRefund, 10_000L, "PENDING");
        assertThat(serving.reconcileConversionAdjustments()).isZero();
        assertThat(campaigns.listStats(sellerId, fixture.campaignId(), null, null).getFirst().conversionValueMicros())
                .isEqualTo(20_000_000_000L);

        jdbc.update("UPDATE order_refund_request SET payment_refund_status = 'COMPLETED' WHERE refund_id = ?",
                pendingRefund);
        assertThat(serving.reconcileConversionAdjustments()).isEqualTo(1);
        AdResponse.Stats afterFirst = campaigns.listStats(sellerId, fixture.campaignId(), null, null).getFirst();
        assertThat(afterFirst.conversions()).isEqualTo(1);
        assertThat(afterFirst.conversionValueMicros()).isEqualTo(10_000_000_000L);

        UUID completedRefund = UUID.randomUUID();
        AdAttributionFixture.insertRefund(jdbc, orderId, fixture.sellerId(), orderItemId, completedRefund, 10_000L, "COMPLETED");
        assertThat(serving.reconcileConversionAdjustments()).isEqualTo(1);
        assertThat(serving.reconcileConversionAdjustments()).isZero();
        AdResponse.Stats afterFull = campaigns.listStats(sellerId, fixture.campaignId(), null, null).getFirst();
        assertThat(afterFull.conversions()).isZero();
        assertThat(afterFull.conversionValueMicros()).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT value_micros FROM ad_event WHERE event_id = ?", Long.class, conversionEventId))
                .isEqualTo(20_000_000_000L);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM ad_conversion_adjustment WHERE conversion_event_id = ?",
                Integer.class, conversionEventId)).isEqualTo(2);
        assertThatThrownBy(() -> jdbc.update(
                "UPDATE ad_event SET value_micros = 0 WHERE event_id = ?", conversionEventId))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void dailyConversionSnapshotIsFixedIdempotentAndNetMatchesOriginalPlusAdjustment() {
        Fixture fixture = createCampaign(2);
        UUID sellerId = fixture.sellerId();
        AdResponse.OpenRtbBid response = serving.bid(bidRequest(sellerId, "req-snapshot"));
        String bidId = response.seatbid().getFirst().bid().getFirst().id();
        String token = attributionToken(bidId);
        serving.applyAuctionResults(new AdRequest.AuctionResults(
                List.of(new AdRequest.AuctionResults.Result(bidId, "WON"))));
        Instant clickAt = Instant.now().minusSeconds(5);
        serving.collectEvent(new AdRequest.Event("snap-imp", "IMPRESSION", bidId, clickAt.minusSeconds(1)));
        serving.collectEvent(new AdRequest.Event("snap-click", "CLICK", bidId, clickAt));
        UUID orderId = paidOrder(fixture, token, 2);
        UUID orderItemId = jdbc.queryForObject(
                "SELECT order_item_id FROM order_item WHERE order_id = ?", UUID.class, orderId);
        assertThat(serving.reconcileConversions()).isEqualTo(1);
        UUID firstRefund = UUID.randomUUID();
        AdAttributionFixture.insertRefund(jdbc, orderId, sellerId, orderItemId, firstRefund, 10_000L, "COMPLETED");
        assertThat(serving.reconcileConversionAdjustments()).isEqualTo(1);

        LocalDate day = jdbc.queryForObject("""
                SELECT CAST(occurred_at AT TIME ZONE 'UTC' AS date)
                FROM ad_event WHERE bid_id = ? AND event_type = 'CONVERSION'
                """, LocalDate.class, UUID.fromString(bidId));
        clock.set(day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant());
        assertThat(serving.captureConversionDailySnapshot(day)).isPositive();
        assertThat(serving.captureConversionDailySnapshot(day)).isZero();

        var snapshot = jdbc.queryForMap("""
                SELECT original_value_micros, adjustment_value_micros, net_value_micros,
                       conversion_count, captured_at
                FROM ad_conversion_daily_snapshot
                WHERE campaign_id = ? AND snapshot_date = ?
                """, fixture.campaignId(), day);
        long original = ((Number) snapshot.get("original_value_micros")).longValue();
        long adjustment = ((Number) snapshot.get("adjustment_value_micros")).longValue();
        long net = ((Number) snapshot.get("net_value_micros")).longValue();
        assertThat(original).isEqualTo(20_000_000_000L);
        assertThat(adjustment).isEqualTo(-10_000_000_000L);
        assertThat(net).isEqualTo(original + adjustment);
        assertThat(((Number) snapshot.get("conversion_count")).longValue()).isEqualTo(1L);
        assertThat(snapshot.get("captured_at")).isNotNull();

        UUID secondRefund = UUID.randomUUID();
        AdAttributionFixture.insertRefund(jdbc, orderId, sellerId, orderItemId, secondRefund, 10_000L, "COMPLETED");
        assertThat(serving.reconcileConversionAdjustments()).isEqualTo(1);
        assertThat(serving.captureConversionDailySnapshot(day)).isZero();
        AdResponse.Stats fixed = campaigns.listStats(sellerId, fixture.campaignId(), day, day).getFirst();
        assertThat(fixed.conversions()).isEqualTo(1);
        assertThat(fixed.conversionValueMicros()).isEqualTo(net);
        assertThat(jdbc.queryForMap("""
                SELECT original_value_micros, adjustment_value_micros, net_value_micros,
                       conversion_count, captured_at
                FROM ad_conversion_daily_snapshot
                WHERE campaign_id = ? AND snapshot_date = ?
                """, fixture.campaignId(), day)).isEqualTo(snapshot);
        assertThatThrownBy(() -> jdbc.update("""
                UPDATE ad_conversion_daily_snapshot SET net_value_micros = 0
                WHERE campaign_id = ? AND snapshot_date = ?
                """, fixture.campaignId(), day)).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("""
                DELETE FROM ad_conversion_daily_snapshot
                WHERE campaign_id = ? AND snapshot_date = ?
                """, fixture.campaignId(), day)).isInstanceOf(DataAccessException.class);
    }

    @Test
    void providerReversalAllocatesAfterCompletedRefundWithoutDoubleSubtraction() {
        Fixture fixture = createCampaign(2);
        UUID sellerId = fixture.sellerId();
        AdResponse.OpenRtbBid response = serving.bid(bidRequest(sellerId, "req-reversal-adjust"));
        String bidId = response.seatbid().getFirst().bid().getFirst().id();
        String token = attributionToken(bidId);
        serving.applyAuctionResults(new AdRequest.AuctionResults(
                List.of(new AdRequest.AuctionResults.Result(bidId, "WON"))));
        Instant clickAt = Instant.now().minusSeconds(5);
        serving.collectEvent(new AdRequest.Event("rev-imp", "IMPRESSION", bidId, clickAt.minusSeconds(1)));
        serving.collectEvent(new AdRequest.Event("rev-click", "CLICK", bidId, clickAt));
        UUID orderId = paidOrder(fixture, token, 2);
        UUID orderItemId = jdbc.queryForObject(
                "SELECT order_item_id FROM order_item WHERE order_id = ?", UUID.class, orderId);
        assertThat(serving.reconcileConversions()).isEqualTo(1);
        String conversionEventId = jdbc.queryForObject(
                "SELECT event_id FROM ad_event WHERE bid_id = ? AND event_type = 'CONVERSION'",
                String.class, UUID.fromString(bidId));

        UUID completedRefund = UUID.randomUUID();
        AdAttributionFixture.insertRefund(jdbc, orderId, sellerId, orderItemId, completedRefund, 10_000L, "COMPLETED");
        assertThat(serving.reconcileConversionAdjustments()).isEqualTo(1);
        assertThat(campaigns.listStats(sellerId, fixture.campaignId(), null, null).getFirst()
                .conversionValueMicros()).isEqualTo(10_000_000_000L);

        UUID adjustmentId = AdAttributionFixture.insertProviderLoss(jdbc, orderId, "REVERSAL", 10_000L, "POSTED");
        assertThat(serving.reconcileConversionAdjustments()).isEqualTo(1);
        assertThat(serving.reconcileConversionAdjustments()).isZero();
        assertThat(campaigns.listStats(sellerId, fixture.campaignId(), null, null).getFirst()
                .conversionValueMicros()).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM ad_conversion_adjustment
                WHERE conversion_event_id = ? AND source_type = 'PAYMENT_REVERSAL'
                """, Integer.class, conversionEventId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT delta_value_micros FROM ad_conversion_adjustment
                WHERE conversion_event_id = ? AND source_type = 'PAYMENT_REVERSAL'
                """, Long.class, conversionEventId)).isEqualTo(-10_000_000_000L);
        assertThat(jdbc.queryForObject("""
                SELECT source_id FROM ad_conversion_adjustment
                WHERE conversion_event_id = ? AND source_type = 'PAYMENT_REVERSAL'
                """, String.class, conversionEventId)).isEqualTo(adjustmentId + ":" + orderItemId);
        assertThat(jdbc.queryForObject(
                "SELECT value_micros FROM ad_event WHERE event_id = ?", Long.class, conversionEventId))
                .isEqualTo(20_000_000_000L);
    }

    @Test
    void providerDisputeAppliesOnlyAfterPostedAndRetriesIdempotently() {
        Fixture fixture = createCampaign(2);
        UUID sellerId = fixture.sellerId();
        AdResponse.OpenRtbBid response = serving.bid(bidRequest(sellerId, "req-dispute-adjust"));
        String bidId = response.seatbid().getFirst().bid().getFirst().id();
        String token = attributionToken(bidId);
        serving.applyAuctionResults(new AdRequest.AuctionResults(
                List.of(new AdRequest.AuctionResults.Result(bidId, "WON"))));
        Instant clickAt = Instant.now().minusSeconds(5);
        serving.collectEvent(new AdRequest.Event("disp-imp", "IMPRESSION", bidId, clickAt.minusSeconds(1)));
        serving.collectEvent(new AdRequest.Event("disp-click", "CLICK", bidId, clickAt));
        UUID orderId = paidOrder(fixture, token, 1);
        UUID orderItemId = jdbc.queryForObject(
                "SELECT order_item_id FROM order_item WHERE order_id = ?", UUID.class, orderId);
        assertThat(serving.reconcileConversions()).isEqualTo(1);
        UUID adjustmentId = AdAttributionFixture.insertProviderLoss(jdbc, orderId, "DISPUTE", 10_000L, "HOLD");
        assertThat(serving.reconcileConversionAdjustments()).isZero();
        assertThat(campaigns.listStats(sellerId, fixture.campaignId(), null, null).getFirst()
                .conversionValueMicros()).isEqualTo(10_000_000_000L);

        jdbc.update("""
                UPDATE payment_provider_adjustment SET status = 'POSTED', updated_at = now()
                WHERE adjustment_id = ?
                """, adjustmentId);
        assertThat(serving.reconcileConversionAdjustments()).isEqualTo(1);
        assertThat(serving.reconcileConversionAdjustments()).isZero();
        assertThat(campaigns.listStats(sellerId, fixture.campaignId(), null, null).getFirst()
                .conversionValueMicros()).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM ad_conversion_adjustment
                WHERE reason = 'DISPUTE' AND source_type = 'PAYMENT_DISPUTE' AND source_id = ?
                """, Integer.class, adjustmentId + ":" + orderItemId)).isEqualTo(1);
    }

    @Test
    void providerLossAllocationSkipsAlreadyRefundedItemAndMapsCheckoutOwner() {
        Fixture fixture = createCampaign(2);
        UUID sellerId = fixture.sellerId();
        UUID orderId = paidOrder(fixture, "contract-token-" + UUID.randomUUID(), 1);
        UUID refundedItemId = jdbc.queryForObject(
                "SELECT order_item_id FROM order_item WHERE order_id = ?", UUID.class, orderId);
        UUID otherItemId = UUID.randomUUID();
        String otherSku = "ad-sku-" + UUID.randomUUID();
        products.registerSku(sellerId, fixture.productId(), new ProductRequest.RegisterSellerSku(otherSku, 10_000, 10));
        jdbc.update("""
                INSERT INTO order_item(order_item_id, order_id, product_id, seller_id, sku_id, product_name,
                                       quantity, unit_price_won, coupon_discount_won)
                VALUES (?, ?, ?, ?, ?, 'Second ad product', 1, 10000, 0)
                """, otherItemId, orderId, fixture.productId(), sellerId, otherSku);
        jdbc.update("""
                UPDATE buyer_checkout SET total_won = 20000
                WHERE checkout_id = (SELECT checkout_id FROM purchase_order WHERE order_id = ?)
                """, orderId);
        AdAttributionFixture.insertRefund(jdbc, orderId, sellerId, refundedItemId, UUID.randomUUID(), 10_000L, "COMPLETED");
        UUID adjustmentId = AdAttributionFixture.insertProviderLoss(jdbc, orderId, "REVERSAL", 10_000L, "POSTED");

        assertThat(orders.findAttributionLosses(orderId))
                .singleElement()
                .satisfies(loss -> {
                    assertThat(loss.adjustmentId()).isEqualTo(adjustmentId);
                    assertThat(loss.orderId()).isEqualTo(orderId);
                    assertThat(loss.orderItemId()).isEqualTo(otherItemId);
                    assertThat(loss.kind()).isEqualTo("REVERSAL");
                    assertThat(loss.amountWon()).isEqualTo(10_000L);
                });
    }

    @Test
    void expiringWonReservationReleasesReservedBudget() {
        // 만료 시험에서 실행기의 지연이 첫 입찰을 거절하지 않도록 이 요청에만 시간을 넉넉히 준다.
        int tmax = 1_000;
        doReturn((long) tmax).when(adProperties).internalDeadlineMillis();
        Fixture fixture = createCampaign(1);
        UUID sellerId = fixture.sellerId();
        Instant reservedAt = clock.instant();
        clock.set(reservedAt);
        var deadline = meters.get("atlas.ad.no_bid").tag("reason", AdNoBidReason.DEADLINE.name()).counter();
        double before = deadline.count();
        AdResponse.OpenRtbBid response = serving.bid(bidRequest(sellerId, "req-expire", null, tmax));
        assertThat(response).as("만료 시험의 첫 입찰, DEADLINE 증가 %.0f건", deadline.count() - before).isNotNull();
        String bidId = response.seatbid().getFirst().bid().getFirst().id();
        assertThat(serving.applyAuctionResults(new AdRequest.AuctionResults(
                List.of(new AdRequest.AuctionResults.Result(bidId, "WON")))))
                .singleElement().extracting(AdResponse.BidOutcome::reservationStatus).isEqualTo("WON");
        assertThat(campaigns.reconcile(sellerId, fixture.campaignId()).reservedMicros()).isEqualTo(1_000_000L);
        clock.set(reservedAt.plusMillis(200));
        assertThat(serving.expireDue()).isEqualTo(1);
        AdResponse.Reconciliation reconciliation = campaigns.reconcile(sellerId, fixture.campaignId());
        assertThat(reconciliation.reservedMicros()).isZero();
        assertThat(reconciliation.matched()).isTrue();
        AdResponse.EventResult late = serving.collectEvent(
                new AdRequest.Event("late-imp", "IMPRESSION", bidId, clock.instant()));
        assertThat(late.charged()).isFalse();
    }

    @Test
    void concurrentBidsNeverExceedDailyBudget() throws Exception {
        Fixture fixture = createCampaign(10);
        UUID sellerId = fixture.sellerId();
        UUID campaignId = fixture.campaignId();
        int attempts = 32;
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<AdResponse.OpenRtbBid>> futures = new ArrayList<>();
        for (int i = 0; i < attempts; i++) {
            String requestId = "req-" + i;
            futures.add(pool.submit(() -> {
                start.await();
                return serving.bid(bidRequest(sellerId, requestId));
            }));
        }
        start.countDown();
        int wonBids = 0;
        for (Future<AdResponse.OpenRtbBid> future : futures) {
            if (future.get(10, TimeUnit.SECONDS) != null) wonBids++;
        }
        pool.shutdownNow();
        assertThat(wonBids).isEqualTo(10);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM ad_budget_bucket WHERE campaign_id = ?", Integer.class, campaignId))
                .isEqualTo(8);
        Long reserved = jdbc.queryForObject(
                "SELECT sum(reserved_micros) FROM ad_budget_bucket WHERE campaign_id = ?", Long.class,
                campaignId);
        Long spent = jdbc.queryForObject(
                "SELECT sum(spent_micros) FROM ad_budget_bucket WHERE campaign_id = ?", Long.class, campaignId);
        assertThat(reserved).isEqualTo(10_000_000L);
        assertThat(spent).isZero();
        assertThat(campaigns.reconcile(sellerId, campaignId).matched()).isTrue();
    }
}
