package com.atlas.application.filter;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.application.config.LoadSheddingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class LoadSheddingMetricsTest {
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final LoadSheddingProperties properties = new LoadSheddingProperties(true, false, 2, 3, 4, 5, 6,
            Duration.ofMillis(500), Duration.ofSeconds(1), 20, 0.9, 1, false, Duration.ZERO);
    private final AdaptiveConcurrencyLimiter limiter = new AdaptiveConcurrencyLimiter(properties, Clock.systemUTC());
    private final LoadSheddingMetrics metrics = new LoadSheddingMetrics(meters, limiter);

    @Test
    void recordsAdmittedShedAndWouldShedByPriority() {
        metrics.recordAdmitted(RequestPriority.CRITICAL, Duration.ofMillis(12));
        metrics.recordShed(RequestPriority.LOW, false);
        metrics.recordShed(RequestPriority.LOW, true);

        assertThat(meters.counter("atlas.http.load_shedding.requests",
                "priority", "critical", "result", "admitted").count()).isEqualTo(1);
        assertThat(meters.counter("atlas.http.load_shedding.requests",
                "priority", "low", "result", "shed").count()).isEqualTo(1);
        assertThat(meters.counter("atlas.http.load_shedding.requests",
                "priority", "low", "result", "would_shed").count()).isEqualTo(1);
        assertThat(meters.get("atlas.http.load_shedding.duration").tag("priority", "critical").timer().count())
                .isEqualTo(1);
    }

    @Test
    void exposesLimitAndInFlightGaugesForEveryPriority() {
        assertThat(meters.get("atlas.http.load_shedding.limit").tag("priority", "critical").gauge().value())
                .isEqualTo(2);
        assertThat(meters.get("atlas.http.load_shedding.in_flight").tag("priority", "critical").gauge().value())
                .isZero();
    }
}
