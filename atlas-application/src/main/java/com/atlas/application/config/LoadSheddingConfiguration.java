package com.atlas.application.config;

import com.atlas.application.filter.AdaptiveConcurrencyLimiter;
import com.atlas.application.filter.GlobalConcurrencyGate;
import com.atlas.application.filter.LoadSheddingFilter;
import com.atlas.application.filter.LoadSheddingMetrics;
import com.atlas.application.filter.RoutePriorityPolicy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import java.util.Optional;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(LoadSheddingProperties.class)
public class LoadSheddingConfiguration {
    @Bean
    FilterRegistrationBean<LoadSheddingFilter> loadSheddingFilter(LoadSheddingProperties properties,
            RoutePriorityPolicy policy, AdaptiveConcurrencyLimiter limiter, LoadSheddingMetrics metrics,
            Optional<GlobalConcurrencyGate> globalGate, ObjectMapper objectMapper) {
        FilterRegistrationBean<LoadSheddingFilter> registration =
                new FilterRegistrationBean<>(new LoadSheddingFilter(properties, policy, limiter, metrics,
                        globalGate, objectMapper));
        registration.setOrder(0);
        return registration;
    }

    @Bean
    LoadSheddingLimitCheck loadSheddingLimitCheck(LoadSheddingProperties properties,
            @Value("${server.tomcat.threads.max:200}") int maxThreads) {
        return new LoadSheddingLimitCheck(properties, maxThreads);
    }

    record LoadSheddingLimitCheck(LoadSheddingProperties properties, int maxThreads) {
        LoadSheddingLimitCheck {
            if (properties.enabled() && maxThreads > 0 && properties.totalLimit() > maxThreads) {
                throw new IllegalStateException("Load shedding limit sum must not exceed Tomcat max threads");
            }
        }
    }
}
