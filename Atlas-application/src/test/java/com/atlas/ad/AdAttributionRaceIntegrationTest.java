package com.atlas.ad;

import static com.atlas.ad.AdAttributionFixture.CLICK;
import static com.atlas.ad.AdAttributionFixture.NOW;
import static com.atlas.ad.AdAttributionFixture.insertProviderLoss;
import static com.atlas.ad.AdAttributionFixture.insertRefund;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.atlas.account.service.AccountService;
import com.atlas.ad.AdAttributionFixture.Bid;
import com.atlas.ad.AdAttributionFixture.Listing;
import com.atlas.ad.AdAttributionFixture.Purchase;
import com.atlas.ad.dto.request.AdRequest;
import com.atlas.ad.dto.response.AdResponse;
import com.atlas.ad.exception.AdException;
import com.atlas.ad.model.AdAttributionCheck;
import com.atlas.ad.service.AdCampaignService;
import com.atlas.ad.service.AdServingService;
import com.atlas.support.SharedPostgresContainer;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(properties = {
        "atlas.ad.attribution-mode=single-order", "atlas.ad.conversion-batch-size=200",
        "atlas.ad.internal-deadline-millis=10000", "atlas.ad.reservation-ttl-millis=300000",
        "atlas.ad.attribution-window-millis=604800000", "atlas.ad.frequency-cap.enabled=false",
        "atlas.scheduling.enabled=false", "atlas.payment.provider=disabled", "atlas.ad.close-mode=guarded",
        "atlas.ad.close-start-day=2026-11-30"
})
@AutoConfigureMockMvc
@Import(AdAttributionFixture.FixedTime.class)
class AdAttributionRaceIntegrationTest {
    @Container
    static final SharedPostgresContainer DB = SharedPostgresContainer.create().withDatabaseName("ad_attribution");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", DB::getJdbcUrl);
        registry.add("spring.datasource.username", DB::getUsername);
        registry.add("spring.datasource.password", DB::getPassword);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> 32);
    }

    @Autowired private ApplicationContext context;
    @Autowired private AdServingService serving;
    @Autowired private AdCampaignService campaigns;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private MockMvc http;
    private AdAttributionFixture fixture;
    private Listing listing;

    @BeforeEach
    void setUp() {
        fixture = new AdAttributionFixture(context);
        listing = fixture.listing();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void oneOrderAndOnlyItsRefundAndLossReceiptsDriveRoas(boolean explicit) throws Exception {
        Bid bid = fixture.charged(listing, CLICK);
        Purchase a = fixture.first(listing, bid);
        Purchase b = fixture.other(listing, bid);
        Listing unrelated = fixture.listing(8_000);
        fixture.purchase(unrelated, bid.token(), UUID.randomUUID(), CLICK, false, 0);
        AdRequest.Event wrong = bid.conversion(b.id(), CLICK.plusSeconds(5));
        http.perform(post("/api/ad/events").contentType(MediaType.APPLICATION_JSON)
                        .content(json(wrong)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("AD_CONFLICT"));
        assertThat(countConversions(bid)).isZero();
        AdRequest.Event right = bid.conversion(a.id(), CLICK.plusSeconds(5));
        if (explicit) {
            http.perform(post("/api/ad/events").contentType(MediaType.APPLICATION_JSON).content(json(right)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.duplicate").value(false));
            http.perform(post("/api/ad/events").contentType(MediaType.APPLICATION_JSON).content(json(right)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.duplicate").value(true));
        }
        serving.reconcileConversions();
        assertSelected(bid, a, 25_000_000_000L, CLICK.plusSeconds(1));
        assertThat(stats(CLICK).roas()).isEqualByComparingTo(new BigDecimal("25000"));
        assertThat(stats(CLICK).conversions()).isEqualTo(1);
        UUID account = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO user_account(account_id, email, password_hash, email_verified_at)
                VALUES (?, ?, 'integration-test-password-hash', now())
                """, account, account + "@example.test");
        context.getBean(AccountService.class).linkSeller(account, listing.seller());
        assertStatsResponse(account, 25_000_000_000L);
        assertThatThrownBy(() -> serving.collectEvent(wrong)).isInstanceOf(AdException.class);
        assertThatThrownBy(() -> serving.collectEvent(
                new AdRequest.Event("replacement", "CONVERSION", bid.id().toString(), CLICK.plusSeconds(2),
                        a.id().toString()))).isInstanceOf(AdException.class);

        UUID refundA = UUID.randomUUID();
        insertRefund(jdbc, b.id(), listing.seller(), b.first(), UUID.randomUUID(), 7_000, "COMPLETED");
        insertRefund(jdbc, a.id(), listing.seller(), a.first(), refundA, 10_000, "PENDING");
        serving.reconcileConversionAdjustments();
        assertThat(stats(CLICK).conversionValueMicros()).isEqualTo(25_000_000_000L);
        jdbc.update("UPDATE order_refund_request SET payment_refund_status = 'COMPLETED' WHERE refund_id = ?",
                refundA);
        UUID dispute = insertProviderLoss(jdbc, a.id(), "DISPUTE", 3_000, "HOLD");
        serving.reconcileConversionAdjustments();
        assertThat(stats(CLICK).conversionValueMicros()).isEqualTo(15_000_000_000L);
        jdbc.update("UPDATE payment_provider_adjustment SET status = 'POSTED', updated_at = now() WHERE adjustment_id = ?",
                dispute);
        serving.reconcileConversionAdjustments();
        serving.reconcileConversionAdjustments();
        assertThat(stats(CLICK).conversionValueMicros()).isEqualTo(12_000_000_000L);
        assertStatsResponse(account, 12_000_000_000L);
        assertThat(stats(CLICK).roas()).isEqualByComparingTo(new BigDecimal("12000"));
        assertThat(jdbc.query("""
                SELECT source_type, source_id, delta_value_micros FROM ad_conversion_adjustment WHERE bid_id = ?
                """, (row, index) -> row.getString(1) + ":" + row.getString(2) + ":" + row.getLong(3), bid.id()))
                .containsExactlyInAnyOrder("ORDER_REFUND:" + refundA + ":" + a.first() + ":-10000000000",
                        "PAYMENT_DISPUTE:" + dispute + ":" + a.first() + ":-2000000000",
                        "PAYMENT_DISPUTE:" + dispute + ":" + a.second() + ":-1000000000");
        assertSelected(bid, a, 25_000_000_000L, CLICK.plusSeconds(1));
        assertThat(jdbc.queryForObject("SELECT updated_at FROM purchase_order WHERE order_id = ?",
                Timestamp.class, a.id()).toInstant()).isEqualTo(CLICK.plusSeconds(1));
    }

    @Test
    void neverRepricesPostedProviderSharesWhenRefundCompletesLate() {
        Bid bid = fixture.charged(listing, CLICK);
        Purchase a = fixture.first(listing, bid);
        serving.reconcileConversions();
        insertProviderLoss(jdbc, a.id(), "DISPUTE", 3_000, "POSTED");
        serving.reconcileConversionAdjustments();
        assertThat(stats(CLICK).conversionValueMicros()).isEqualTo(22_000_000_000L);
        long prior = serving.auditConversionAttribution().get(AdAttributionCheck.ALLOCATION_DRIFT);
        insertRefund(jdbc, a.id(), listing.seller(), a.first(), UUID.randomUUID(), 10_000, "COMPLETED");
        serving.reconcileConversionAdjustments();
        assertThat(serving.auditConversionAttribution().get(AdAttributionCheck.ALLOCATION_DRIFT))
                .isEqualTo(prior + 1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ad_conversion_adjustment WHERE bid_id = ?",
                Long.class, bid.id())).isEqualTo(2);
        assertThat(stats(CLICK).conversionValueMicros()).isEqualTo(22_000_000_000L);
    }

    @Test
    void paymentAndRequestWindowsAreBothCheckedAndLatePollingKeepsEligibleOrder() {
        Instant end = NOW.minusSeconds(1);
        Instant start = end.minusMillis(604_800_000L);
        Bid bid = fixture.charged(listing, start);
        Purchase before = fixture.purchase(listing, bid.token(), UUID.randomUUID(), start.minusNanos(1000), true, 0);
        Purchase atEnd = fixture.purchase(listing, bid.token(), UUID.randomUUID(), end, false, 0);
        fixture.purchase(listing, bid.token(), UUID.randomUUID(), end.plusNanos(1000), false, 0);
        assertConflict(bid.conversion(before.id(), start));
        assertConflict(bid.conversion(atEnd.id(), start.minusNanos(1000)));
        assertConflict(bid.conversion(atEnd.id(), end.plusNanos(1000)));
        serving.reconcileConversions();
        assertSelected(bid, atEnd, 7_000_000_000L, end);

        Bid missing = fixture.charged(listing, start);
        serving.reconcileConversions();
        assertThat(closed(missing)).isTrue();
        Purchase late = fixture.purchase(listing, missing.token(), UUID.randomUUID(), end, true, 0);
        serving.collectEvent(new AdRequest.Event("late-click:" + missing.id(), "CLICK",
                missing.id().toString(), end));
        assertConflict(missing.conversion(late.id(), end));
        serving.reconcileConversions();
        assertThat(countConversions(missing)).isZero();
    }

    @Test
    void latestNonFutureClickControlsWindowAndPaymentDayIsNotSubmissionDay() {
        Instant previous = CLICK.minusSeconds(3);
        Bid bid = fixture.charged(listing, null);
        Purchase order = fixture.purchase(listing, bid.token(), UUID.randomUUID(), previous, false, 0);
        AdRequest.Event request = bid.conversion(order.id(), CLICK.plusSeconds(8));
        assertConflict(request);
        serving.collectEvent(new AdRequest.Event("future:" + bid.id(), "CLICK", bid.id().toString(),
                NOW.plusSeconds(1)));
        assertConflict(request);
        serving.collectEvent(new AdRequest.Event("earlier:" + bid.id(), "CLICK", bid.id().toString(),
                previous));
        serving.collectEvent(request);
        assertSelected(bid, order, 7_000_000_000L, previous);
        assertThat(stats(previous).conversionValueMicros()).isEqualTo(7_000_000_000L);
        assertThat(stats(CLICK).conversions()).isZero();
        assertConflict(bid.conversion(order.id(), CLICK.plusSeconds(9)));

        Bid moreClicks = fixture.charged(listing, CLICK);
        Purchase earlier = fixture.first(listing, moreClicks);
        serving.collectEvent(new AdRequest.Event("new:" + moreClicks.id(), "CLICK", moreClicks.id().toString(),
                CLICK.plusSeconds(2)));
        assertConflict(moreClicks.conversion(earlier.id(), CLICK.plusSeconds(3)));
        serving.reconcileConversions();
        assertThat(countConversions(moreClicks)).isZero();
    }

    @Test
    void legacyNullTokenOnlyMatchesAnExplicitNullAndOneWonDiscountGoesToFirstRefund() {
        Bid bid = fixture.charged(listing, CLICK);
        jdbc.update("UPDATE ad_bid_reservation SET attribution_token = NULL WHERE bid_id = ?", bid.id());
        Purchase notNull = fixture.first(listing, bid);
        assertConflict(bid.conversion(notNull.id(), CLICK));
        Purchase a = fixture.purchase(listing, null, UUID.randomUUID(), CLICK.minusSeconds(5), true, 1);
        serving.reconcileConversions();
        assertThat(countConversions(bid)).isZero();
        serving.collectEvent(bid.conversion(a.id(), CLICK));
        assertSelected(bid, a, 24_999_000_000L, CLICK);
        insertRefund(jdbc, a.id(), listing.seller(), a.first(), UUID.randomUUID(), 9_999, "COMPLETED");
        serving.reconcileConversionAdjustments();
        assertThat(stats(CLICK).conversionValueMicros()).isEqualTo(15_000_000_000L);
    }

    @Test
    void equalPaidTimesFollowUnsignedUuidTextEvenWhenServiceReturnsSignedUuidOrder() {
        Bid bid = fixture.charged(listing, CLICK);
        Purchase signedFirst = fixture.purchase(listing, bid.token(),
                UUID.fromString("80000000-0000-4000-9000-000000000000"), CLICK, false, 0);
        Purchase textFirst = fixture.purchase(listing, bid.token(),
                UUID.fromString("7fffffff-0000-4000-9000-000000000000"), CLICK, true, 0);
        assertConflict(bid.conversion(signedFirst.id(), CLICK));
        serving.reconcileConversions();
        assertSelected(bid, textFirst, 25_000_000_000L, CLICK);
    }

    @Test
    void overflowingFirstOrderIsNotPartiallyStoredSilentlyClosedOrReplacedWithTheNextOrder() {
        Listing huge = fixture.listing(Long.MAX_VALUE / 1_000_000L + 1);
        Instant start = CLICK.minusSeconds(8 * 86_400L);
        Bid bid = fixture.charged(huge, start);
        Purchase impossible = fixture.purchase(huge, bid.token(), UUID.randomUUID(), start, false, 0);
        fixture.purchase(huge, bid.token(), UUID.randomUUID(), start.plusSeconds(1), true, 0);
        assertConflict(bid.conversion(impossible.id(), start));
        serving.reconcileConversions();
        assertThat(countConversions(bid)).isZero();
        assertThat(closed(bid)).isFalse();
        for (String path : List.of("explicit", "automatic")) {
            assertThat(context.getBean(MeterRegistry.class).get("atlas.ad.attribution.decision")
                    .tag("path", path).tag("outcome", "overflow").counter().count()).isPositive();
        }
    }

    @Test
    void omittedTimeLegacyReplayRequiresTheOriginalHashIncludingItsPrecision() throws Exception {
        for (boolean exact : List.of(false, true)) {
            Bid bid = fixture.charged(listing, CLICK);
            Purchase order = fixture.first(listing, bid);
            AdRequest.Event request = bid.conversion(order.id(), null);
            Instant originalTime = exact ? NOW : NOW.plusNanos(1);
            String original = request.eventId() + "|CONVERSION|" + bid.id() + "|" + originalTime + "|"
                    + order.id() + "|25000000000";
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(original.getBytes(StandardCharsets.UTF_8)));
            jdbc.update("""
                    INSERT INTO ad_event(event_id, event_type, bid_id, occurred_at, received_at, payload_hash,
                                         order_id, value_micros)
                    VALUES (?, 'CONVERSION', ?, ?, ?, ?, ?, 25000000000)
                    """, request.eventId(), bid.id(), Timestamp.from(NOW), Timestamp.from(NOW), hash, order.id());
            snapshot(request.eventId(), order.first(), 20_000_000_000L);
            snapshot(request.eventId(), order.second(), 5_000_000_000L);
            if (exact) {
                assertThat(serving.collectEvent(request).duplicate()).isTrue();
            } else {
                assertConflict(request);
            }
            assertThat(serving.collectEvent(bid.conversion(order.id(), originalTime)).duplicate()).isTrue();
            assertSelected(bid, order, 25_000_000_000L, NOW);
        }
    }

    @Test
    void malformedAndUnknownOrderAreNotConvertedIntoASelectionConflict() throws Exception {
        Bid bid = fixture.charged(listing, CLICK);
        fixture.first(listing, bid);
        String body = json(bid.conversion(UUID.randomUUID(), CLICK));
        for (String order : List.of("null", "\"not-a-uuid\"", "\"0-0-0-0-0\"", "\"" + UUID.randomUUID() + "\"")) {
            http.perform(post("/api/ad/events").contentType(MediaType.APPLICATION_JSON)
                            .content(body.substring(0, body.indexOf("\"orderId\"")) + "\"orderId\":" + order + "}"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
        assertThat(countConversions(bid)).isZero();
        serving.reconcileConversions();
    }

    @Test
    void noMatchingFirstPageCannotHideTheNextEligibleBid() {
        for (int index = 0; index < 200; index++) fixture.charged(listing, CLICK.minusSeconds(20));
        Bid bid = fixture.charged(listing, CLICK.plusSeconds(1));
        Purchase a = fixture.first(listing, bid);
        serving.reconcileConversions();
        assertSelected(bid, a, 25_000_000_000L, CLICK.plusSeconds(1));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(35)
    void orderCommittedDuringLockWaitWinsButLateCommitCannotReplaceIt(boolean expiredWithoutHint) throws Exception {
        Instant click = expiredWithoutHint ? CLICK.minusSeconds(8 * 86_400L) : CLICK;
        Bid bid = fixture.charged(listing, click);
        if (!expiredWithoutHint) fixture.other(listing, bid);
        try (var pool = Executors.newFixedThreadPool(2)) {
            CountDownLatch locked = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            var blocker = pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
                jdbc.queryForObject("SELECT bid_id FROM ad_bid_reservation WHERE bid_id = ? FOR UPDATE",
                        UUID.class, bid.id());
                locked.countDown();
                await(release);
            }));
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            var automatic = pool.submit(() -> {
                return serving.reconcileConversions();
            });
            Purchase a;
            try {
                awaitDatabaseWait();
                a = fixture.purchase(listing, bid.token(), UUID.randomUUID(), click.plusSeconds(1), true, 0);
            } finally {
                release.countDown();
            }
            blocker.get(10, TimeUnit.SECONDS);
            automatic.get(10, TimeUnit.SECONDS);
            assertSelected(bid, a, 25_000_000_000L, click.plusSeconds(1));
            assertThat(closed(bid)).isFalse();
        }
        Bid second = fixture.charged(listing, CLICK);
        Purchase b = fixture.other(listing, second);
        serving.reconcileConversions();
        Purchase late = fixture.first(listing, second);
        insertRefund(jdbc, late.id(), listing.seller(), late.first(), UUID.randomUUID(), 10_000, "COMPLETED");
        serving.reconcileConversions();
        serving.reconcileConversionAdjustments();
        assertSelected(second, b, 7_000_000_000L, CLICK.plusSeconds(2));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ad_conversion_adjustment WHERE bid_id = ?",
                Long.class, second.id())).isZero();
    }

    @Test
    @Timeout(35)
    void explicitAndAutomaticArrivalsCommitOneEventAndOneSetOfItems() throws Exception {
        Bid bid = fixture.charged(listing, CLICK);
        Purchase a = fixture.first(listing, bid);
        fixture.other(listing, bid);
        AdRequest.Event request = bid.conversion(a.id(), CLICK.plusSeconds(3));
        try (var pool = Executors.newFixedThreadPool(2)) {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            var explicit = pool.submit(() -> {
                ready.countDown();
                await(start);
                try {
                    return !serving.collectEvent(request).duplicate();
                } catch (AdException rejected) {
                    assertThat(rejected.code()).isEqualTo(AdException.Code.EVENT_CONFLICT);
                    return false;
                }
            });
            var automatic = pool.submit(() -> {
                ready.countDown();
                await(start);
                return serving.reconcileConversions();
            });
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            boolean won = explicit.get(10, TimeUnit.SECONDS);
            automatic.get(10, TimeUnit.SECONDS);
            assertSelected(bid, a, 25_000_000_000L, CLICK.plusSeconds(1));
            if (won) {
                assertThat(serving.collectEvent(request).duplicate()).isTrue();
            } else {
                assertConflict(request);
            }
        }
    }

    @Test
    @Timeout(30)
    void lockTimeoutRollsBackAndRetryInAnotherTransactionSucceeds() throws Exception {
        Bid bid = fixture.charged(listing, CLICK);
        Purchase a = fixture.first(listing, bid);
        AdRequest.Event request = bid.conversion(a.id(), CLICK.plusSeconds(3));
        try (var pool = Executors.newSingleThreadExecutor()) {
            CountDownLatch locked = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            var blocker = pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
                jdbc.queryForObject("SELECT bid_id FROM ad_bid_reservation WHERE bid_id = ? FOR UPDATE",
                        UUID.class, bid.id());
                locked.countDown();
                await(release);
            }));
            try {
                assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
                    jdbc.execute("SET LOCAL lock_timeout = '500ms'");
                    serving.collectEvent(request);
                })).isInstanceOf(DataAccessException.class);
                assertThat(countConversions(bid)).isZero();
            } finally {
                release.countDown();
            }
            blocker.get(10, TimeUnit.SECONDS);
        }
        serving.collectEvent(request);
        assertSelected(bid, a, 25_000_000_000L, CLICK.plusSeconds(1));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void secondItemFailureRollsBackEventAndFirstItemBeforeFreshRetry(boolean explicit) {
        Bid bid = fixture.charged(listing, CLICK);
        Purchase a = fixture.first(listing, bid);
        AdRequest.Event request = bid.conversion(a.id(), CLICK.plusSeconds(3));
        String eventId = explicit ? request.eventId() : "order-paid:" + bid.id();
        jdbc.execute("""
                CREATE FUNCTION ad_fail_second_item() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                  IF EXISTS (SELECT 1 FROM ad_conversion_item
                             WHERE conversion_event_id = NEW.conversion_event_id) THEN
                    RAISE EXCEPTION 'synthetic second line' USING ERRCODE = '23514';
                  END IF;
                  RETURN NEW;
                END;
                $$
                """);
        try {
            jdbc.execute("""
                    CREATE TRIGGER ad_fail_second BEFORE INSERT ON ad_conversion_item
                    FOR EACH ROW WHEN (NEW.conversion_event_id = '%s')
                    EXECUTE FUNCTION ad_fail_second_item()
                    """.formatted(eventId));
            if (explicit) {
                assertThatThrownBy(() -> serving.collectEvent(request))
                        .isInstanceOf(DataAccessException.class).hasStackTraceContaining("synthetic second line");
            } else {
                Instant laterClick = CLICK.plusMillis(500);
                Bid later = fixture.charged(listing, laterClick);
                Purchase eligible = fixture.other(listing, later);
                serving.reconcileConversions();
                assertSelected(later, eligible, 7_000_000_000L, CLICK.plusSeconds(2));
            }
            assertThat(countConversions(bid)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM ad_conversion_item WHERE conversion_event_id = ?",
                    Long.class, eventId)).isZero();
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS ad_fail_second ON ad_conversion_item");
            jdbc.execute("DROP FUNCTION ad_fail_second_item()");
        }
        if (explicit) serving.collectEvent(request);
        else serving.reconcileConversions();
        assertSelected(bid, a, 25_000_000_000L, CLICK.plusSeconds(1));
    }

    @Test
    void replaySurvivesRestartAndPauseWithoutReselectingLateOrder() throws Exception {
        Bid bid = fixture.charged(listing, CLICK);
        Purchase b = fixture.other(listing, bid);
        AdRequest.Event original = bid.conversion(b.id(), null);
        serving.collectEvent(original);
        Purchase late = fixture.first(listing, bid);
        assertThat(serving.collectEvent(original).duplicate()).isTrue();
        assertConflict(bid.conversion(late.id(), null));
        assertConflict(bid.conversion(b.id(), NOW));
        Instant oldClick = CLICK.minusSeconds(8 * 86400);
        Bid pausedBid = fixture.charged(listing, oldClick);
        Purchase pausedOrder = fixture.purchase(listing, pausedBid.token(), UUID.randomUUID(),
                oldClick.plusSeconds(1), true, 0);
        Bid expired = fixture.charged(listing, oldClick);
        try (var paused = AdAttributionFixture.application(DB, "pause")) {
            AdServingService service = paused.getBean(AdServingService.class);
            assertThat(service.collectEvent(original).duplicate()).isTrue();
            MockMvc pausedHttp = MockMvcBuilders.webAppContextSetup((WebApplicationContext) paused).build();
            pausedHttp.perform(post("/api/ad/events").contentType(MediaType.APPLICATION_JSON)
                            .content(json(pausedBid.conversion(pausedOrder.id(), oldClick.plusSeconds(2)))))
                    .andExpect(status().isServiceUnavailable()).andExpect(header().exists("Retry-After"))
                    .andExpect(jsonPath("$.code").value("AD_ATTRIBUTION_PAUSED"));
            assertThat(service.reconcileConversions()).isZero();
            assertThat(closed(expired)).isFalse();
            assertThat(countConversions(pausedBid)).isZero();
        }
        try (var restarted = AdAttributionFixture.application(DB, "single-order")) {
            AdServingService service = restarted.getBean(AdServingService.class);
            assertThat(service.collectEvent(original).duplicate()).isTrue();
            service.reconcileConversions();
            assertSelected(pausedBid, pausedOrder, 25_000_000_000L, oldClick.plusSeconds(1));
            assertThat(closed(expired)).isTrue();
            assertSelected(bid, b, 7_000_000_000L, CLICK.plusSeconds(2));
        }
    }

    @Test
    void historicalSnapshotsAreClassifiedWithoutRewritingOriginalsOrGuessingOrderOwnership() {
        Map<AdAttributionCheck, Long> before = serving.auditConversionAttribution();
        for (AdAttributionCheck reason : List.of(AdAttributionCheck.NO_ITEMS, AdAttributionCheck.NO_SOURCE,
                AdAttributionCheck.MIXED, AdAttributionCheck.VALUE_MISMATCH)) {
            Bid bid = fixture.charged(listing, CLICK);
            Purchase a = fixture.first(listing, bid);
            Purchase b = fixture.other(listing, bid);
            String id = "old:" + bid.id();
            jdbc.update("""
                    INSERT INTO ad_event(event_id, event_type, bid_id, occurred_at, received_at, payload_hash,
                                         order_id, value_micros)
                    VALUES (?, 'CONVERSION', ?, ?, ?, repeat('0', 64), ?, ?)
                    """, id, bid.id(), Timestamp.from(CLICK), Timestamp.from(NOW), a.id(),
                    reason == AdAttributionCheck.MIXED ? 32_000_000_000L : 25_000_000_000L);
            if (reason != AdAttributionCheck.NO_ITEMS) {
                snapshot(id, a.first(), 20_000_000_000L);
                snapshot(id, a.second(), reason == AdAttributionCheck.VALUE_MISMATCH ? 1 : 5_000_000_000L);
                if (reason == AdAttributionCheck.MIXED) snapshot(id, b.first(), 7_000_000_000L);
                if (reason == AdAttributionCheck.NO_SOURCE) snapshot(id, UUID.randomUUID(), 7_000_000_000L);
            }
            insertRefund(jdbc, a.id(), listing.seller(), a.first(), UUID.randomUUID(), 10_000, "COMPLETED");
            serving.reconcileConversionAdjustments();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM ad_conversion_adjustment WHERE bid_id = ?",
                    Long.class, bid.id())).isZero();
            assertThat(serving.auditConversionAttribution().get(reason)).isEqualTo(before.get(reason) + 1);
            if (reason == AdAttributionCheck.NO_ITEMS) {
                assertThat(jdbc.queryForObject("SELECT count(*) FROM ad_conversion_item WHERE conversion_event_id = ?",
                        Long.class, id)).isZero();
            }
        }
    }

    @Test
    void closeDoesNotChangeWhenAnotherOrderArrivesOrSelectedOrderIsRefunded() {
        Instant oldClick = CLICK.minusSeconds(60);
        Instant selectedPaidAt = oldClick.plusSeconds(1);
        Bid bid = fixture.charged(listing, oldClick);
        Purchase a = fixture.purchase(listing, bid.token(), UUID.randomUUID(), selectedPaidAt, true, 0);
        serving.reconcileConversions();
        LocalDate day = LocalDate.ofInstant(oldClick, ZoneOffset.UTC);
        assertThat(serving.captureConversionDailySnapshot(day)).isPositive();
        Map<String, Object> before = snapshotFor(day);
        fixture.other(listing, bid);
        insertRefund(jdbc, a.id(), listing.seller(), a.first(), UUID.randomUUID(), 10_000, "COMPLETED");
        serving.reconcileConversions();
        serving.reconcileConversionAdjustments();
        serving.captureConversionDailySnapshot(day);
        assertThat(snapshotFor(day)).isEqualTo(before);
        assertThat(stats(selectedPaidAt).conversionValueMicros()).isEqualTo(25_000_000_000L);
        LocalDate nextDay = day.plusDays(1);
        assertThat(campaigns.listStats(listing.seller(), listing.campaign(), nextDay, nextDay)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT sum(delta_value_micros) FROM ad_conversion_adjustment WHERE bid_id = ?",
                Long.class, bid.id())).isEqualTo(-10_000_000_000L);
    }

    private Map<String, Object> snapshotFor(LocalDate day) {
        return jdbc.queryForMap("""
                SELECT * FROM ad_conversion_daily_snapshot WHERE campaign_id = ? AND snapshot_date = ?
                """, listing.campaign(), day);
    }

    private void snapshot(String event, UUID item, long value) {
        jdbc.update("INSERT INTO ad_conversion_item(conversion_event_id, order_item_id, value_micros) VALUES (?, ?, ?)",
                event, item, value);
    }

    private static String json(AdRequest.Event event) {
        return """
                {"eventId":"%s","type":"CONVERSION","bidId":"%s","occurredAt":"%s","orderId":"%s"}"""
                .formatted(event.eventId(), event.bidId(), event.occurredAt(), event.orderId());
    }

    private void awaitDatabaseWait() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < deadline) {
            if (Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM pg_stat_activity
                        WHERE datname = current_database() AND wait_event_type = 'Lock'
                          AND cardinality(pg_blocking_pids(pid)) > 0
                          AND query LIKE '%ad_bid_reservation%FOR UPDATE%')
                    """, Boolean.class))) return;
        }
        throw new AssertionError("Reservation lock wait not observed");
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(15, TimeUnit.SECONDS)) throw new AssertionError("Barrier timed out");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        }
    }

    private void assertConflict(AdRequest.Event request) {
        assertThatThrownBy(() -> serving.collectEvent(request)).isInstanceOfSatisfying(
                AdException.class, failure -> assertThat(failure.code()).isEqualTo(AdException.Code.EVENT_CONFLICT));
    }

    private long countConversions(Bid bid) {
        return jdbc.queryForObject("SELECT count(*) FROM ad_event WHERE bid_id = ? AND event_type = 'CONVERSION'",
                Long.class, bid.id());
    }

    private boolean closed(Bid bid) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT conversion_closed_at IS NOT NULL FROM ad_bid_reservation WHERE bid_id = ?",
                Boolean.class, bid.id()));
    }

    private void assertStatsResponse(UUID account, long value) throws Exception {
        String date = LocalDate.ofInstant(CLICK, ZoneOffset.UTC).toString();
        http.perform(get("/api/sellers/{sellerId}/ad-campaigns/{campaignId}/stats",
                        listing.seller(), listing.campaign()).param("from", date).param("to", date)
                        .with(jwt().jwt(token -> token.subject(account.toString()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].conversions").value(1))
                .andExpect(jsonPath("$[0].spendMicros").value(1_000_000))
                .andExpect(jsonPath("$[0].conversionValueMicros").value(value));
    }

    private AdResponse.Stats stats(Instant event) {
        LocalDate day = LocalDate.ofInstant(event, ZoneOffset.UTC);
        return campaigns.listStats(listing.seller(), listing.campaign(), day, day).getFirst();
    }

    private void assertSelected(Bid bid, Purchase expected, long micros, Instant at) {
        assertThat(countConversions(bid)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ad_billing_ledger WHERE bid_id = ?",
                Long.class, bid.id())).isEqualTo(1L);
        var row = jdbc.queryForMap("""
                SELECT order_id, value_micros, occurred_at FROM ad_event
                WHERE bid_id = ? AND event_type = 'CONVERSION'
                """, bid.id());
        assertThat(row).containsEntry("order_id", expected.id()).containsEntry("value_micros", micros);
        assertThat(((Timestamp) row.get("occurred_at")).toInstant()).isEqualTo(at);
        var actual = jdbc.queryForList("""
                SELECT i.order_item_id FROM ad_conversion_item i
                JOIN ad_event e ON e.event_id = i.conversion_event_id WHERE e.bid_id = ?
                """, UUID.class, bid.id());
        if (expected.second() == null) {
            assertThat(actual).containsExactly(expected.first());
        } else {
            assertThat(actual).containsExactlyInAnyOrder(expected.first(), expected.second());
        }
        assertThat(jdbc.queryForObject("""
                SELECT sum(i.value_micros) FROM ad_conversion_item i
                JOIN ad_event e ON e.event_id = i.conversion_event_id WHERE e.bid_id = ?
                """, Long.class, bid.id())).isEqualTo(micros);
    }
}
