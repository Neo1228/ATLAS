package com.atlas.application.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.application.filter.RequestPriority;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class LoadSheddingPropertiesTest {
    private final LoadSheddingProperties properties = new LoadSheddingProperties(true, false, 8, 12, 12, 6, 2,
            Duration.ofMillis(500), Duration.ofSeconds(1), 20, 0.9, 1, false, Duration.ZERO);

    @Test
    void mapsEachPriorityToItsConfiguredLimit() {
        assertThat(properties.limit(RequestPriority.CRITICAL)).isEqualTo(8);
        assertThat(properties.limit(RequestPriority.HIGH)).isEqualTo(12);
        assertThat(properties.limit(RequestPriority.NORMAL)).isEqualTo(12);
        assertThat(properties.limit(RequestPriority.LOW)).isEqualTo(6);
        assertThat(properties.limit(RequestPriority.BACKGROUND)).isEqualTo(2);
        assertThat(properties.totalLimit()).isEqualTo(40);
    }

    @Test
    void rejectsNonPositiveLimits() {
        assertThatThrownBy(() -> new LoadSheddingProperties(true, false, 0, 12, 12, 6, 2,
                Duration.ofMillis(500), Duration.ofSeconds(1), 20, 0.9, 1, false, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("positive");
    }

    @Test
    void rejectsInvalidTimingAndAdaptiveValues() {
        assertThatThrownBy(() -> new LoadSheddingProperties(true, false, 8, 12, 12, 6, 2,
                Duration.ZERO, Duration.ofSeconds(1), 20, 0.9, 1, false, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LoadSheddingProperties(true, false, 8, 12, 12, 6, 2,
                Duration.ofMillis(500), Duration.ofSeconds(1), 0, 0.9, 1, false, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LoadSheddingProperties(true, false, 8, 12, 12, 6, 2,
                Duration.ofMillis(500), Duration.ofSeconds(1), 20, 1.0, 1, false, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
