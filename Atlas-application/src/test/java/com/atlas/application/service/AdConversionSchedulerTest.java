package com.atlas.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.ad.dto.response.AdResponse.CloseReport;
import com.atlas.ad.dto.response.AdResponse.CloseStage;
import com.atlas.ad.model.AdCloseState.Reason;
import com.atlas.ad.service.AdDailyCloseService;
import com.atlas.ad.service.AdServingService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AdConversionSchedulerTest {
    private final AdServingService serving = mock(AdServingService.class);
    private final AdDailyCloseService dailyClose = mock(AdDailyCloseService.class);
    private final Clock clock = mock(Clock.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AdConversionScheduler scheduler = new AdConversionScheduler(serving, dailyClose, meters, clock);
    private final LocalDate day = LocalDate.of(2026, 12, 1);

    AdConversionSchedulerTest() {
        when(clock.instant()).thenReturn(Instant.parse("2026-12-02T23:59:59.999999Z"),
                Instant.parse("2026-12-03T00:00:00Z"));
    }

    @Test
    void failedReconciliationIncrementsFailureCounterAndNeverCloses() {
        when(serving.reconcileForClose()).thenThrow(new IllegalStateException("down"));
        scheduler.reconcile();
        assertThat(meters.counter("atlas.ad.conversion.reconcile.failed").count()).isEqualTo(1.0);
        verify(dailyClose, never()).closeDueThrough(any(), any());
    }

    @Test
    void unknownScopeOfEitherStageBlocksTheWholePoll() {
        when(serving.reconcileForClose()).thenReturn(new CloseReport(List.of(
                new CloseStage("conversion", null, null, null, 1, 0, 1, 0, Reason.CONVERSION_FAILED),
                new CloseStage("adjustment", null, null, null, 1, 0, 1, 0, Reason.ADJUSTMENT_FAILED))));
        scheduler.reconcile();
        verify(dailyClose, never()).closeDueThrough(any(), any());
        assertThat(meters.counter("atlas.ad.conversion.reconcile.failed").count()).isEqualTo(1.0);
        assertThat(meters.counter("atlas.ad.conversion.adjustment.failed").count()).isEqualTo(1.0);
    }

    @Test
    void scopedFailureReachesTheGuardWithoutCountingTheSameFailureTwice() {
        CloseReport report = new CloseReport(List.of(new CloseStage("adjustment", UUID.randomUUID(), day, day,
                1, 0, 1, 0, Reason.ADJUSTMENT_FAILED)));
        when(serving.reconcileForClose()).thenReturn(report);
        scheduler.reconcile();
        verify(dailyClose).closeDueThrough(day, report);
        assertThat(meters.counter("atlas.ad.conversion.adjustment.failed").count()).isZero();
    }

    @Test
    void zeroCandidatesStillRequireProofAndMidnightDoesNotMoveTheUpperBound() {
        CloseReport report = new CloseReport(List.of(
                new CloseStage("conversion", null, null, null, 0, 0, 0, 0, Reason.MATCHED),
                new CloseStage("adjustment", null, null, null, 0, 0, 0, 0, Reason.MATCHED)));
        when(serving.reconcileForClose()).thenReturn(report);
        when(dailyClose.closeDueThrough(day, report)).thenThrow(new IllegalStateException("unavailable"));
        scheduler.reconcile();
        verify(dailyClose).closeDueThrough(day, report);
        verify(clock).instant();
        assertThat(meters.counter("atlas.ad.conversion.snapshot.failed").count()).isEqualTo(1.0);
    }
}
