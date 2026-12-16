package com.atlas.application.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.application.config.CatalogCacheConfiguration.CatalogCacheProperties;
import com.atlas.application.config.GlobalLoadSheddingConfiguration.GlobalLoadSheddingProperties;
import io.lettuce.core.RedisClient;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class RedisConnectionOptionsTest {
    @Test
    void redisClientsUseCommandTimeoutAsTcpConnectTimeout() {
        RedisClient catalog = new CatalogCacheConfiguration().catalogCacheRedisClient(
                new CatalogCacheProperties(true, "redis://127.0.0.1:1", Duration.ofSeconds(1),
                        Duration.ofMillis(150)));
        RedisClient global = new GlobalLoadSheddingConfiguration().globalLoadSheddingRedisClient(
                new GlobalLoadSheddingProperties(true, "redis://127.0.0.1:1", Duration.ofMillis(160),
                        Duration.ofSeconds(1), 1, 1, true, Duration.ofSeconds(1)));
        RedisClient admission = new StockAdmissionGateConfiguration()
                .admissionGateRedisClient("redis://127.0.0.1:1", Duration.ofMillis(170));
        try {
            assertThat(catalog.getOptions().getSocketOptions().getConnectTimeout()).isEqualTo(Duration.ofMillis(150));
            assertThat(global.getOptions().getSocketOptions().getConnectTimeout()).isEqualTo(Duration.ofMillis(160));
            assertThat(admission.getOptions().getSocketOptions().getConnectTimeout())
                    .isEqualTo(Duration.ofMillis(170));
        } finally {
            catalog.shutdown();
            global.shutdown();
            admission.shutdown();
        }
    }
}
