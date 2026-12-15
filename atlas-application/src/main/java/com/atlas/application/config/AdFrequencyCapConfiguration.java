package com.atlas.application.config;

import com.atlas.ad.service.AdFrequencyCap;
import com.atlas.application.provider.ad.RedisAdFrequencyCap;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "atlas.ad.frequency-cap.enabled", havingValue = "true")
@EnableConfigurationProperties(AdFrequencyCapProperties.class)
public class AdFrequencyCapConfiguration {
    @Bean(destroyMethod = "close")
    AdFrequencyCap adFrequencyCap(AdFrequencyCapProperties properties, MeterRegistry meters) {
        RedisAdFrequencyCap cap = new RedisAdFrequencyCap(properties, meters);
        cap.warmUp();
        return cap;
    }
}
