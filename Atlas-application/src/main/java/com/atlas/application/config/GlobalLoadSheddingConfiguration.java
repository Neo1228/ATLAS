package com.atlas.application.config;

import com.atlas.application.filter.GlobalConcurrencyGate;
import com.atlas.application.filter.RedisGlobalConcurrencyGate;
import com.atlas.application.filter.RequestPriority;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SocketOptions;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "atlas.load-shedding.global.enabled", havingValue = "true")
@EnableConfigurationProperties(GlobalLoadSheddingConfiguration.GlobalLoadSheddingProperties.class)
public class GlobalLoadSheddingConfiguration {
    @Bean(destroyMethod = "shutdown")
    RedisClient globalLoadSheddingRedisClient(GlobalLoadSheddingProperties properties) {
        RedisURI uri = RedisURI.create(properties.redisUri());
        uri.setTimeout(properties.commandTimeout());
        RedisClient client = RedisClient.create(uri);
        client.setOptions(ClientOptions.builder()
                .socketOptions(SocketOptions.builder().connectTimeout(properties.commandTimeout()).build())
                .build());
        return client;
    }

    @Bean
    GlobalConcurrencyGate globalConcurrencyGate(GlobalLoadSheddingProperties properties, RedisClient client,
            MeterRegistry meters) {
        RedisGlobalConcurrencyGate gate = new RedisGlobalConcurrencyGate(properties, client, meters);
        gate.warmUp();
        return gate;
    }

    @ConfigurationProperties(prefix = "atlas.load-shedding.global")
    public record GlobalLoadSheddingProperties(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("redis://127.0.0.1:6379") String redisUri,
            @DefaultValue("PT0.2S") Duration commandTimeout,
            @DefaultValue("PT30S") Duration leaseDuration,
            @DefaultValue("4") int criticalLimit,
            @DefaultValue("6") int highLimit,
            @DefaultValue("true") boolean failOpen,
            @DefaultValue("PT2S") Duration breakerCooldown) {
        public GlobalLoadSheddingProperties {
            if (redisUri == null || redisUri.isBlank()) throw new IllegalArgumentException("Global load shedding Redis URI is required");
            if (commandTimeout == null || commandTimeout.isZero() || commandTimeout.isNegative()) {
                throw new IllegalArgumentException("Global load shedding command timeout must be positive");
            }
            if (leaseDuration == null || leaseDuration.isZero() || leaseDuration.isNegative()) {
                throw new IllegalArgumentException("Global load shedding lease duration must be positive");
            }
            if (criticalLimit < 1 || highLimit < 1) throw new IllegalArgumentException("Global limits must be positive");
            if (breakerCooldown == null || breakerCooldown.isNegative()) {
                throw new IllegalArgumentException("Global load shedding breaker cooldown must not be negative");
            }
        }

        public int limit(RequestPriority priority) {
            return switch (priority) {
                case CRITICAL -> criticalLimit;
                case HIGH -> highLimit;
                default -> 0;
            };
        }
    }
}
