package com.atlas.application.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.application.config.LoadSheddingConfiguration.LoadSheddingProperties;
import com.atlas.application.filter.AdaptiveConcurrencyLimiter;
import com.atlas.application.filter.LoadSheddingFilter;
import com.atlas.application.filter.LoadSheddingMetrics;
import com.atlas.application.filter.RoutePriorityPolicy;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;
import com.atlas.application.filter.GlobalConcurrencyGate;
import com.atlas.application.filter.RequestPriority;
import org.junit.jupiter.api.Nested;

class LoadSheddingConfigurationTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withPropertyValues("server.tomcat.threads.max=40")
            .withUserConfiguration(LoadSheddingConfiguration.class, TestBeans.class);

    @Test
    void registersFilterWhenRuntimeBeansArePresent() {
        context.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).hasSingleBean(LoadSheddingProperties.class);
            assertThat(ctx).hasSingleBean(FilterRegistrationBean.class);
            assertThat(ctx.getBean(FilterRegistrationBean.class).getFilter())
                    .isInstanceOf(LoadSheddingFilter.class);
            assertThat(ctx.getBean(FilterRegistrationBean.class).getOrder()).isZero();
        });
    }

    @Test
    void rejectsLimitsAboveTomcatThreadCountDirectly() {
        LoadSheddingProperties tooLarge = new LoadSheddingProperties(true, false, 50, 50, 50, 50, 50,
                Duration.ofMillis(500), Duration.ofSeconds(1), 20, 0.9, 1, false, Duration.ZERO);
        assertThatThrownBy(
                () -> new LoadSheddingConfiguration.LoadSheddingLimitCheck(tooLarge, 40))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Tomcat max threads");
    }

    @Configuration(proxyBeanMethods = false)
    static class TestBeans {
        @Bean
        Clock clock() {
            return Clock.systemUTC();
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }

        @Bean
        RoutePriorityPolicy routePriorityPolicy() {
            return new RoutePriorityPolicy();
        }

        @Bean
        MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }

        @Bean
        AdaptiveConcurrencyLimiter adaptiveConcurrencyLimiter(LoadSheddingProperties properties, Clock clock) {
            return new AdaptiveConcurrencyLimiter(properties, clock);
        }

        @Bean
        LoadSheddingMetrics loadSheddingMetrics(MeterRegistry registry, AdaptiveConcurrencyLimiter limiter) {
            return new LoadSheddingMetrics(registry, limiter);
        }
    }

}
