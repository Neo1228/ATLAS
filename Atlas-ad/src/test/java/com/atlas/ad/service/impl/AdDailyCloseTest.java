package com.atlas.ad.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.atlas.ad.config.AdCloseProperties;
import com.atlas.ad.config.AdProperties;
import com.atlas.ad.dto.response.AdResponse.CloseReport;
import com.atlas.ad.dto.response.AdResponse.CloseStage;
import com.atlas.ad.model.AdCloseState.Kind;
import com.atlas.ad.model.AdCloseState.Reason;
import com.atlas.ad.persistence.projection.AdCloseRows.Day;
import com.atlas.ad.persistence.projection.AdCloseRows.Fact;
import com.atlas.ad.persistence.projection.AdCloseRows.Observation;
import com.atlas.ad.persistence.projection.AdCloseRows.Totals;
import com.atlas.ad.repository.AdBidRepository;
import com.atlas.ad.repository.AdCloseRepository;
import com.atlas.ad.repository.AdConversionAdjustmentRepository;
import com.atlas.ad.repository.AdStatsRepository;
import com.atlas.order.service.OrderService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class AdDailyCloseTest {
    private final LocalDate day = LocalDate.of(2026, 12, 1);

    @Test
    void pausedAndUnknownScopeNeverEnterDiscoveryAndShadowNeverWritesEvidence() {
        AdCloseRepository repository = mock(AdCloseRepository.class);
        AdStatsRepository stats = mock(AdStatsRepository.class);
        AdBidRepository bids = mock(AdBidRepository.class);
        PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        Clock clock = Clock.fixed(Instant.parse("2026-12-02T00:00:00Z"), ZoneOffset.UTC);
        AdDailyCloseServiceImpl attributionPaused = new AdDailyCloseServiceImpl(repository, stats, bids,
                mock(AdConversionAdjustmentRepository.class), mock(OrderService.class),
                new AdCloseProperties("guarded", day, 100, 20, 10), clock,
                new AdProperties(0, 0, 0, 0, 0, 0, 0, "pause"), new SimpleMeterRegistry(), transactions);
        assertThat(attributionPaused.captureConversionDailySnapshot(day)).isZero();
        assertThat(attributionPaused.closeDueThrough(day, new CloseReport(List.of()))).isZero();
        verifyNoInteractions(repository);
        for (String mode : List.of("paused", "guarded", "shadow")) {
            AdDailyCloseServiceImpl service = new AdDailyCloseServiceImpl(repository, stats, bids,
                    mock(AdConversionAdjustmentRepository.class), mock(OrderService.class),
                    new AdCloseProperties(mode, day, 100, 20, 10), clock,
                    new AdProperties(0, 0, 0, 0, 0, 0, 0, "legacy"), new SimpleMeterRegistry(), transactions);
            if ("guarded".equals(mode)) {
                CloseStage failed = new CloseStage("adjustment", null, null, null, 1, 0, 1, 0, Reason.ADJUSTMENT_FAILED);
                assertThat(service.closeDueThrough(day, new CloseReport(List.of(failed)))).isZero();
                verifyNoInteractions(repository);
            } else if ("paused".equals(mode)) {
                assertThat(service.captureConversionDailySnapshot(day)).isZero();
                verifyNoInteractions(repository);
            } else {
                Day key = new Day(UUID.randomUUID(), day);
                when(repository.discover(day, day, 604_800_000L, 100)).thenReturn(List.of(key));
                when(repository.observe()).thenReturn(new Observation(clock.instant(), "1:1:", 3));
                when(stats.dailyTotals(key)).thenReturn(new Totals(0, 0, 0, 0));
                assertThat(service.captureConversionDailySnapshot(day)).isZero();
                verify(bids).findCloseInputs(any(), any(), any(), anyLong());
                verify(repository, never()).register(any(), any());
                verify(stats, never()).captureDailySnapshot(any(), any(), any());
                verify(repository, never()).saveFacts(any(), any());
                verify(repository, never()).seal(any(), any(), anyInt(), any(), any(), any());
            }
        }
    }

    @Test
    void onlyApprovedGuardWithPositiveLimitsCanWrite() {
        assertThat(new AdCloseProperties("guarded", day, 100, 20, 10).guarded()).isTrue();
        assertThat(new AdCloseProperties("guarded", null, 100, 20, 10).guarded()).isFalse();
        assertThat(new AdCloseProperties("guarded", day, 100, 0, 10).guarded()).isFalse();
        assertThat(new AdCloseProperties("guarded", day, 100, 20, -1).guarded()).isFalse();
        for (String mode : List.of("paused", "shadow", "automatic")) {
            assertThat(new AdCloseProperties(mode, day, 100, 20, 10).guarded()).isFalse();
        }
    }

    @Test
    void clickFailureIncludesBothEndsAndNoOtherCampaign() {
        UUID id = UUID.randomUUID();
        CloseReport report = new CloseReport(List.of(new CloseStage("conversion", id, day, day.plusDays(7),
                1, 0, 1, 0, Reason.OVERFLOW)));
        assertThat(AdDailyCloseServiceImpl.blockingReason(report, new Day(id, day))).isEqualTo(Reason.OVERFLOW);
        assertThat(AdDailyCloseServiceImpl.blockingReason(report, new Day(id, day.plusDays(7)))).isEqualTo(Reason.OVERFLOW);
        assertThat(AdDailyCloseServiceImpl.blockingReason(report, new Day(id, day.plusDays(8)))).isEqualTo(Reason.MATCHED);
        assertThat(AdDailyCloseServiceImpl.blockingReason(report, new Day(UUID.randomUUID(), day))).isEqualTo(Reason.MATCHED);
        assertThat(report.globalFailure()).isFalse();
    }

    @Test
    void retriesBackOffAndDigestDoesNotDependOnDatabaseOrder() {
        Instant now = Instant.EPOCH;
        for (int attempt = 1; attempt <= 4; attempt++) {
            assertThat(AdDailyCloseServiceImpl.retryAt(now, attempt)).isEqualTo(now.plusSeconds(30L << (attempt - 1)));
        }
        Fact one = new Fact("가", Kind.ITEM, "b:c");
        Fact two = new Fact("가:b", Kind.ITEM, "c");
        Map<Fact, Long> facts = new LinkedHashMap<>();
        facts.put(one, 1L);
        facts.put(two, 2L);
        String original = AdDailyCloseServiceImpl.digest(facts);
        facts.clear();
        facts.put(two, 2L);
        facts.put(one, 1L);
        assertThat(AdDailyCloseServiceImpl.digest(facts)).hasSize(64).isEqualTo(original);
        assertThat(AdDailyCloseServiceImpl.digest(Map.of(one, 1L))).isNotEqualTo(AdDailyCloseServiceImpl.digest(Map.of(two, 1L)));
        assertThat(AdDailyCloseServiceImpl.digest(Map.of(one, 1L))).isNotEqualTo(AdDailyCloseServiceImpl.digest(Map.of(one, 2L)));
    }
}
