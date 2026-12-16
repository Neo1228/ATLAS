package com.atlas.ad;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

import com.atlas.ad.dto.response.AdResponse.CloseReport;
import com.atlas.ad.exception.AdException;
import com.atlas.ad.model.AdCloseState.Reason;
import com.atlas.ad.persistence.projection.AdCloseRows.Day;
import com.atlas.ad.persistence.projection.AdCloseRows.Observation;
import com.atlas.ad.repository.AdCloseRepository;
import com.atlas.ad.repository.AdConversionAdjustmentRepository;
import com.atlas.ad.repository.AdEventRepository;
import com.atlas.order.repository.OrderAttributionRepository;
import com.atlas.payment.repository.PaymentProviderAdjustmentRepository;
import com.atlas.support.SharedPostgresContainer;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.postgresql.PostgreSQLContainer;

class AdDailyCloseIntegrationTest extends AdCloseFixture {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        bind(registry, POSTGRES);
    }

    @MockitoSpyBean AdCloseRepository close;
    @MockitoSpyBean AdConversionAdjustmentRepository adjustments;
    @MockitoSpyBean AdEventRepository events;
    @MockitoSpyBean OrderAttributionRepository orders;
    @MockitoSpyBean PaymentProviderAdjustmentRepository payments;

    @Test
    void sourceProofUsesOneBackendAndSnapshotDespiteRefundCommitAndSecondWorker() throws Exception {
        LocalDate day = START;
        Campaign a = campaign(day, 1);
        Sale sale = sale(a, midnight(day).plusSeconds(10), 10_000, 2, true);
        Day key = new Day(a.campaign(), day);
        CountDownLatch atSave = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<Observation> ownerReads = new CopyOnWriteArrayList<>();
        doAnswer(call -> {
            ownerReads.add(close.observe());
            return call.callRealMethod();
        }).when(orders).findPaidByOrderId(sale.order());
        doAnswer(call -> {
            ownerReads.add(close.observe());
            return call.callRealMethod();
        }).when(payments).findPostedLosses(any(), any());
        doAnswer(call -> {
            ownerReads.add(close.observe());
            atSave.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("missing barrier");
            return call.callRealMethod();
        }).when(close).saveFacts(eq(key), any());

        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> serving.captureConversionDailySnapshot(day));
            try {
                assertThat(atSave.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(count("ad_conversion_daily_snapshot", a, day)).isZero();
                var other = pool.submit(() -> serving.captureConversionDailySnapshot(day));
                assertThat(other.get(5, TimeUnit.SECONDS)).isZero();
                // S보다 이른 요청 시각이어도 별도 연결에서 지금 완료한 환불은 S의 원천에 없다.
                refund(sale, "COMPLETED");
            } finally {
                release.countDown();
            }
            assertThat(first.get(10, TimeUnit.SECONDS)).isOne();
        }
        assertThat(ownerReads).hasSizeGreaterThanOrEqualTo(4);
        Observation boundary = ownerReads.getFirst();
        // 최초 마감 뒤 재점검은 새 트랜잭션이다. 최초 saveFacts까지의 관측만 비교한다.
        assertThat(ownerReads.subList(0, 4)).allMatch(read -> read.backend() == boundary.backend()
                && read.snapshot().equals(boundary.snapshot()));
        assertThat(jdbc.queryForObject("SELECT input_snapshot FROM ad_close_day WHERE campaign_id = ? AND snapshot_date = ?",
                String.class, a.campaign(), day)).isEqualTo(boundary.snapshot());
        assertThat(state(a, day)).isEqualTo("SEALED");
        assertThat(net(a, day)).isEqualTo(20_000_000_000L);
        assertThat(count("ad_close_fact", a, day)).isEqualTo(2);
        assertThat(count("ad_close_difference", a, day)).isZero();

        serving.reconcileConversionAdjustments();
        assertThat(serving.captureConversionDailySnapshot(day)).isZero();
        clock.set(clock.instant().plusSeconds(301));
        assertThat(serving.captureConversionDailySnapshot(day)).isZero();
        assertThat(count("ad_close_difference", a, day)).isOne();
        assertThat(jdbc.queryForObject("SELECT current_micros FROM ad_close_difference WHERE campaign_id = ?",
                Long.class, a.campaign())).isEqualTo(-10_000_000_000L);
        assertThat(net(a, day)).isEqualTo(sale.gross());
        assertThatThrownBy(() -> jdbc.update("DELETE FROM ad_close_fact WHERE campaign_id = ?", a.campaign()))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE ad_close_day SET attempts = 1 WHERE campaign_id = ?", a.campaign()))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO ad_close_fact VALUES (?, ?, 'extra', 'ORIGINAL', 'extra', 1)
                """, a.campaign(), day)).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM ad_close_difference WHERE campaign_id = ?", a.campaign()))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void failedFactWriteRollsBackSnapshotAndOtherCampaignStillSeals() {
        LocalDate day = START.plusDays(10);
        Campaign a = campaign(day, 1);
        Campaign b = campaign(day, 1);
        sale(a, midnight(day).plusSeconds(60), 10_000, 2, true);
        sale(b, midnight(day).plusSeconds(61), 7_000, 1, true);
        AtomicBoolean failOnce = new AtomicBoolean(true);
        doAnswer(call -> {
            call.callRealMethod();
            if (failOnce.getAndSet(false)) throw new IllegalStateException("fault after evidence batch");
            return null;
        }).when(close).saveFacts(eq(new Day(a.campaign(), day)), any());
        assertThat(serving.captureConversionDailySnapshot(day)).isOne();
        assertThat(state(a, day)).isEqualTo("WAITING");
        assertThat(count("ad_close_fact", a, day)).isZero();
        assertThat(count("ad_conversion_daily_snapshot", a, day)).isZero();
        assertThat(net(b, day)).isEqualTo(7_000_000_000L);
        clock.set(clock.instant().plusSeconds(29));
        assertThat(serving.captureConversionDailySnapshot(day)).isZero();
        clock.set(clock.instant().plusSeconds(1));
        assertThat(serving.captureConversionDailySnapshot(day)).isOne();
        assertThat(net(a, day)).isEqualTo(20_000_000_000L);
    }

    @Test
    void adjustmentFailureIsScopedAndZeroInsertCountDoesNotAuthorizeASeal() {
        LocalDate day = START.plusDays(20);
        Campaign a = campaign(day, 1);
        Campaign b = campaign(day, 1);
        Sale sale = sale(a, midnight(day).plusSeconds(10), 10_000, 2, true);
        sale(b, midnight(day).plusSeconds(60), 7_000, 1, true);
        refund(sale, "COMPLETED");
        List<String> hints = committedAuditHints();
        doThrow(new IllegalStateException("one loss failed")).doCallRealMethod().when(adjustments)
                .insertAdjustment(eq(sale.event()), any(), any(), any(), anyLong(), any(), any(), any(), any());
        CloseReport report = serving.reconcileForClose();
        assertThat(report.globalFailure()).isFalse();
        assertThat(report.stages()).anyMatch(entry -> a.campaign().equals(entry.campaignId())
                && day.equals(entry.from()) && entry.failed() == 1 && entry.reason() == Reason.ADJUSTMENT_FAILED);
        assertThat(hints).doesNotContain(sale.event());
        // 직접 진입점에서도 방금 실패한 출처를 재확인한다.
        assertThat(serving.captureConversionDailySnapshot(day)).isOne();
        assertThat(state(a, day)).isEqualTo("WAITING");
        assertThat(net(b, day)).isEqualTo(7_000_000_000L);
        serving.reconcileConversionAdjustments();
        assertThat(hints).contains(sale.event());
        clock.set(clock.instant().plusSeconds(30));
        assertThat(serving.captureConversionDailySnapshot(day)).isOne();
        assertThat(net(a, day)).isEqualTo(10_000_000_000L);
    }

    @Test
    void rolledBackConversionBlocksOnlyItsCampaignAndOnlyCommittedIdsReachAudit() {
        LocalDate day = START.plusDays(30);
        Campaign a = campaign(day, 1);
        Campaign b = campaign(day, 1);
        Sale first = sale(a, midnight(day).plusSeconds(1), 10_000, 2, false);
        Sale second = sale(b, midnight(day).plusSeconds(2), 7_000, 1, false);
        List<String> hints = committedAuditHints();
        doThrow(new IllegalStateException("second conversion")).doCallRealMethod().when(events)
                .insertEvent(any(), any(), eq(second.bid()), any(), any(), any(), any(), any());
        CloseReport failed = serving.reconcileForClose();
        assertThat(failed.globalFailure()).isFalse();
        assertThat(failed.stages()).anyMatch(row -> "conversion".equals(row.stage())
                && b.campaign().equals(row.campaignId()) && day.equals(row.from()) && row.failed() == 1
                && row.reason() == Reason.CONVERSION_FAILED);
        assertThat(hints).contains("order-paid:" + first.bid()).doesNotContain("order-paid:" + second.bid());
        dailyClose.closeDueThrough(day, failed);
        assertThat(state(a, day)).isEqualTo("SEALED");
        assertThat(net(a, day)).isEqualTo(20_000_000_000L);
        assertThat(state(b, day)).isEqualTo("WAITING");
        assertThat(count("ad_conversion_daily_snapshot", b, day)).isZero();

        assertThat(serving.reconcileForClose().globalFailure()).isFalse();
        assertThat(hints).contains("order-paid:" + second.bid());
        clock.set(clock.instant().plusSeconds(30));
        assertThat(serving.captureConversionDailySnapshot(day)).isOne();
        assertThat(net(b, day)).isEqualTo(7_000_000_000L);
    }

    @Test
    void enclosingTransactionCannotProduceAReportOfCommittedInputs() {
        LocalDate day = START.plusDays(31);
        Sale sale = sale(campaign(day, 1), midnight(day).plusSeconds(2), 7_000, 1, false);
        CloseReport blocked = new TransactionTemplate(transactions).execute(status -> serving.reconcileForClose());
        assertThat(blocked.globalFailure()).isTrue();
        assertThat(blocked.stages()).anyMatch(row -> row.reason() == Reason.TRANSACTION_FAILED);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM ad_event WHERE event_type = 'CONVERSION' AND bid_id = ?
                """, Integer.class, sale.bid())).isZero();
    }

    @Test
    void utcBoundariesAndEmptyDaysKeepTheReadContract() {
        LocalDate day = START.plusDays(40);
        Campaign owner = campaign(day, 1);
        Campaign empty = campaign(day, 1);
        Instant midnight = midnight(day);
        Instant tomorrow = midnight(day.plusDays(1));
        sale(owner, midnight.minusNanos(1_000), 100, 1, true);
        sale(owner, midnight, 1_000, 1, true);
        sale(owner, tomorrow.minusNanos(1_000), 2_000, 1, true);
        sale(owner, tomorrow, 3_000, 1, true);
        clock.set(tomorrow.minusNanos(1_000));
        assertThatThrownBy(() -> serving.captureConversionDailySnapshot(day)).isInstanceOf(AdException.class);
        assertThatThrownBy(() -> serving.captureConversionDailySnapshot(day.plusDays(1))).isInstanceOf(AdException.class);
        assertThatThrownBy(() -> serving.captureConversionDailySnapshot(null)).isInstanceOf(AdException.class);
        clock.set(tomorrow);
        assertThat(serving.captureConversionDailySnapshot(day)).isEqualTo(2);
        assertThat(net(owner, day)).isEqualTo(3_000_000_000L);
        assertThat(net(empty, day)).isZero();
        assertThat(campaigns.listStats(empty.seller(), empty.campaign(), day, day)).isEmpty();
        assertThat(count("ad_close_fact", owner, day)).isEqualTo(4);
        assertThat(count("ad_close_fact", empty, day)).isZero();
    }

    private List<String> committedAuditHints() {
        List<String> hints = new CopyOnWriteArrayList<>();
        doAnswer(call -> {
            List<String> eventIds = call.getArgument(0);
            hints.addAll(eventIds);
            return call.callRealMethod();
        }).when(close).requestAudit(any(), any());
        return hints;
    }
}
