package com.atlas.application.provider.ad;

import com.atlas.ad.service.AdFrequencyCap;
import com.atlas.application.config.AdFrequencyCapConfiguration.AdFrequencyCapProperties;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisException;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Redis sorted set으로 캠페인·사용자 슬라이딩 윈도 빈도 슬롯을 인스턴스 간 공유한다.
 * 입찰 시 bidId를 만료 score로 넣고, 패배·만료·중복이면 제거한다. Redis 장애는 설정에 따라
 * fail-open(입찰 허용) 또는 fail-closed(입찰 거절)이며 circuit breaker로 매 요청 지연을 피한다.
 */
public class RedisAdFrequencyCap implements AdFrequencyCap {
    private static final Logger LOGGER = LoggerFactory.getLogger(RedisAdFrequencyCap.class);
    private static final String RESERVE_SCRIPT = """
            local time = redis.call('TIME')
            local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
            local ttl = tonumber(ARGV[1])
            local limit = tonumber(ARGV[2])
            local bid = ARGV[3]
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
            if redis.call('ZCARD', KEYS[1]) >= limit then return 0 end
            redis.call('ZADD', KEYS[1], now + ttl, bid)
            redis.call('PEXPIRE', KEYS[1], ttl)
            return 1
            """;
    private static final String RELEASE_SCRIPT = "return redis.call('ZREM', KEYS[1], ARGV[1])";

    private final AdFrequencyCapProperties properties;
    private final MeterRegistry meters;
    private final RedisClient client;
    private final Counter failOpen;
    private final Counter failClosed;
    private volatile StatefulRedisConnection<String, String> connection;
    private volatile boolean breakerOpen;
    private volatile long breakerOpenUntilNanos;

    public RedisAdFrequencyCap(AdFrequencyCapProperties properties, MeterRegistry meters) {
        this(properties, meters, createClient(properties));
    }

    RedisAdFrequencyCap(AdFrequencyCapProperties properties, MeterRegistry meters, RedisClient client) {
        this.properties = Objects.requireNonNull(properties);
        this.meters = Objects.requireNonNull(meters);
        this.client = Objects.requireNonNull(client);
        this.failOpen = meters.counter("atlas.ad.frequency_cap.failure", "result", "fail_open");
        this.failClosed = meters.counter("atlas.ad.frequency_cap.failure", "result", "fail_closed");
    }

    private static RedisClient createClient(AdFrequencyCapProperties properties) {
        RedisURI uri = RedisURI.create(properties.redisUri());
        uri.setTimeout(properties.commandTimeout());
        RedisClient client = RedisClient.create(uri);
        client.setOptions(ClientOptions.builder()
                .socketOptions(SocketOptions.builder().connectTimeout(properties.commandTimeout()).build())
                .build());
        return client;
    }

    @Override
    public boolean tryReserve(String key, String bidId, Duration window, int limit) {
        if (key == null || key.isBlank() || bidId == null || bidId.isBlank() || limit <= 0) return true;
        if (breakerOpen && System.nanoTime() - breakerOpenUntilNanos < 0) return failure();
        try {
            Long result = commands().eval(RESERVE_SCRIPT, ScriptOutputType.INTEGER, new String[] {key},
                    Long.toString(window.toMillis()), Integer.toString(limit), bidId);
            if (result != null && result == 1L) {
                closeBreaker();
                return true;
            }
            return false;
        } catch (RedisException exception) {
            openBreaker(exception);
            return failure();
        }
    }

    @Override
    public void release(String key, String bidId) {
        if (key == null || key.isBlank() || bidId == null || bidId.isBlank() || breakerOpen) return;
        try {
            commands().eval(RELEASE_SCRIPT, ScriptOutputType.INTEGER, new String[] {key}, bidId);
        } catch (RedisException exception) {
            resetConnection();
            openBreaker(exception);
        }
    }

    /** application 시작 시 cold connection 비용을 미리 지불한다. 실패는 startup 실패가 아니다. */
    public void warmUp() {
        try {
            connection();
        } catch (RuntimeException exception) {
            LOGGER.debug("Ad frequency cap Redis warmup failed: {}", exception.getClass().getSimpleName());
        }
    }

    public void close() {
        resetConnection();
        client.shutdown();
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

    private boolean failure() {
        if (properties.failOpen()) {
            failOpen.increment();
            return true;
        }
        failClosed.increment();
        return false;
    }

    private void openBreaker(RedisException exception) {
        resetConnection();
        breakerOpen = true;
        breakerOpenUntilNanos = System.nanoTime() + properties.breakerCooldown().toNanos();
        LOGGER.warn("Ad frequency cap Redis unavailable; type={}", exception.getClass().getSimpleName());
    }

    private void closeBreaker() {
        breakerOpen = false;
        breakerOpenUntilNanos = 0;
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
}
