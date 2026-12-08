package com.atlas.application.config;

import com.atlas.application.filter.GlobalConcurrencyGate;
import com.atlas.application.filter.RedisGlobalConcurrencyGate;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "atlas.load-shedding.global.enabled", havingValue = "true")
@EnableConfigurationProperties(GlobalLoadSheddingProperties.class)
public class GlobalLoadSheddingConfiguration {
    @Bean(destroyMethod = "shutdown")
    RedisClient globalLoadSheddingRedisClient(GlobalLoadSheddingProperties properties) {
        RedisURI uri = RedisURI.create(properties.redisUri());
        uri.setTimeout(properties.commandTimeout());
        return RedisClient.create(uri);
    }

    @Bean
    GlobalConcurrencyGate globalConcurrencyGate(GlobalLoadSheddingProperties properties, RedisClient client,
            MeterRegistry meters) {
        RedisGlobalConcurrencyGate gate = new RedisGlobalConcurrencyGate(properties, client, meters);
        gate.warmUp();
        return gate;
    }
}
