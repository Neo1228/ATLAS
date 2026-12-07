package com.atlas.application.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class LlmProviderMetricsConfigurationTest {

    @Test
    void recordsAttemptLatencyAndFailoverWithBoundedTags() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        var observer = new LlmProviderMetricsConfiguration.MicrometerLlmProviderObserver(registry);

        observer.attempt("openai", "success", Duration.ofMillis(12));
        observer.attempt("local", "unavailable", Duration.ofMillis(3));
        observer.failover("openai", "local");

        assertThat(registry.get("atlas.llm.provider.attempts")
                .tags("provider", "openai", "outcome", "success").counter().count()).isEqualTo(1);
        assertThat(registry.get("atlas.llm.provider.attempts")
                .tags("provider", "local", "outcome", "unavailable").counter().count()).isEqualTo(1);
        assertThat(registry.get("atlas.llm.provider.latency")
                .tags("provider", "openai", "outcome", "success").timer().count()).isEqualTo(1);
        assertThat(registry.get("atlas.llm.provider.failovers")
                .tags("from", "openai", "to", "local").counter().count()).isEqualTo(1);
    }
}
