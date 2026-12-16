package com.atlas.application.provider.ad;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.application.config.AdFrequencyCapConfiguration.AdFrequencyCapProperties;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisException;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
class RedisAdFrequencyCapTest {
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);

    private final List<RedisAdFrequencyCap> caps = new ArrayList<>();

    @AfterEach
    void close() {
        caps.forEach(RedisAdFrequencyCap::close);
    }

    @Test
    void twoInstancesShareSlidingWindowLimitAndRelease() {
        RedisAdFrequencyCap first = cap(properties(true));
        RedisAdFrequencyCap second = cap(properties(true));
        String key = "atlas:ad:freq:test:" + UUID.randomUUID();

        assertThat(first.tryReserve(key, "bid-1", Duration.ofSeconds(60), 2)).isTrue();
        assertThat(second.tryReserve(key, "bid-2", Duration.ofSeconds(60), 2)).isTrue();
        assertThat(first.tryReserve(key, "bid-3", Duration.ofSeconds(60), 2)).isFalse();

        first.release(key, "bid-1");
        assertThat(second.tryReserve(key, "bid-3", Duration.ofSeconds(60), 2)).isTrue();
    }

    @Test
    void expiredSlotsAreReclaimed() throws InterruptedException {
        RedisAdFrequencyCap cap = cap(properties(true));
        String key = "atlas:ad:freq:expiry:" + UUID.randomUUID();
        assertThat(cap.tryReserve(key, "bid-1", Duration.ofMillis(100), 1)).isTrue();
        assertThat(cap.tryReserve(key, "bid-2", Duration.ofMillis(100), 1)).isFalse();

        Thread.sleep(250);

        assertThat(cap.tryReserve(key, "bid-3", Duration.ofMillis(100), 1)).isTrue();
    }

    @Test
    void unavailableRedisFollowsFailOpenAndClosedPolicy() {
        RedisAdFrequencyCap failOpen = cap(new AdFrequencyCapProperties(true, "redis://127.0.0.1:1",
                Duration.ofMillis(50), true, Duration.ofMillis(100)));
        RedisAdFrequencyCap failClosed = cap(new AdFrequencyCapProperties(true, "redis://127.0.0.1:1",
                Duration.ofMillis(50), false, Duration.ofMillis(100)));

        assertThat(failOpen.tryReserve("key", "bid", Duration.ofSeconds(1), 1)).isTrue();
        assertThat(failClosed.tryReserve("key", "bid", Duration.ofSeconds(1), 1)).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void failureClosesConnectionAndBreakerSkipsRelease() {
        RedisClient client = mock(RedisClient.class);
        StatefulRedisConnection<String, String> connection = mock(StatefulRedisConnection.class);
        RedisCommands<String, String> commands = mock(RedisCommands.class);
        when(client.connect()).thenReturn(connection);
        when(connection.sync()).thenReturn(commands);
        when(commands.eval(anyString(), eq(ScriptOutputType.INTEGER), any(String[].class), any(String[].class)))
                .thenThrow(new RedisException("down"));
        RedisAdFrequencyCap cap = new RedisAdFrequencyCap(
                new AdFrequencyCapProperties(true, "redis://127.0.0.1:1", Duration.ofMillis(50), true,
                        Duration.ofSeconds(10)), new SimpleMeterRegistry(), client);

        assertThat(cap.tryReserve("key", "bid", Duration.ofSeconds(1), 1)).isTrue();
        verify(connection).close();

        cap.release("key", "bid");
        verify(commands, times(1)).eval(anyString(), eq(ScriptOutputType.INTEGER),
                any(String[].class), any(String[].class));
    }

    private RedisAdFrequencyCap cap(AdFrequencyCapProperties properties) {
        RedisAdFrequencyCap cap = new RedisAdFrequencyCap(properties, new SimpleMeterRegistry());
        caps.add(cap);
        return cap;
    }

    private static AdFrequencyCapProperties properties(boolean failOpen) {
        return new AdFrequencyCapProperties(true,
                "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379),
                Duration.ofMillis(500), failOpen, Duration.ofMillis(100));
    }
}
