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
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(properties = {
        "atlas.ad.attribution-mode=single-order", "atlas.ad.conversion-batch-size=10",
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
    }

    @Autowired private ApplicationContext context;
    @Autowired private AdServingService serving;
    @Autowired private AdCampaignService campaigns;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc http;
    private AdAttributionFixture fixture;
    private Listing listing;

    @BeforeEach
    void setUp() {
        fixture = new AdAttributionFixture(context);
        listing = fixture.listing();
    }

    @Test
    void oneOrderAndOnlyItsRefundAndLossReceiptsDriveRoas() throws Exception {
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
        http.perform(post("/api/ad/events").contentType(MediaType.APPLICATION_JSON).content(json(right)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.duplicate").value(false));
        http.perform(post("/api/ad/events").contentType(MediaType.APPLICATION_JSON).content(json(right)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.duplicate").value(true));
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
    void noMatchingFirstPageCannotHideTheNextEligibleBid() {
        for (int index = 0; index < 12; index++) fixture.charged(listing, CLICK.minusSeconds(20));
        Bid bid = fixture.charged(listing, CLICK.plusSeconds(1));
        Purchase a = fixture.first(listing, bid);
        serving.reconcileConversions();
        assertSelected(bid, a, 25_000_000_000L, CLICK.plusSeconds(1));
    }



    @Test
    void secondItemFailureRollsBackEventAndFirstItemBeforeFreshRetry() {
        Bid bid = fixture.charged(listing, CLICK);
        Purchase a = fixture.first(listing, bid);
        AdRequest.Event request = bid.conversion(a.id(), CLICK.plusSeconds(3));
        String eventId = request.eventId();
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
            assertThatThrownBy(() -> serving.collectEvent(request))
                    .isInstanceOf(DataAccessException.class).hasStackTraceContaining("synthetic second line");
            assertThat(countConversions(bid)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM ad_conversion_item WHERE conversion_event_id = ?",
                    Long.class, eventId)).isZero();
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS ad_fail_second ON ad_conversion_item");
            jdbc.execute("DROP FUNCTION ad_fail_second_item()");
        }
        serving.collectEvent(request);
        assertSelected(bid, a, 25_000_000_000L, CLICK.plusSeconds(1));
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
