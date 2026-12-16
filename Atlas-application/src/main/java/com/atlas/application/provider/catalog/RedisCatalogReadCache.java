package com.atlas.application.provider.catalog;

import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.catalog.service.CatalogReadCache;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisException;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.SetArgs;
import io.lettuce.core.api.sync.RedisCommands;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

/** Redis를 쓰는 catalog search cache adapter. Redis 장애는 검색 실패가 아니라 miss로 처리한다. */
public class RedisCatalogReadCache implements CatalogReadCache {
    private static final Logger LOGGER = LoggerFactory.getLogger(RedisCatalogReadCache.class);
    private static final String VERSION_KEY = "catalog:search:version";
    private static final Duration LOCK_TTL = Duration.ofSeconds(2);
    private static final Duration UNAVAILABLE_WINDOW = Duration.ofSeconds(1);
    private static final int WAIT_ATTEMPTS = 6;
    private static final long WAIT_MILLIS = 20L;
    private static final String UNLOCK_SCRIPT = """
            if redis.call('get', KEYS[1]) == ARGV[1] then
              return redis.call('del', KEYS[1])
            end
            return 0
            """;
    private final RedisClient client;
    private final ObjectMapper mapper;
    private final Duration ttl;
    private final Counter hits;
    private final Counter misses;
    private final Counter errors;
    private final Counter invalidations;
    private final Counter singleFlightLeader;
    private final Counter singleFlightWait;
    private final Counter singleFlightFallback;
    private volatile StatefulRedisConnection<String, String> connection;
    private volatile long unavailableUntilNanos;

    public RedisCatalogReadCache(RedisClient client, ObjectMapper mapper, Duration ttl, MeterRegistry meters) {
        if (ttl == null || ttl.toMillis() < 1) {
            throw new IllegalArgumentException("Catalog cache TTL must be at least 1 millisecond");
        }
        this.client = client;
        this.mapper = mapper;
        this.ttl = ttl;
        this.hits = Counter.builder("atlas.catalog.read_cache.hit").register(meters);
        this.misses = Counter.builder("atlas.catalog.read_cache.miss").register(meters);
        this.errors = Counter.builder("atlas.catalog.read_cache.error").register(meters);
        this.invalidations = Counter.builder("atlas.catalog.read_cache.invalidate").register(meters);
        this.singleFlightLeader = Counter.builder("atlas.catalog.read_cache.singleflight.leader").register(meters);
        this.singleFlightWait = Counter.builder("atlas.catalog.read_cache.singleflight.wait").register(meters);
        this.singleFlightFallback = Counter.builder("atlas.catalog.read_cache.singleflight.fallback").register(meters);
    }

    @Override
    public Duration ttl() {
        return ttl;
    }

    @Override
    public long version() {
        if (!available()) return 0L;
        try {
            String value = commands().get(VERSION_KEY);
            if (value != null) return Long.parseLong(value);
            // key가 evict된 뒤 1로 되돌아가면 이전 v1 항목을 다시 서빙한다. 밀리초 epoch를 NX로 확보해
            // 이전 버전과 겹치지 않게 한다.
            String candidate = Long.toString(System.currentTimeMillis());
            if ("OK".equalsIgnoreCase(commands().set(VERSION_KEY, candidate, SetArgs.Builder.nx()))) {
                return Long.parseLong(candidate);
            }
            String initialized = commands().get(VERSION_KEY);
            return initialized == null ? Long.parseLong(candidate) : Long.parseLong(initialized);
        } catch (RuntimeException exception) {
            failConnection(exception);
            return 0L;
        }
    }

