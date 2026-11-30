package com.atlas.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.settlement.service.SettlementBalanceCheckpointService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** EXP-142: 옛 xid를 기다려 마감이 멈춘 것을 실패 카운터가 아니라 커서 지연 게이지로 드러낸다. */
class SettlementBalanceCheckpointWorkerMetricsTest {
    private final SettlementBalanceCheckpointService checkpoints =
            mock(SettlementBalanceCheckpointService.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final SettlementBalanceCheckpointWorker worker =
            new SettlementBalanceCheckpointWorker(checkpoints, meters, 50_000, 20, Duration.ofMinutes(5));

    @Test
    void publishesTheCursorLagOfTheRunEvenWhenTheFoldDoesNotAdvance() {
        // pending 경계가 끝나지 않으면 foldOnce 는 false 를 돌려준다(예외 아님). 그때도 지연은 자란다.
        when(checkpoints.foldOnce(50_000, Duration.ofMinutes(5))).thenReturn(false);
        when(checkpoints.cursorLagSeconds()).thenReturn(1_237L);

        worker.fold();

        assertThat(meters.get(SettlementBalanceCheckpointWorker.CURSOR_LAG_METRIC).gauge().value())
                .isEqualTo(1_237d);
        verify(checkpoints).foldOnce(50_000, Duration.ofMinutes(5));
    }

    @Test
    void keepsTheLastLagWhenReadingTheLagThrows() {
        when(checkpoints.cursorLagSeconds())
                .thenReturn(42L)
                .thenThrow(new IllegalStateException("database unavailable"))
                .thenReturn(600L);
        when(checkpoints.foldOnce(50_000, Duration.ofMinutes(5))).thenReturn(false);

        worker.fold();
        worker.fold();
        assertThat(meters.get(SettlementBalanceCheckpointWorker.CURSOR_LAG_METRIC).gauge().value()).isEqualTo(42d);

        worker.fold();
        assertThat(meters.get(SettlementBalanceCheckpointWorker.CURSOR_LAG_METRIC).gauge().value()).isEqualTo(600d);
    }
}
