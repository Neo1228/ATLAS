package com.atlas.application.config;

import com.atlas.ad.service.AdFrequencyCap;
import com.atlas.application.provider.ad.RedisAdFrequencyCap;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "atlas.ad.frequency-cap.enabled", havingValue = "true")
@EnableConfigurationProperties(AdFrequencyCapConfiguration.AdFrequencyCapProperties.class)
public class AdFrequencyCapConfiguration {
    @Bean(destroyMethod = "close")
    AdFrequencyCap adFrequencyCap(AdFrequencyCapProperties properties, MeterRegistry meters) {
        RedisAdFrequencyCap cap = new RedisAdFrequencyCap(properties, meters);
        cap.warmUp();
        return cap;
    }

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
}