    @Override
    public Optional<CatalogResponse.ProductListingPage> find(String key) {
        if (!available()) return Optional.empty();
        String value;
        try {
            value = commands().get(key);
        } catch (RuntimeException exception) {
            failConnection(exception);
            LOGGER.debug("Catalog cache read failed: {}", exception.getClass().getSimpleName());
            return Optional.empty();
        }
        if (value == null) {
            misses.increment();
            return Optional.empty();
        }
        try {
            CatalogResponse.ProductListingPage page = mapper.readValue(value,
                    CatalogResponse.ProductListingPage.class);
            hits.increment();
            return Optional.of(page);
        } catch (RuntimeException invalidPayload) {
            // 깨진 캐시 값은 Redis 연결 장애가 아니다. 연결을 닫지 않고 해당 key만 지운다.
            errors.increment();
            misses.increment();
            try {
                commands().del(key);
            } catch (RedisException redisFailure) {
                failConnection(redisFailure);
            }
            LOGGER.debug("Catalog cache payload invalid key={}", key);
            return Optional.empty();
        }
    }

    @Override
    public CatalogResponse.ProductListingPage getOrLoad(String key,
            Supplier<CatalogResponse.ProductListingPage> loader) {
        Optional<CatalogResponse.ProductListingPage> cached = find(key);
        if (cached.isPresent()) return cached.get();
        if (!available()) {
            singleFlightFallback.increment();
            return loader.get();
        }
        String token = UUID.randomUUID().toString();
        if (tryLock(key + ":load", token)) {
            singleFlightLeader.increment();
            try {
                cached = find(key);
                if (cached.isPresent()) return cached.get();
                CatalogResponse.ProductListingPage page = loader.get();
                put(key, page, jittered(ttl));
                return page;
            } finally {
                unlock(key + ":load", token);
            }
        }
        for (int attempt = 0; attempt < WAIT_ATTEMPTS; attempt++) {
            singleFlightWait.increment();
            sleep();
            cached = find(key);
            if (cached.isPresent()) return cached.get();
        }
        singleFlightFallback.increment();
        return loader.get();
    }

    @Override
    public void put(String key, CatalogResponse.ProductListingPage page, Duration ttl) {
        if (!available()) return;
        String json;
        try {
            json = mapper.writeValueAsString(page);
        } catch (RuntimeException serializationFailure) {
            errors.increment();
            LOGGER.debug("Catalog cache serialization failed: {}", serializationFailure.getClass().getSimpleName());
            return;
        }
        try {
            commands().psetex(key, ttl.toMillis(), json);
        } catch (RuntimeException exception) {
            failConnection(exception);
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
        if (!available()) return;
        try {
            commands().incr(VERSION_KEY);
            invalidations.increment();
        } catch (RuntimeException exception) {
            failConnection(exception);
            LOGGER.debug("Catalog cache invalidation failed: {}", exception.getClass().getSimpleName());
        }
    }

    private boolean tryLock(String key, String token) {
        try {
            return "OK".equalsIgnoreCase(commands().set(key, token,
                    SetArgs.Builder.nx().px(LOCK_TTL.toMillis())));
        } catch (RuntimeException exception) {
            failConnection(exception);
            return false;
        }
    }

    private void unlock(String key, String token) {
        try {
            commands().eval(UNLOCK_SCRIPT, ScriptOutputType.INTEGER, new String[] {key}, token);
        } catch (RuntimeException exception) {
            failConnection(exception);
        }
    }

    private Duration jittered(Duration base) {
        long millis = Math.max(1L, base.toMillis());
        long jitter = ThreadLocalRandom.current().nextLong(0, Math.max(2L, millis / 5 + 1L));
        return Duration.ofMillis(millis + jitter);
    }

    private boolean available() {
        return System.nanoTime() >= unavailableUntilNanos;
    }

    private void failConnection(RuntimeException exception) {
        markUnavailable();
        errors.increment();
        closeConnection();
        LOGGER.debug("Catalog cache Redis failure type={}", exception.getClass().getSimpleName());
    }

    private void markUnavailable() {
        unavailableUntilNanos = System.nanoTime() + UNAVAILABLE_WINDOW.toNanos();
    }

    private synchronized void closeConnection() {
        StatefulRedisConnection<String, String> current = connection;
        connection = null;
        if (current != null) {
            try {
                current.close();
            } catch (RuntimeException ignored) {
                // 연결 정리 실패가 원래 Redis 오류 응답을 덮지 않게 한다. 다음 요청이 새 연결을 만든다.
            }
        }
    }

    private static void sleep() {
        try {
            Thread.sleep(WAIT_MILLIS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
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
