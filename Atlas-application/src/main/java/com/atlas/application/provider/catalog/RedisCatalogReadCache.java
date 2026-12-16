package com.atlas.application.provider.catalog;

import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.catalog.service.CatalogReadCache;
import io.lettuce.core.KeyValue;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisException;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.SetArgs;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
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
    // 만료 직후 첫 쓰기가 INCR로 1을 복원하면 잔존한 이전 세대와 충돌한다.
    private static final String INVALIDATE_SCRIPT = """
            if redis.call('exists', KEYS[1]) == 0 then
              redis.call('set', KEYS[1], ARGV[1])
            else
              redis.call('incr', KEYS[1])
            end
            return 1
            """;
    // 순위의 관찰 세대와 선점권을 저장과 같은 연산으로 확인한다. 단일 Redis에서만 사용한다.
    private static final String STORE_RANK_SCRIPT = """
            if redis.call('get', KEYS[1]) ~= ARGV[1] then return -1 end
            local owner = redis.call('get', KEYS[2])
            if not owner then return -2 end
            if owner ~= ARGV[2] then return -3 end
            redis.call('psetex', KEYS[3], ARGV[3], ARGV[4])
            return 1
            """;
    private final RedisClient client;
    private final ObjectMapper mapper;
    private final Duration ttl;
    private final boolean saleFreshness;
    private final Counter hits;
    private final Counter misses;
    private final Counter errors;
    private final Counter invalidations;
    private final Counter singleFlightLeader;
    private final Counter singleFlightWait;
    private final Counter singleFlightFallback;
    private final Counter filterBypass;
    private final Counter disconnectedBypass;
    private final Counter generationRejected;
    private final Counter expiredRejected;
    private final Counter lockRejected;
    private volatile StatefulRedisConnection<String, String> connection;
    private volatile long unavailableUntilNanos;

    public RedisCatalogReadCache(RedisClient client, ObjectMapper mapper, Duration ttl, MeterRegistry meters) {
        this(client, mapper, ttl, meters, false);
    }

    public RedisCatalogReadCache(RedisClient client, ObjectMapper mapper, Duration ttl, MeterRegistry meters,
            boolean saleFreshness) {
        if (ttl == null || ttl.toMillis() < 1) {
            throw new IllegalArgumentException("Catalog cache TTL must be at least 1 millisecond");
        }
        this.client = client;
        this.mapper = mapper;
        this.ttl = ttl;
        this.saleFreshness = saleFreshness;
        this.hits = Counter.builder("atlas.catalog.read_cache.hit").register(meters);
        this.misses = Counter.builder("atlas.catalog.read_cache.miss").register(meters);
        this.errors = Counter.builder("atlas.catalog.read_cache.error").register(meters);
        this.invalidations = Counter.builder("atlas.catalog.read_cache.invalidate").register(meters);
        this.singleFlightLeader = Counter.builder("atlas.catalog.read_cache.singleflight.leader").register(meters);
        this.singleFlightWait = Counter.builder("atlas.catalog.read_cache.singleflight.wait").register(meters);
        this.singleFlightFallback = Counter.builder("atlas.catalog.read_cache.singleflight.fallback").register(meters);
        this.filterBypass = meters.counter("atlas.catalog.read_cache.bypass", "reason", "filter");
        this.disconnectedBypass = meters.counter("atlas.catalog.read_cache.bypass", "reason", "unavailable");
        this.generationRejected = meters.counter("atlas.catalog.read_cache.store_rejected", "reason", "generation");
        this.expiredRejected = meters.counter("atlas.catalog.read_cache.store_rejected", "reason", "expired");
        this.lockRejected = meters.counter("atlas.catalog.read_cache.store_rejected", "reason", "lock_lost");
    }

    @Override
    public void recordPriceFilterBypass() {
        filterBypass.increment();
    }

    @Override
    public Duration ttl() {
        return ttl;
    }

    @Override
    public long version() {
        if (!available()) {
            disconnectedBypass.increment();
            return 0L;
        }
        try {
            String value = commands().get(VERSION_KEY);
            if (value != null) return Long.parseLong(value);
            // 같은 밀리초에 삭제·복귀하는 경우에도 시각만으로 이전 세대를 복원하지 않는다.
            String candidate = saleFreshness ? freshGeneration() : Long.toString(System.currentTimeMillis());
            if ("OK".equalsIgnoreCase(commands().set(VERSION_KEY, candidate, SetArgs.Builder.nx()))) {
                return Long.parseLong(candidate);
            }
            String initialized = commands().get(VERSION_KEY);
            if (initialized != null) return Long.parseLong(initialized);
            // NX 경합 직후 세대 key까지 유실됐다면 확인 안 된 세대를 사용하지 않는다.
            disconnectedBypass.increment();
            return 0L;
        } catch (RuntimeException exception) {
            failConnection(exception);
            disconnectedBypass.increment();
            return 0L;
        }
    }

    @Override
    public Optional<CatalogResponse.ProductListingPage> find(String key) {
        return find(key, null);
    }

    private Optional<CatalogResponse.ProductListingPage> find(String key, Long generation) {
        if (!available()) return Optional.empty();
        String value;
        try {
            if (generation == null) {
                value = commands().get(key);
            } else {
                List<KeyValue<String, String>> pair = commands().mget(VERSION_KEY, key);
                value = pair.getFirst().hasValue() && generation.toString().equals(pair.getFirst().getValue())
                        && pair.getLast().hasValue() ? pair.getLast().getValue() : null;
            }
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
            if (page == null || generation != null && (page.nextCursor() != null
                    || page.items().stream().anyMatch(item -> !item.variants().isEmpty()))) {
                throw new IllegalArgumentException("Invalid search metadata");
            }
            hits.increment();
            return Optional.of(page);
        } catch (RuntimeException invalidPayload) {
            // 깨진 캐시 값은 Redis 연결 장애가 아니다. 연결을 닫지 않고 해당 key만 지운다.
            errors.increment();
            misses.increment();
            try {
                if (generation == null) commands().del(key);
                else commands().eval(UNLOCK_SCRIPT, ScriptOutputType.INTEGER, new String[] {key}, value);
            } catch (RedisException redisFailure) {
                failConnection(redisFailure);
            }
            LOGGER.debug("Catalog cache payload invalid");
            return Optional.empty();
        }
    }

    @Override
    public CatalogResponse.ProductListingPage getOrLoad(String key,
            Supplier<CatalogResponse.ProductListingPage> loader) {
        return load(key, null, loader);
    }

    @Override
    public CatalogResponse.ProductListingPage getOrLoadRank(String key, long generation,
            Supplier<CatalogResponse.ProductListingPage> loader) {
        return load(key, generation, loader);
    }

    private CatalogResponse.ProductListingPage load(String key, Long generation,
            Supplier<CatalogResponse.ProductListingPage> loader) {
        Optional<CatalogResponse.ProductListingPage> cached = find(key, generation);
        if (cached.isPresent()) return cached.get();
        if (!available()) {
            singleFlightFallback.increment();
            return loader.get();
        }
        String token = UUID.randomUUID().toString();
        if (tryLock(key + ":load", token)) {
            singleFlightLeader.increment();
            try {
                cached = find(key, generation);
                if (cached.isPresent()) return cached.get();
                CatalogResponse.ProductListingPage page = loader.get();
                if (generation == null) put(key, page, jittered(ttl));
                else storeRank(key, generation, token, page);
                return page;
            } finally {
                unlock(key + ":load", token);
            }
        }
        for (int attempt = 0; attempt < WAIT_ATTEMPTS; attempt++) {
            singleFlightWait.increment();
            sleep();
            cached = find(key, generation);
            if (cached.isPresent()) return cached.get();
        }
        singleFlightFallback.increment();
        return loader.get();
    }

    private void storeRank(String key, long generation, String token, CatalogResponse.ProductListingPage page) {
        if (!available()) return;
        if (page.nextCursor() != null || page.items().stream().anyMatch(item -> !item.variants().isEmpty())) {
            errors.increment();
            return;
        }
        String json;
        try {
            json = mapper.writeValueAsString(page);
        } catch (RuntimeException serializationFailure) {
            errors.increment();
            return;
        }
        try {
            Long result = commands().eval(STORE_RANK_SCRIPT, ScriptOutputType.INTEGER,
                    new String[] {VERSION_KEY, key + ":load", key}, Long.toString(generation), token,
                    Long.toString(jittered(ttl).toMillis()), json);
            if (result == -1L) generationRejected.increment();
            else if (result == -2L) expiredRejected.increment();
            else if (result == -3L) lockRejected.increment();
        } catch (RuntimeException exception) {
            failConnection(exception);
        }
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

    private static String freshGeneration() {
        // 이후 INCR를 위한 상위 비트 여유를 남긴다. 추적용 식별자이지 보안 토큰이 아니다.
        return Long.toString(ThreadLocalRandom.current().nextLong(1L << 40, 1L << 62));
    }

    private void bumpVersion() {
        if (!available()) return;
        try {
            if (saleFreshness) {
                commands().eval(INVALIDATE_SCRIPT, ScriptOutputType.INTEGER,
                        new String[] {VERSION_KEY}, freshGeneration());
            } else {
                commands().incr(VERSION_KEY);
            }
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
