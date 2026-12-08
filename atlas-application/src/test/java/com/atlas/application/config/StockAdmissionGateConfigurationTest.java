package com.atlas.application.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.lettuce.core.RedisURI;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class StockAdmissionGateConfigurationTest {

    private final StockAdmissionGateConfiguration configuration = new StockAdmissionGateConfiguration();

    @Test
    void sentinelUriContainsMasterIdAndAllNodes() {
        RedisURI uri = configuration.admissionGateRedisUri("redis://localhost:6379", true, "atlas",
                "redis-sentinel-1:26379,redis-sentinel-2:26379,redis-sentinel-3:26379", Duration.ofSeconds(2));

        assertThat(uri.getSentinelMasterId()).isEqualTo("atlas");
        assertThat(uri.getSentinels()).hasSize(3);
        assertThat(uri.getSentinels()).extracting(RedisURI::getHost)
                .containsExactly("redis-sentinel-1", "redis-sentinel-2", "redis-sentinel-3");
        assertThat(uri.getTimeout()).isEqualTo(Duration.ofSeconds(2));
    }

    @Test
    void sentinelWithoutMasterIdFailsFast() {
        assertThatThrownBy(() -> configuration.admissionGateRedisUri("redis://localhost:6379", true, "",
                "redis-sentinel:26379", Duration.ofSeconds(2)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
