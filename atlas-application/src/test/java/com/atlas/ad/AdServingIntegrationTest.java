package com.atlas.ad;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.atlas.ad.dto.request.AdRequest;
import com.atlas.ad.dto.response.AdResponse;
import com.atlas.ad.service.AdCampaignService;
import com.atlas.ad.service.AdServingService;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@Testcontainers
@SpringBootTest(properties = {
        "atlas.ad.reservation-ttl-millis=150",
        "atlas.scheduling.enabled=false"
})
@AutoConfigureMockMvc
class AdServingIntegrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.6")
            .withDatabaseName("atlas")
            .withUsername("atlas")
            .withPassword("atlas");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("spring.datasource.hikari.maximum-pool-size", () -> "32");
    }

    @Autowired private AdCampaignService campaigns;
    @Autowired private AdServingService serving;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mockMvc;

    private UUID createCampaign(UUID sellerId, long dailyBudgetWon) {
        Instant startsAt = Instant.now().minus(Duration.ofMinutes(1));
        AdResponse.Campaign campaign = campaigns.createCampaign(sellerId, new AdRequest.CreateCampaign(
                "sponsored", dailyBudgetWon, "1000", startsAt, startsAt.plus(Duration.ofDays(30)),
                List.of(sellerId.toString()), List.of(300), List.of(250)));
        campaigns.createCreative(sellerId, UUID.fromString(campaign.campaignId()), new AdRequest.CreateCreative(
                "hero", "Best product", "https://img.example/ad.png", "SKU-1", 300, 250));
        campaigns.activateCampaign(sellerId, UUID.fromString(campaign.campaignId()));
        return UUID.fromString(campaign.campaignId());
    }

    private AdRequest.OpenRtbBid bidRequest(UUID sellerId, String requestId) {
        return new AdRequest.OpenRtbBid(requestId,
                List.of(new AdRequest.OpenRtbBid.Imp("imp-1",
                        new AdRequest.OpenRtbBid.Banner(300, 250), new BigDecimal("1"), "KRW")),
                new AdRequest.OpenRtbBid.Site(sellerId.toString(), "shop.example"), 50, List.of("KRW"));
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
        UUID sellerId = UUID.randomUUID();
        UUID campaignId = createCampaign(sellerId, 2);
        AdResponse.OpenRtbBid first = serving.bid(bidRequest(sellerId, "req-1"));
        AdResponse.OpenRtbBid second = serving.bid(bidRequest(sellerId, "req-2"));
        assertThat(first).isNotNull();
        assertThat(second).isNotNull();
        assertThat(serving.bid(bidRequest(sellerId, "req-3"))).isNull();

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
    void expiringWonReservationReleasesReservedBudget() throws Exception {
        UUID sellerId = UUID.randomUUID();
        UUID campaignId = createCampaign(sellerId, 1);
        AdResponse.OpenRtbBid response = serving.bid(bidRequest(sellerId, "req-expire"));
        String bidId = response.seatbid().getFirst().bid().getFirst().id();
        serving.applyAuctionResults(new AdRequest.AuctionResults(
                List.of(new AdRequest.AuctionResults.Result(bidId, "WON"))));
        Thread.sleep(200);
        assertThat(serving.expireDue()).isEqualTo(1);
        AdResponse.Reconciliation reconciliation = campaigns.reconcile(sellerId, campaignId);
        assertThat(reconciliation.reservedMicros()).isZero();
        assertThat(reconciliation.matched()).isTrue();
        // 만료 뒤 늦은 노출은 과금하지 않는다.
        AdResponse.EventResult late = serving.collectEvent(
                new AdRequest.Event("late-imp", "IMPRESSION", bidId, Instant.now()));
        assertThat(late.charged()).isFalse();
    }

    @Test
    void concurrentBidsNeverExceedDailyBudget() throws Exception {
        UUID sellerId = UUID.randomUUID();
        UUID campaignId = createCampaign(sellerId, 10);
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
        // 예약 단위가 1원이고 예산이 10원이므로 성공한 입찰은 정확히 10건이다.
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
