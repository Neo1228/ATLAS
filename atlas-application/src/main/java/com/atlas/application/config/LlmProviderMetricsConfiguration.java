package com.atlas.application.config;

import com.atlas.ai.service.LlmProviderObserver;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 다중 공급자 호출을 Micrometer counter/timer로 노출한다. tag cardinality는 provider와 outcome으로 제한한다. */
@Configuration(proxyBeanMethods = false)
public class LlmProviderMetricsConfiguration {

    @Bean
    LlmProviderObserver llmProviderObserver(MeterRegistry registry) {
        return new MicrometerLlmProviderObserver(registry);
    }

    static final class MicrometerLlmProviderObserver implements LlmProviderObserver {
        private final MeterRegistry registry;

        MicrometerLlmProviderObserver(MeterRegistry registry) {
            this.registry = registry;
        }

        @Override
        public void attempt(String provider, String outcome, Duration latency) {
            Counter.builder("atlas.llm.provider.attempts")
                    .description("LLM provider attempts by outcome")
                    .tag("provider", provider)
                    .tag("outcome", outcome)
                    .register(registry)
                    .increment();
            Timer.builder("atlas.llm.provider.latency")
                    .description("LLM provider call latency")
                    .tag("provider", provider)
                    .tag("outcome", outcome)
                    .register(registry)
                    .record(latency);
        }

        @Override
        public void failover(String fromProvider, String toProvider) {
            Counter.builder("atlas.llm.provider.failovers")
                    .description("LLM provider failovers")
                    .tag("from", fromProvider)
                    .tag("to", toProvider)
                    .register(registry)
                    .increment();
        }
    }
}
