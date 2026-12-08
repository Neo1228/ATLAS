package com.atlas.application.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "atlas.catalog.cache")
public record CatalogCacheProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("redis://127.0.0.1:6379") String redisUri,
        @DefaultValue("PT30S") Duration ttl) {
    public CatalogCacheProperties {
        if (enabled && (redisUri == null || redisUri.isBlank())) {
            throw new IllegalArgumentException("Catalog cache Redis URI is required");
        }
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("Catalog cache TTL must be positive");
        }
    }
}
