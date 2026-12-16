package com.atlas.application.provider.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.longThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.catalog.dto.response.CatalogResponse;
import io.lettuce.core.KeyValue;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisException;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.SetArgs;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

@SuppressWarnings("unchecked")
class RedisCatalogReadCacheTest {
    private final RedisClient client = mock(RedisClient.class);
    private final StatefulRedisConnection<String, String> connection = mock(StatefulRedisConnection.class);
    private final RedisCommands<String, String> commands = mock(RedisCommands.class);
    private final RedisCatalogReadCache cache = new RedisCatalogReadCache(client,
            JsonMapper.builder().build(), Duration.ofSeconds(2), new SimpleMeterRegistry());

    RedisCatalogReadCacheTest() {
        when(client.connect()).thenReturn(connection);
        when(connection.sync()).thenReturn(commands);
    }

    @Test
    void leaderLoadsOnceAndStoresJitteredTtl() {
        String key = "catalog:search:v1:1:q:null:null:5";
        when(commands.get(anyString())).thenReturn(null);
        when(commands.set(anyString(), anyString(), any(SetArgs.class))).thenReturn("OK");
        when(commands.eval(anyString(), eq(ScriptOutputType.INTEGER), any(String[].class), anyString()))
                .thenReturn(0L);
        AtomicInteger loads = new AtomicInteger();

        CatalogResponse.ProductListingPage page = cache.getOrLoad(key, () -> {
            loads.incrementAndGet();
            return new CatalogResponse.ProductListingPage(List.of(), null);
        });

        assertThat(page.items()).isEmpty();
        assertThat(loads).hasValue(1);
        verify(commands).psetex(eq(key), anyLong(), anyString());
    }

    @Test
    void followerWaitsThenFallsBackWhenLeaderDoesNotFill() {
        String key = "catalog:search:v1:1:follower:null:null:5";
        when(commands.get(anyString())).thenReturn(null);
        when(commands.set(anyString(), anyString(), any(SetArgs.class))).thenReturn(null);
        AtomicInteger loads = new AtomicInteger();

        cache.getOrLoad(key, () -> {
            loads.incrementAndGet();
            return new CatalogResponse.ProductListingPage(List.of(), null);
        });

        assertThat(loads).hasValue(1);
        verify(commands, times(7)).get(key);
        verify(commands, times(1)).set(eq(key + ":load"), anyString(), any(SetArgs.class));
    }

    @Test
    void redisFailureOpensShortCircuitAndFallsBackToLoader() {
        String key = "catalog:search:v1:1:error:null:null:5";
        when(commands.get(anyString())).thenThrow(new RedisException("down"));
        AtomicInteger loads = new AtomicInteger();

        cache.getOrLoad(key, () -> {
            loads.incrementAndGet();
            return new CatalogResponse.ProductListingPage(List.of(), null);
        });
        cache.getOrLoad(key, () -> {
            loads.incrementAndGet();
            return new CatalogResponse.ProductListingPage(List.of(), null);
        });

        assertThat(loads).hasValue(2);
        verify(commands, times(1)).get(anyString());
        verify(connection, times(1)).close();
    }

    @Test
    void versionInitializationDoesNotReviveLegacyVersionOne() {
        when(commands.get("catalog:search:version")).thenReturn(null);
        when(commands.set(eq("catalog:search:version"), anyString(), any(SetArgs.class))).thenReturn("OK");

        assertThat(cache.version()).isGreaterThan(1L);
    }

    @Test
    void losingInitializationAndGenerationTogetherNeverUsesUnconfirmedCandidate() {
        when(commands.get("catalog:search:version")).thenReturn(null);
        when(commands.set(eq("catalog:search:version"), anyString(), any(SetArgs.class))).thenReturn(null);
        RedisCatalogReadCache guarded = new RedisCatalogReadCache(client, JsonMapper.builder().build(),
                Duration.ofSeconds(30), new SimpleMeterRegistry(), true);
        assertThat(guarded.version()).isZero();
        verify(commands, times(2)).get("catalog:search:version");
    }

    @Test
    void defaultInvalidationStillUsesLegacyIncrement() {
        cache.invalidateAfterCommit();
        verify(commands).incr("catalog:search:version");
    }

    @Test
    void invalidCachedPayloadIsDeletedWithoutClosingConnection() {
        String key = "catalog:search:v1:1:bad:null:null:5";
        when(commands.get(key)).thenReturn("{not-json");

        assertThat(cache.find(key)).isEmpty();
        verify(commands).del(key);
        verify(connection, never()).close();
    }

    @Test
    void subSecondTtlUsesMillisecondExpiry() {
        String key = "catalog:search:v1:1:subsecond:null:null:5";
        when(commands.get(anyString())).thenReturn(null);
        when(commands.set(anyString(), anyString(), any(SetArgs.class))).thenReturn("OK");
        when(commands.eval(anyString(), eq(ScriptOutputType.INTEGER), any(String[].class), anyString()))
                .thenReturn(0L);
        RedisCatalogReadCache millis = new RedisCatalogReadCache(client, JsonMapper.builder().build(),
                Duration.ofMillis(500), new SimpleMeterRegistry());

        millis.getOrLoad(key, () -> new CatalogResponse.ProductListingPage(List.of(), null));

        verify(commands).psetex(eq(key), longThat(value -> value > 0 && value <= 600), anyString());
    }

    @Test
    void rankReadRejectsPayloadFromAnObsoleteGenerationEvenIfItStillExists() {
        String key = "catalog:search:v2:40:q:5";
        String version = "catalog:search:version";
        when(commands.mget(version, key)).thenReturn(List.of(KeyValue.just(version, "41"),
                KeyValue.just(key, "{\"items\":[],\"nextCursor\":null}")));
        when(commands.set(eq(key + ":load"), anyString(), any(SetArgs.class))).thenReturn("OK");
        when(commands.eval(anyString(), eq(ScriptOutputType.INTEGER), any(String[].class), any(String[].class)))
                .thenReturn(-1L);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        RedisCatalogReadCache guarded = new RedisCatalogReadCache(client, JsonMapper.builder().build(),
                Duration.ofSeconds(30), meters, true);
        AtomicInteger loads = new AtomicInteger();
        guarded.getOrLoadRank(key, 40L, () -> {
            loads.incrementAndGet();
            return new CatalogResponse.ProductListingPage(List.of(), null);
        });
        assertThat(loads).hasValue(1);
        assertThat(meters.get("atlas.catalog.read_cache.store_rejected").tag("reason", "generation")
                .counter().count()).isEqualTo(1);
        verify(commands, never()).psetex(anyString(), anyLong(), anyString());
    }

    @Test
    void failedRankReadFallsBackToDatabaseWithoutWritingTheResult() {
        String key = "catalog:search:v2:40:q:5";
        when(commands.mget("catalog:search:version", key)).thenThrow(new RedisException("offline"));
        AtomicInteger loads = new AtomicInteger();
        cache.getOrLoadRank(key, 40L, () -> {
            loads.incrementAndGet();
            return new CatalogResponse.ProductListingPage(List.of(), null);
        });
        assertThat(loads).hasValue(1);
        assertThat(cache.version()).isZero();
        verify(commands, never()).set(anyString(), anyString(), any(SetArgs.class));
    }

    @Test
    void redisFailureReconnectsAfterShortCircuitWindow() throws InterruptedException {
        when(commands.get(anyString())).thenThrow(new RedisException("down"));

        cache.version();
        verify(connection, times(1)).close();
        Thread.sleep(1_100);
        cache.version();

        verify(client, times(2)).connect();
    }
}
