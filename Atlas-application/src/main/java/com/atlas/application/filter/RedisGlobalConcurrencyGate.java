package com.atlas.application.filter;

import com.atlas.application.config.GlobalLoadSheddingConfiguration.GlobalLoadSheddingProperties;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisCommandTimeoutException;
import io.lettuce.core.RedisException;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Redis sorted set lease로 instance 경계를 넘는 priority별 동시성 예산을 공유한다.
 *
 * <p>score가 만료 시각인 lease를 Lua 한 번으로 정리·확인·추가한다. lease는 요청 종료 시
 * token으로 제거하고, process crash 시 TTL score로 회수한다. Redis 오류는 설정에 따라
 * fail-open(로컬 filter만 적용) 또는 fail-closed(503)다.
 */
public class RedisGlobalConcurrencyGate implements GlobalConcurrencyGate {
    private static final Logger LOGGER = LoggerFactory.getLogger(RedisGlobalConcurrencyGate.class);
    private static final String ACQUIRE_SCRIPT = """
            local time = redis.call('TIME')
            local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
            local lease = tonumber(ARGV[1])
            local limit = tonumber(ARGV[2])
            local token = ARGV[3]
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
            if redis.call('ZCARD', KEYS[1]) >= limit then return 0 end
            redis.call('ZADD', KEYS[1], now + lease, token)
            redis.call('PEXPIRE', KEYS[1], lease * 2)
            return 1
            """;
    private static final String RELEASE_SCRIPT = "return redis.call('ZREM', KEYS[1], ARGV[1])";
    private final GlobalLoadSheddingProperties properties;
    private final RedisClient client;
    private final MeterRegistry meters;
    private final Counter admittedCritical;
    private final Counter admittedHigh;
    private final Counter rejectedCritical;
    private final Counter rejectedHigh;
    private final Counter failedOpen;
    private final Counter failedClosed;
    private volatile StatefulRedisConnection<String, String> connection;
    private volatile boolean breakerOpen;
    private volatile long breakerOpenUntilNanos;

    public RedisGlobalConcurrencyGate(GlobalLoadSheddingProperties properties, RedisClient client,
            MeterRegistry meters) {
        this.properties = Objects.requireNonNull(properties);
        this.client = Objects.requireNonNull(client);
        this.meters = Objects.requireNonNull(meters);
        admittedCritical = counter("critical", "admitted");
        admittedHigh = counter("high", "admitted");
        rejectedCritical = counter("critical", "rejected");
        rejectedHigh = counter("high", "rejected");
        failedOpen = meters.counter("atlas.http.load_shedding.global.failure", "result", "fail_open");
        failedClosed = meters.counter("atlas.http.load_shedding.global.failure", "result", "fail_closed");
    }

    @Override
    public Permit tryAcquire(RequestPriority priority) {
        if (!properties.enabled() || !isGlobalPriority(priority)) return Permit.notApplicable();
        if (breakerOpen && System.nanoTime() - breakerOpenUntilNanos < 0) return failure(priority);
        String token = UUID.randomUUID().toString();
        try {
            Long result = commands().eval(ACQUIRE_SCRIPT, ScriptOutputType.INTEGER,
                    new String[] {key(priority)},
                    Long.toString(properties.leaseDuration().toMillis()),
                    Integer.toString(properties.limit(priority)), token);
            if (result != null && result == 1L) {
                closeBreaker();
                if (priority == RequestPriority.CRITICAL) admittedCritical.increment();
                else admittedHigh.increment();
                return Permit.admitted(token);
            }
            if (priority == RequestPriority.CRITICAL) rejectedCritical.increment();
            else rejectedHigh.increment();
            return Permit.rejected();
        } catch (RedisException exception) {
            openBreaker(exception);
            return failure(priority);
        }
    }

    @Override
    public void release(RequestPriority priority, String token) {
        if (token == null || !isGlobalPriority(priority) || breakerOpen) return;
        try {
            commands().eval(RELEASE_SCRIPT, ScriptOutputType.INTEGER, new String[] {key(priority)}, token);
        } catch (RedisException exception) {
            // lease는 TTL score로 회수된다. 연결을 버리고 breaker를 열어 다음 요청이 오래 기다리지 않게 한다.
            resetConnection();
            openBreaker(exception);
        }
    }

    private Permit failure(RequestPriority priority) {
        if (properties.failOpen()) {
            failedOpen.increment();
            return Permit.admitted(null);
        }
        failedClosed.increment();
        return Permit.unavailable();
    }

    private void openBreaker(RedisException exception) {
        resetConnection();
        breakerOpen = true;
        breakerOpenUntilNanos = System.nanoTime() + properties.breakerCooldown().toNanos();
        LOGGER.warn("Global load shedding Redis unavailable; state={} type={}",
                exception instanceof RedisCommandTimeoutException ? "timeout" : "error",
                exception.getClass().getSimpleName());
    }

    private void closeBreaker() {
        breakerOpen = false;
        breakerOpenUntilNanos = 0;
    }

    private synchronized void resetConnection() {
        StatefulRedisConnection<String, String> current = connection;
        connection = null;
        if (current != null) {
            try {
                current.close();
            } catch (RuntimeException ignored) {
                // 원래 Redis 오류를 덮지 않는다. 다음 요청이 새 연결을 만든다.
            }
        }
    }

    /** application 시작 시 cold connection 비용을 미리 지불한다. 실패는 startup 실패가 아니다. */
    public void warmUp() {
        try {
            connection();
        } catch (RuntimeException exception) {
            LOGGER.debug("Global load shedding Redis warmup failed: {}", exception.getClass().getSimpleName());
        }
    }

    private StatefulRedisConnection<String, String> connection() {
        StatefulRedisConnection<String, String> current = connection;
        if (current != null) return current;
        synchronized (this) {
            if (connection == null) connection = client.connect();
            return connection;
        }
    }

    private RedisCommands<String, String> commands() {
        return connection().sync();
    }

    private Counter counter(String priority, String result) {
        return meters.counter("atlas.http.load_shedding.global", "priority", priority, "result", result);
    }

    private static boolean isGlobalPriority(RequestPriority priority) {
        return priority == RequestPriority.CRITICAL || priority == RequestPriority.HIGH;
    }

    private static String key(RequestPriority priority) {
        return "atlas:load-shedding:global:" + priority.name().toLowerCase();
    }
}
