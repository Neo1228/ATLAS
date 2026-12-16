package com.atlas.ad;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.ad.dto.response.AdResponse.CloseReport;
import com.atlas.ad.dto.response.AdResponse.CloseStage;
import com.atlas.ad.model.AdCloseState.Reason;
import com.atlas.ad.repository.AdCloseRepository;
import com.atlas.support.SharedPostgresContainer;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.postgresql.PostgreSQLContainer;

class AdDailyCloseRecoveryTest extends AdCloseFixture {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        bind(registry, POSTGRES);
    }

    @Autowired AdCloseRepository repository;

    @Test
    void recoversThreeDaysBehindAlreadySealedLatestDayAndOnlyDefersKnownFailure() {
        LocalDate last = START.plusDays(2);
        LocalDate middle = START.plusDays(1);
        Campaign a = campaign(START.minusDays(1), 4);
        Campaign b = campaign(START, 3);
        Campaign c = campaign(START, 3);
        clock.set(midnight(last.plusDays(1)));
        assertThat(serving.captureConversionDailySnapshot(START.minusDays(1))).isZero();
        assertThat(serving.captureConversionDailySnapshot(last)).isEqualTo(3);
        CloseReport partial = new CloseReport(List.of(new CloseStage("adjustment", a.campaign(), middle, middle,
                1, 0, 1, 0, Reason.ADJUSTMENT_FAILED)));
        assertThat(dailyClose.closeDueThrough(last, partial)).isEqualTo(5);
        assertThat(state(a, middle)).isEqualTo("WAITING");
        assertThat(jdbc.queryForObject("""
                SELECT first_due_at FROM ad_close_day WHERE campaign_id = ? AND snapshot_date = ?
                """, Timestamp.class, a.campaign(), START).toInstant()).isEqualTo(midnight(middle));
        clock.set(clock.instant().plusSeconds(30));
        assertThat(dailyClose.closeDueThrough(last, new CloseReport(List.of()))).isOne();
        for (Campaign owner : List.of(a, b, c)) {
            for (LocalDate day : List.of(START, middle, last)) {
                assertThat(state(owner, day)).isEqualTo("SEALED");
                assertThat(count("ad_conversion_daily_snapshot", owner, day)).isOne();
                assertThat(net(owner, day)).isZero();
            }
        }
        assertThat(dailyClose.resumeClose(a.campaign(), middle, 2)).isFalse();
        assertThat(repository.discover(START, last, 604_800_000, 100)).isEmpty();
    }

    @Test
    void missingConversionRetriesThenOnlyReviewedGenerationResumes() {
        LocalDate day = START.plusDays(20);
        Campaign a = campaign(day, 1);
        Sale paid = sale(a, midnight(day).plusSeconds(5), 10_000, 2, false);
        for (int attempt = 1; attempt <= 5; attempt++) {
            assertThat(serving.captureConversionDailySnapshot(day)).isZero();
            assertThat(state(a, day)).isEqualTo(attempt == 5 ? "REVIEW" : "WAITING");
            clock.set(clock.instant().plusSeconds(30L << (attempt - 1)));
        }
        assertThat(count("ad_conversion_daily_snapshot", a, day)).isZero();
        convert(paid);
        assertThat(serving.captureConversionDailySnapshot(day)).isZero();
        assertThat(dailyClose.resumeClose(a.campaign(), day, 4)).isFalse();
        assertThat(dailyClose.resumeClose(a.campaign(), day, 5)).isTrue();
        assertThat(dailyClose.resumeClose(a.campaign(), day, 5)).isFalse();
        assertThat(serving.captureConversionDailySnapshot(day)).isOne();
        assertThat(net(a, day)).isEqualTo(paid.gross());
    }

    @Test
    void distinguishesClosedEligibleClickPartialItemsAndSameSumWrongReceipt() {
        LocalDate day = START.plusDays(40);
        Campaign closed = campaign(day, 1);
        Sale late = sale(closed, midnight(day).plusSeconds(10), 7_000, 1, false);
        jdbc.update("UPDATE ad_bid_reservation SET conversion_closed_at = now() WHERE bid_id = ?", late.bid());
        Campaign partial = campaign(day, 1);
        Sale invalid = sale(partial, midnight(day).plusSeconds(10), 10_000, 2, true);
        jdbc.update("UPDATE ad_conversion_item SET order_item_id = ? WHERE conversion_event_id = ?",
                UUID.randomUUID(), invalid.event());
        Campaign receipt = campaign(day, 1);
        Sale wrong = sale(receipt, midnight(day).plusSeconds(10), 10_000, 2, true);
        refund(wrong, "COMPLETED");
        adjustment(wrong, UUID.randomUUID());
        assertThat(serving.captureConversionDailySnapshot(day)).isZero();
        for (Campaign owner : List.of(closed, partial, receipt)) {
            assertThat(state(owner, day)).isEqualTo("REVIEW");
            assertThat(count("ad_conversion_daily_snapshot", owner, day)).isZero();
        }
        assertThat(jdbc.queryForList("SELECT last_reason FROM ad_close_day WHERE snapshot_date = ?", String.class, day))
                .containsExactlyInAnyOrder("CLOSED_CLICK", "ITEM_MISMATCH", "ADJUSTMENT_MISMATCH");
    }

    @Test
    void doesNotTreatLegacyRowsAsProvenOrReconstructHistoryFromCurrentSources() {
        LocalDate day = START.plusDays(60);
        Campaign a = campaign(day, 1);
        jdbc.update("""
                INSERT INTO ad_conversion_daily_snapshot(campaign_id, snapshot_date, original_value_micros,
                    adjustment_value_micros, net_value_micros, conversion_count, captured_at)
                VALUES (?, ?, 100, -10, 90, 1, now())
                """, a.campaign(), day);
        assertThat(serving.captureConversionDailySnapshot(day)).isZero();
        assertThat(serving.captureConversionDailySnapshot(day)).isZero();
        assertThat(net(a, day)).isEqualTo(90);
        assertThat(state(a, day)).isEqualTo("LEGACY_REVIEW");
        assertThat(dailyClose.resumeClose(a.campaign(), day, 1)).isFalse();
        assertThat(jdbc.queryForList("SELECT difference_kind FROM ad_close_difference WHERE campaign_id = ?",
                String.class, a.campaign())).containsExactly("UNKNOWN_BASELINE");
    }

    @Test
    void lateConversionAndChangedOrMissingItemAreRecordedOnceWithoutRewritingTheZeroClose() {
        LocalDate day = START.plusDays(80);
        Campaign a = campaign(day, 1);
        assertThat(serving.captureConversionDailySnapshot(day)).isOne();
        Sale sale = sale(a, midnight(day).plusSeconds(5), 7_000, 1, true);
        auditAfterCycle(day);
        auditAfterCycle(day);
        assertThat(count("ad_close_difference", a, day)).isEqualTo(2);
        assertThat(net(a, day)).isZero();
        assertThat(campaigns.listStats(a.seller(), a.campaign(), day, day).getFirst().conversions()).isZero();

        Campaign b = campaign(day, 1);
        Sale original = sale(b, sale.at(), 7_000, 1, true);
        assertThat(serving.captureConversionDailySnapshot(day)).isOne();
        jdbc.update("UPDATE ad_conversion_item SET value_micros = value_micros + 1 WHERE conversion_event_id = ?",
                original.event());
        auditAfterCycle(day);
        jdbc.update("DELETE FROM ad_conversion_item WHERE conversion_event_id = ?", original.event());
        auditAfterCycle(day);
        auditAfterCycle(day);
        assertThat(jdbc.queryForList("SELECT difference_kind FROM ad_close_difference WHERE campaign_id = ?",
                String.class, b.campaign())).containsExactlyInAnyOrder("AMOUNT", "REMOVED");
        assertThat(net(b, day)).isEqualTo(original.gross());
    }

    @Test
    void onlyCompletedRefundsCountAndFullyRetractedDaysRemainVisible() {
        LocalDate day = START.plusDays(100);
        Campaign a = campaign(day, 1);
        Sale sale = sale(a, midnight(day).plusSeconds(5), 7_000, 1, true);
        UUID approved = refund(sale, "COMPLETED");
        adjustment(sale, approved);
        Campaign b = campaign(day, 1);
        Sale pending = sale(b, sale.at(), 10_000, 3, true);
        refund(pending, "PENDING");
        refund(pending, "UNKNOWN");
        refund(pending, "FAILED");
        assertThat(serving.captureConversionDailySnapshot(day)).isEqualTo(2);
        assertThat(net(a, day)).isZero();
        assertThat(campaigns.listStats(a.seller(), a.campaign(), day, day).getFirst().conversions()).isZero();
        assertThat(net(b, day)).isEqualTo(pending.gross());
    }

    @Test
    void lockTimeoutAbortsOnlyThisDayAndUsesNewTransactionForRetry() throws Exception {
        LocalDate day = START.plusDays(120);
        Campaign a = campaign(day, 1);
        sale(a, midnight(day).plusSeconds(5), 7_000, 1, true);
        CountDownLatch ready = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var holder = pool.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                jdbc.execute("LOCK TABLE ad_conversion_item IN ACCESS EXCLUSIVE MODE");
                ready.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("release missing");
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(failure);
                }
            }));
            try {
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(serving.captureConversionDailySnapshot(day)).isZero();
                assertThat(state(a, day)).isEqualTo("WAITING");
                assertThat(jdbc.queryForObject("SELECT last_reason FROM ad_close_day WHERE campaign_id = ?",
                        String.class, a.campaign())).isEqualTo("TIMEOUT");
            } finally {
                release.countDown();
            }
            holder.get(10, TimeUnit.SECONDS);
        }
        clock.set(clock.instant().plusSeconds(30));
        assertThat(serving.captureConversionDailySnapshot(day)).isOne();
    }

    private void auditAfterCycle(LocalDate day) {
        clock.set(clock.instant().plusSeconds(301));
        assertThat(serving.captureConversionDailySnapshot(day)).isZero();
    }

    private void adjustment(Sale sale, UUID refund) {
        jdbc.update("""
                INSERT INTO ad_conversion_adjustment(conversion_event_id, bid_id, adjustment_type, reason,
                    delta_value_micros, adjustment_key, source_type, source_id, occurred_at)
                VALUES (?, ?, 'RETRACT', 'REFUND', ?, ?, 'ORDER_REFUND', ?, now())
                """, sale.event(), sale.bid(), -sale.unitWon() * 1_000_000L, "key-" + refund,
                refund + ":" + sale.item());
    }
}
