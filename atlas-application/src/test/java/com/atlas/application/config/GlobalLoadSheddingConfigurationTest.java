package com.atlas.application.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.application.filter.GlobalConcurrencyGate;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class GlobalLoadSheddingConfigurationTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withPropertyValues(
                    "atlas.load-shedding.global.enabled=true",
                    "atlas.load-shedding.global.redis-uri=redis://127.0.0.1:1",
                    "atlas.load-shedding.global.command-timeout=PT0.05S")
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
            .withUserConfiguration(GlobalLoadSheddingConfiguration.class);

    @Test
    void createsGateOnlyWhenEnabled() {
        context.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).hasSingleBean(GlobalConcurrencyGate.class);
            assertThat(ctx).hasSingleBean(GlobalLoadSheddingProperties.class);
        });
    }

    @Test
    void doesNotCreateGateWhenDisabled() {
        new ApplicationContextRunner()
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withUserConfiguration(GlobalLoadSheddingConfiguration.class)
                .run(ctx -> assertThat(ctx).doesNotHaveBean(GlobalConcurrencyGate.class));
    }
}
