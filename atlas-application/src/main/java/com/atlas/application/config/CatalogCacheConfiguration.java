package com.atlas.application.config;

import com.atlas.application.provider.catalog.RedisCatalogReadCache;
import com.atlas.catalog.service.CatalogReadCache;
import tools.jackson.databind.ObjectMapper;
import io.lettuce.core.RedisClient;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "atlas.catalog.cache.enabled", havingValue = "true")
@EnableConfigurationProperties(CatalogCacheProperties.class)
public class CatalogCacheConfiguration {
    @Bean(destroyMethod = "shutdown")
    RedisClient catalogCacheRedisClient(CatalogCacheProperties properties) {
        return RedisClient.create(properties.redisUri());
    }

    @Bean
    CatalogReadCache catalogReadCache(RedisClient catalogCacheRedisClient, ObjectMapper mapper,
            MeterRegistry meters, CatalogCacheProperties properties) {
        return new RedisCatalogReadCache(catalogCacheRedisClient, mapper, properties.ttl(), meters);
    }
}
