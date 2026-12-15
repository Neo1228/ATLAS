package com.atlas.application.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "atlas.ad.frequency-cap")
public record AdFrequencyCapProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("redis://127.0.0.1:6379") String redisUri,
        @DefaultValue("PT0.2S") Duration commandTimeout,
        @DefaultValue("true") boolean failOpen,
        @DefaultValue("PT2S") Duration breakerCooldown) {
    public AdFrequencyCapProperties {
        if (redisUri == null || redisUri.isBlank()) {
            throw new IllegalArgumentException("Ad frequency cap Redis URI is required");
        }
        if (commandTimeout == null || commandTimeout.isZero() || commandTimeout.isNegative()) {
            throw new IllegalArgumentException("Ad frequency cap command timeout must be positive");
        }
        if (breakerCooldown == null || breakerCooldown.isNegative()) {
            throw new IllegalArgumentException("Ad frequency cap breaker cooldown must not be negative");
        }
    }
}
