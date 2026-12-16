package com.atlas.application.config;

import com.atlas.application.provider.catalog.RedisCatalogReadCache;
import com.atlas.catalog.service.CatalogReadCache;
import tools.jackson.databind.ObjectMapper;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SocketOptions;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "atlas.catalog.cache.enabled", havingValue = "true")
@EnableConfigurationProperties(CatalogCacheConfiguration.CatalogCacheProperties.class)
public class CatalogCacheConfiguration {
    @Bean(destroyMethod = "shutdown")
    RedisClient catalogCacheRedisClient(CatalogCacheProperties properties) {
        RedisURI uri = RedisURI.create(properties.redisUri());
        uri.setTimeout(properties.commandTimeout());
        RedisClient client = RedisClient.create(uri);
        client.setOptions(ClientOptions.builder()
                .socketOptions(SocketOptions.builder().connectTimeout(properties.commandTimeout()).build())
                .build());
        return client;
    }

    @Bean
    CatalogReadCache catalogReadCache(RedisClient catalogCacheRedisClient, ObjectMapper mapper,
            MeterRegistry meters, CatalogCacheProperties properties,
            @Value("${atlas.catalog.search.sale-freshness:false}") boolean saleFreshness) {
        return new RedisCatalogReadCache(catalogCacheRedisClient, mapper, properties.ttl(), meters, saleFreshness);
    }

    @ConfigurationProperties(prefix = "atlas.catalog.cache")
    public record CatalogCacheProperties(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("redis://127.0.0.1:6379") String redisUri,
            @DefaultValue("PT30S") Duration ttl,
            @DefaultValue("PT0.2S") Duration commandTimeout) {
        public CatalogCacheProperties {
            if (enabled && (redisUri == null || redisUri.isBlank())) {
                throw new IllegalArgumentException("Catalog cache Redis URI is required");
            }
            if (ttl == null || ttl.toMillis() < 1) {
                throw new IllegalArgumentException("Catalog cache TTL must be at least 1 millisecond");
            }
            if (commandTimeout == null || commandTimeout.isZero() || commandTimeout.isNegative()) {
                throw new IllegalArgumentException("Catalog cache Redis command timeout must be positive");
            }
        }
    }
}
