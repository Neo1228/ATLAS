package com.atlas.application.config;

import com.atlas.application.filter.RequestPriority;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "atlas.load-shedding")
public record LoadSheddingProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("false") boolean dryRun,
        @DefaultValue("8") int criticalLimit,
        @DefaultValue("12") int highLimit,
        @DefaultValue("12") int normalLimit,
        @DefaultValue("6") int lowLimit,
        @DefaultValue("2") int backgroundLimit,
        @DefaultValue("PT0.5S") Duration latencyTarget,
        @DefaultValue("PT1S") Duration adjustInterval,
        @DefaultValue("20") int minSamples,
        @DefaultValue("0.9") double decreaseFactor,
        @DefaultValue("1") int increaseStep,
        @DefaultValue("false") boolean compactResponse,
        @DefaultValue("PT0S") Duration criticalWait) {
    public LoadSheddingProperties {
        if (criticalLimit < 1 || highLimit < 1 || normalLimit < 1 || lowLimit < 1 || backgroundLimit < 1) {
            throw new IllegalArgumentException("Load shedding concurrency limits must be positive");
        }
        if (latencyTarget == null || latencyTarget.isZero() || latencyTarget.isNegative()) {
            throw new IllegalArgumentException("Load shedding latency target must be positive");
        }
        if (adjustInterval == null || adjustInterval.isZero() || adjustInterval.isNegative()) {
            throw new IllegalArgumentException("Load shedding adjust interval must be positive");
        }
        if (minSamples < 1 || decreaseFactor <= 0.5 || decreaseFactor >= 1.0 || increaseStep < 1) {
            throw new IllegalArgumentException("Load shedding adaptive parameters are invalid");
        }
        if (criticalWait == null || criticalWait.isNegative()) {
            throw new IllegalArgumentException("Load shedding critical wait must not be negative");
        }
    }

    public int limit(RequestPriority priority) {
        return switch (priority) {
            case CRITICAL -> criticalLimit;
            case HIGH -> highLimit;
            case NORMAL -> normalLimit;
            case LOW -> lowLimit;
            case BACKGROUND -> backgroundLimit;
        };
    }

    public int totalLimit() {
        return criticalLimit + highLimit + normalLimit + lowLimit + backgroundLimit;
    }
}
