package com.atlas.application.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.application.filter.RequestPriority;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class GlobalLoadSheddingPropertiesTest {
    private final GlobalLoadSheddingProperties properties = new GlobalLoadSheddingProperties(true,
            "redis://127.0.0.1:6379", Duration.ofMillis(50), Duration.ofSeconds(30), 4, 6, true,
            Duration.ofSeconds(2));

    @Test
    void mapsOnlyCriticalAndHighLimits() {
        assertThat(properties.limit(RequestPriority.CRITICAL)).isEqualTo(4);
        assertThat(properties.limit(RequestPriority.HIGH)).isEqualTo(6);
        assertThat(properties.limit(RequestPriority.NORMAL)).isZero();
        assertThat(properties.limit(RequestPriority.LOW)).isZero();
        assertThat(properties.limit(RequestPriority.BACKGROUND)).isZero();
    }

    @Test
    void rejectsInvalidRedisAndTimingValues() {
        assertThatThrownBy(() -> new GlobalLoadSheddingProperties(true, "", Duration.ofMillis(50),
                Duration.ofSeconds(30), 4, 6, true, Duration.ofSeconds(2)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GlobalLoadSheddingProperties(true, "redis://x", Duration.ZERO,
                Duration.ofSeconds(30), 4, 6, true, Duration.ofSeconds(2)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GlobalLoadSheddingProperties(true, "redis://x", Duration.ofMillis(50),
                Duration.ZERO, 4, 6, true, Duration.ofSeconds(2)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GlobalLoadSheddingProperties(true, "redis://x", Duration.ofMillis(50),
                Duration.ofSeconds(30), 0, 6, true, Duration.ofSeconds(2)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void acceptsFailClosedAndZeroCooldown() {
        GlobalLoadSheddingProperties failClosed = new GlobalLoadSheddingProperties(true, "redis://x",
                Duration.ofMillis(50), Duration.ofSeconds(30), 1, 1, false, Duration.ZERO);
        assertThat(failClosed.failOpen()).isFalse();
        assertThat(failClosed.breakerCooldown()).isZero();
    }
}
