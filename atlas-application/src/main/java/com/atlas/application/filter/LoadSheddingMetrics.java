package com.atlas.application.filter;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Component;

/** load shedding 판정과 priority별 현재 concurrency를 노출한다. */
@Component
public class LoadSheddingMetrics {
    private final MeterRegistry meters;
    private final AdaptiveConcurrencyLimiter limiter;
    private final Map<RequestPriority, Timer> timers = new EnumMap<>(RequestPriority.class);

    public LoadSheddingMetrics(MeterRegistry meters, AdaptiveConcurrencyLimiter limiter) {
        this.meters = Objects.requireNonNull(meters);
        this.limiter = Objects.requireNonNull(limiter);
        for (RequestPriority priority : RequestPriority.values()) {
            timers.put(priority, Timer.builder("atlas.http.load_shedding.duration")
                    .tag("priority", priority.name().toLowerCase()).register(meters));
            String value = priority.name().toLowerCase();
            Gauge.builder("atlas.http.load_shedding.in_flight", limiter, candidate -> candidate.inFlight(priority))
                    .tag("priority", value).register(meters);
            Gauge.builder("atlas.http.load_shedding.limit", limiter, candidate -> candidate.limit(priority))
                    .tag("priority", value).register(meters);
        }
    }

    public void recordAdmitted(RequestPriority priority, Duration elapsed) {
        meters.counter("atlas.http.load_shedding.requests", "priority", priority.name().toLowerCase(),
                "result", "admitted").increment();
        timers.get(priority).record(elapsed);
    }

    public void recordShed(RequestPriority priority, boolean dryRun) {
        meters.counter("atlas.http.load_shedding.requests", "priority", priority.name().toLowerCase(),
                "result", dryRun ? "would_shed" : "shed").increment();
    }
}
