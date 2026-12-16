package com.atlas.application.filter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.application.config.GlobalLoadSheddingConfiguration.GlobalLoadSheddingProperties;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
class RedisGlobalConcurrencyGateTest {
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);

    private final List<RedisClient> clients = new ArrayList<>();

    @BeforeEach
    void clear() {
        RedisClient client = client();
        client.connect().sync().flushall();
    }

    @AfterEach
    void shutdown() {
        clients.forEach(RedisClient::shutdown);
    }

    @Test
    void twoGateInstancesShareOnePriorityBudget() {
        RedisGlobalConcurrencyGate first = gate(properties(true, 2, 1, Duration.ofSeconds(10)));
        RedisGlobalConcurrencyGate second = gate(properties(true, 2, 1, Duration.ofSeconds(10)));

        GlobalConcurrencyGate.Permit firstPermit = first.tryAcquire(RequestPriority.CRITICAL);
        GlobalConcurrencyGate.Permit secondPermit = first.tryAcquire(RequestPriority.CRITICAL);
        GlobalConcurrencyGate.Permit third = second.tryAcquire(RequestPriority.CRITICAL);

        assertThat(firstPermit.status()).isEqualTo(GlobalConcurrencyGate.Status.ADMITTED);
        assertThat(secondPermit.status()).isEqualTo(GlobalConcurrencyGate.Status.ADMITTED);
        assertThat(third.status()).isEqualTo(GlobalConcurrencyGate.Status.REJECTED);

        first.release(RequestPriority.CRITICAL, firstPermit.token());
        assertThat(second.tryAcquire(RequestPriority.CRITICAL).status())
                .isEqualTo(GlobalConcurrencyGate.Status.ADMITTED);
    }

    @Test
    void onlyCriticalAndHighUseGlobalBudget() {
        RedisGlobalConcurrencyGate gate = gate(properties(true, 1, 1, Duration.ofSeconds(10)));

        assertThat(gate.tryAcquire(RequestPriority.NORMAL).status())
                .isEqualTo(GlobalConcurrencyGate.Status.NOT_APPLICABLE);
        assertThat(gate.tryAcquire(RequestPriority.LOW).status())
                .isEqualTo(GlobalConcurrencyGate.Status.NOT_APPLICABLE);
    }

    @Test
    void expiredLeaseIsReclaimed() throws InterruptedException {
        RedisGlobalConcurrencyGate gate = gate(properties(true, 1, 1, Duration.ofMillis(100)));
        assertThat(gate.tryAcquire(RequestPriority.HIGH).status()).isEqualTo(GlobalConcurrencyGate.Status.ADMITTED);

        Thread.sleep(250);

        assertThat(gate.tryAcquire(RequestPriority.HIGH).status()).isEqualTo(GlobalConcurrencyGate.Status.ADMITTED);
    }

    @Test
    void unavailableRedisFollowsFailOpenPolicy() {
        GlobalLoadSheddingProperties properties = new GlobalLoadSheddingProperties(true,
                "redis://127.0.0.1:1", Duration.ofMillis(50), Duration.ofSeconds(1), 1, 1, true,
                Duration.ofMillis(100));
        RedisClient client = RedisClient.create("redis://127.0.0.1:1");
        clients.add(client);
        RedisGlobalConcurrencyGate gate = new RedisGlobalConcurrencyGate(properties, client, new SimpleMeterRegistry());

        assertThat(gate.tryAcquire(RequestPriority.CRITICAL).status())
                .isEqualTo(GlobalConcurrencyGate.Status.ADMITTED);
    }

    @Test
    void unavailableRedisCanFailClosed() {
        GlobalLoadSheddingProperties properties = new GlobalLoadSheddingProperties(true,
                "redis://127.0.0.1:1", Duration.ofMillis(50), Duration.ofSeconds(1), 1, 1, false,
                Duration.ofMillis(100));
        RedisClient client = RedisClient.create("redis://127.0.0.1:1");
        clients.add(client);
        RedisGlobalConcurrencyGate gate = new RedisGlobalConcurrencyGate(properties, client, new SimpleMeterRegistry());

        assertThat(gate.tryAcquire(RequestPriority.CRITICAL).status())
                .isEqualTo(GlobalConcurrencyGate.Status.UNAVAILABLE);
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
        GlobalLoadSheddingProperties properties = new GlobalLoadSheddingProperties(true,
                "redis://127.0.0.1:1", Duration.ofMillis(50), Duration.ofSeconds(1), 1, 1, true,
                Duration.ofSeconds(10));
        RedisGlobalConcurrencyGate gate = new RedisGlobalConcurrencyGate(properties, client, new SimpleMeterRegistry());

        assertThat(gate.tryAcquire(RequestPriority.CRITICAL).status())
                .isEqualTo(GlobalConcurrencyGate.Status.ADMITTED);
        verify(connection).close();

        gate.release(RequestPriority.CRITICAL, "token");
        verify(commands, times(1)).eval(anyString(), eq(ScriptOutputType.INTEGER),
                any(String[].class), any(String[].class));
    }

    private RedisGlobalConcurrencyGate gate(GlobalLoadSheddingProperties properties) {
        return new RedisGlobalConcurrencyGate(properties, client(), new SimpleMeterRegistry());
    }

    private RedisClient client() {
        RedisClient client = RedisClient.create("redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379));
        clients.add(client);
        return client;
    }

    private static GlobalLoadSheddingProperties properties(boolean enabled, int critical, int high,
            Duration lease) {
        return new GlobalLoadSheddingProperties(enabled,
                "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379),
                Duration.ofMillis(500), lease, critical, high, true, Duration.ofMillis(100));
    }
}
