package com.atlas.application.provider.catalog;

import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.catalog.service.CatalogReadCache;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

/** Redis를 쓰는 catalog search cache adapter. Redis 장애는 검색 실패가 아니라 miss로 처리한다. */
public class RedisCatalogReadCache implements CatalogReadCache {
    private static final Logger LOGGER = LoggerFactory.getLogger(RedisCatalogReadCache.class);
    private static final String VERSION_KEY = "catalog:search:version";
    private final RedisClient client;
    private final ObjectMapper mapper;
    private final Duration ttl;
    private final Counter hits;
    private final Counter misses;
    private final Counter errors;
    private final Counter invalidations;
    private volatile StatefulRedisConnection<String, String> connection;

    public RedisCatalogReadCache(RedisClient client, ObjectMapper mapper, Duration ttl, MeterRegistry meters) {
        this.client = client;
        this.mapper = mapper;
        this.ttl = ttl;
        this.hits = Counter.builder("atlas.catalog.read_cache.hit").register(meters);
        this.misses = Counter.builder("atlas.catalog.read_cache.miss").register(meters);
        this.errors = Counter.builder("atlas.catalog.read_cache.error").register(meters);
        this.invalidations = Counter.builder("atlas.catalog.read_cache.invalidate").register(meters);
    }

    @Override
    public Duration ttl() {
        return ttl;
    }

    @Override
    public long version() {
        try {
            String value = commands().get(VERSION_KEY);
            if (value != null) return Long.parseLong(value);
            commands().set(VERSION_KEY, "1");
            return 1L;
        } catch (RuntimeException exception) {
            errors.increment();
            return 0L;
        }
    }

    @Override
    public Optional<CatalogResponse.ProductListingPage> find(String key) {
        try {
            String value = commands().get(key);
            if (value == null) {
                misses.increment();
                return Optional.empty();
            }
            CatalogResponse.ProductListingPage page = mapper.readValue(value, CatalogResponse.ProductListingPage.class);
            hits.increment();
            return Optional.of(page);
        } catch (RuntimeException exception) {
            errors.increment();
            LOGGER.debug("Catalog cache read failed: {}", exception.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    @Override
    public void put(String key, CatalogResponse.ProductListingPage page, Duration ttl) {
        try {
            commands().setex(key, ttl.toSeconds(), mapper.writeValueAsString(page));
        } catch (RuntimeException exception) {
            errors.increment();
            LOGGER.debug("Catalog cache write failed: {}", exception.getClass().getSimpleName());
        }
    }

    @Override
    public void invalidateAfterCommit() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { bumpVersion(); }
            });
            return;
        }
        bumpVersion();
    }

    private void bumpVersion() {
        try {
            commands().incr(VERSION_KEY);
            invalidations.increment();
        } catch (RuntimeException exception) {
            errors.increment();
            LOGGER.debug("Catalog cache invalidation failed: {}", exception.getClass().getSimpleName());
        }
    }

    private RedisCommands<String, String> commands() {
        StatefulRedisConnection<String, String> current = connection;
        if (current == null) {
            synchronized (this) {
                if (connection == null) connection = client.connect();
                current = connection;
            }
        }
        return current.sync();
    }
}
