package com.atlas.ad;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

import com.atlas.ad.exception.AdException;
import com.atlas.ad.persistence.projection.AdCloseRows.Day;
import com.atlas.ad.repository.AdCloseRepository;
import com.atlas.support.SharedPostgresContainer;
import java.time.Instant;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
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
}
