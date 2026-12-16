package com.atlas.application.provider.admission;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.application.config.StockAdmissionGateConfiguration;
import com.atlas.order.exception.LocationClientException;
import com.atlas.order.exception.OrderException;
import com.atlas.order.service.LocationClient;
import com.atlas.order.dto.request.StockClaimRequest;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
class StockAdmissionGateTest {

    private static final UUID LOCATION = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID SELLER = UUID.fromString("00000000-0000-0000-0000-0000000000a1");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);

    private final List<RedisClient> clients = new ArrayList<>();

    @AfterEach
    void shutdownClients() {
        clients.forEach(RedisClient::shutdown);
        clients.clear();
    }

    /**
     * 명령 timeout을 넉넉히 둔다. 운영 기본값(200ms)은 연결 초기화 핸드셰이크까지 덮는다. 호스트가 바쁘면 첫 호출이
     * timeout으로 fail-open(통과)되고, 테스트에서는 "거절돼야 하는 요청이 통과했다"는 단정 실패로 나타난다(EXP-099).
     */
    private StockAdmissionGate gate(String uri, LocationClient inventory) {
        return gate(uri, inventory, new SimpleMeterRegistry());
    }

    private StockAdmissionGate gate(String uri, LocationClient inventory, SimpleMeterRegistry meters) {
        RedisClient client = new StockAdmissionGateConfiguration().admissionGateRedisClient(uri, Duration.ofSeconds(30));
        clients.add(client);
        return new StockAdmissionGate(inventory, meters, client,
                Duration.ofMinutes(5), Duration.ofMinutes(5), Duration.ofSeconds(2), true);
    }

    @Test
    void concurrentAdmissionNeverExceedsTheSeededQuantityAndReplayDoesNotDoubleCharge() throws Exception {
        LocationClient inventory = mock(LocationClient.class);
        when(inventory.availableStock(any(), any(), anyString())).thenReturn(100L);
        StockAdmissionGate gate = gate("redis://" + REDIS.getHost() + ":" + REDIS.getFirstMappedPort(), inventory);
        String sku = "hot-" + UUID.randomUUID();
        List<StockClaimRequest> claim = List.of(new StockClaimRequest(LOCATION, SELLER, sku, 1));

        AtomicInteger admitted = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(64);
        try {
            List<Future<?>> calls = new ArrayList<>();
            for (int i = 0; i < 1_000; i++) {
                String key = "order-" + i;
                calls.add(pool.submit(() -> {
                    if (gate.admit(key, claim)) {
                        admitted.incrementAndGet();
                    }
                }));
            }
            for (Future<?> call : calls) {
                call.get();
            }
        } finally {
            pool.shutdownNow();
        }

        // 1,000건이 동시에 와도 시드한 100을 넘겨 통과시키지 않는다. 시드는 SKU당 한 번만 원격에서 읽는다.
        assertThat(admitted.get()).isEqualTo(100);
        verify(inventory, times(1)).availableStock(any(), any(), anyString());
        // 같은 key의 재시도는 처음 판정을 그대로 돌려주고 수량을 다시 차감하지 않는다.
        assertThat(gate.admit("order-0", claim)).isEqualTo(gate.admit("order-0", claim));
        assertThat(gate.admit("order-late", claim)).isFalse();
        gate.destroy();
    }

    @Test
    void releaseReturnsQuantityOnceAndConfirmedAdmissionsAreNeverReturned() {
        LocationClient inventory = mock(LocationClient.class);
        when(inventory.availableStock(any(), any(), anyString())).thenReturn(2L);
        StockAdmissionGate gate = gate("redis://" + REDIS.getHost() + ":" + REDIS.getFirstMappedPort(), inventory);
        List<StockClaimRequest> one = List.of(new StockClaimRequest(LOCATION, SELLER, "ret-" + UUID.randomUUID(), 1));

        assertThat(gate.admit("a", one)).isTrue();
        assertThat(gate.admit("b", one)).isTrue();
        assertThat(gate.admit("c", one)).isFalse();

        // 예약이 실패·취소된 a는 수량을 돌려주고, 같은 key를 다시 release해도 두 번 돌려주지 않는다.
        gate.release("a");
        gate.release("a");
        assertThat(gate.admit("d", one)).isTrue();
        assertThat(gate.admit("e", one)).isFalse();

        // 예약이 확정된 b는 release가 와도 돌려주지 않는다(이미 판매 재고로 잡혔다).
        gate.confirm("b");
        gate.release("b");
        assertThat(gate.admit("f", one)).isFalse();
        gate.destroy();
    }

    /**
     * 명령 timeout은 연결 오류와 다른 사유로 센다. 서버를 {@code CLIENT PAUSE}로 멈추면 이미 연결된 명령이
     * 결정적으로 timeout 된다(호스트 부하에 기대지 않는다).
     */
    @Test
    void commandTimeoutIsCountedAsTimeoutNotAsConnectionError() {
        String uri = "redis://" + REDIS.getHost() + ":" + REDIS.getFirstMappedPort();
        LocationClient inventory = mock(LocationClient.class);
        when(inventory.availableStock(any(), any(), anyString())).thenReturn(100L);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        RedisClient shortTimeoutClient = new StockAdmissionGateConfiguration()
                .admissionGateRedisClient(uri, Duration.ofMillis(300));
        RedisClient adminClient = new StockAdmissionGateConfiguration()
                .admissionGateRedisClient(uri, Duration.ofSeconds(30));
        clients.add(shortTimeoutClient);
        clients.add(adminClient);
        StockAdmissionGate gate = new StockAdmissionGate(inventory, meters, shortTimeoutClient,
                Duration.ofMinutes(5), Duration.ofMinutes(5), Duration.ofSeconds(2), true);
        List<StockClaimRequest> claim = List.of(
                new StockClaimRequest(LOCATION, SELLER, "timeout-" + UUID.randomUUID(), 1));
        assertThat(gate.admit("warm-" + UUID.randomUUID(), claim)).isTrue();
        assertThat(meters.get("atlas.order.admission.gate").tag("result", "admitted").counter().count())
                .isEqualTo(1);

        try (StatefulRedisConnection<String, String> admin = adminClient.connect()) {
            // 다른 시험이 같은 컨테이너를 쓰므로 멈춤은 짧게 두고 스스로 풀리게 한다(300ms timeout보다 길면 충분).
            admin.sync().clientPause(1_500);
            assertThat(gate.admit("paused-" + UUID.randomUUID(), claim)).isTrue();
        }

        assertThat(failOpenCount(meters, "timeout")).isEqualTo(1);
        assertThat(failOpenCount(meters, "error")).isZero();
        gate.destroy();
    }

    @Test
    void unreachableRedisRejectsWhenFailClosed() {
        LocationClient inventory = mock(LocationClient.class);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        RedisClient client = new StockAdmissionGateConfiguration()
                .admissionGateRedisClient("redis://127.0.0.1:1", Duration.ofMillis(300));
        clients.add(client);
        StockAdmissionGate gate = new StockAdmissionGate(inventory, meters, client,
                Duration.ofMinutes(5), Duration.ofMinutes(5), Duration.ofSeconds(2), false);

        List<StockClaimRequest> claim = List.of(new StockClaimRequest(LOCATION, SELLER, "sku", 1));
        assertThatThrownBy(() -> gate.admit("order-x", claim))
                .isInstanceOfSatisfying(OrderException.class,
                        exception -> assertThat(exception.code()).isEqualTo(OrderException.Code.INVENTORY_UNAVAILABLE));
        long started = System.nanoTime();
        for (int i = 0; i < 200; i++) {
            int order = i;
            assertThatThrownBy(() -> gate.admit("order-" + order, claim))
                    .isInstanceOf(OrderException.class);
        }
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(500));
        assertThat(meters.get("atlas.order.admission.gate").tag("result", "fail_closed").counter().count())
                .isEqualTo(201);
        gate.destroy();
    }

    @Test
    void settleSkipsWhileBreakerIsOpen() throws Exception {
        String uri = "redis://" + REDIS.getHost() + ":" + REDIS.getFirstMappedPort();
        LocationClient inventory = mock(LocationClient.class);
        when(inventory.availableStock(any(), any(), anyString())).thenReturn(100L);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        RedisClient shortTimeoutClient = new StockAdmissionGateConfiguration()
                .admissionGateRedisClient(uri, Duration.ofMillis(200));
        RedisClient adminClient = new StockAdmissionGateConfiguration()
                .admissionGateRedisClient(uri, Duration.ofSeconds(30));
        clients.add(shortTimeoutClient);
        clients.add(adminClient);
        StockAdmissionGate gate = new StockAdmissionGate(inventory, meters, shortTimeoutClient,
                Duration.ofMinutes(5), Duration.ofMinutes(5), Duration.ofMillis(100), true);
        List<StockClaimRequest> claim = List.of(
                new StockClaimRequest(LOCATION, SELLER, "settle-" + UUID.randomUUID(), 1));
        String key = "settle-" + UUID.randomUUID();
        assertThat(gate.admit(key, claim)).isTrue();

        try (StatefulRedisConnection<String, String> admin = adminClient.connect()) {
            admin.sync().clientPause(1_500);
            assertThat(gate.admit("open-" + UUID.randomUUID(), claim)).isTrue();
            long started = System.nanoTime();
            for (int i = 0; i < 50; i++) {
                gate.confirm(key + "-" + i);
                gate.release(key + "-" + i);
            }
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(300));
        }

        assertThat(meters.get("atlas.order.admission.gate.settle").tag("result", "skipped").counter().count())
                .isEqualTo(100);
        gate.destroy();
    }

    @Test
    void breakerHalfOpenAllowsOnlyOneProbe() throws Exception {
        String uri = "redis://" + REDIS.getHost() + ":" + REDIS.getFirstMappedPort();
        LocationClient inventory = mock(LocationClient.class);
        when(inventory.availableStock(any(), any(), anyString())).thenReturn(100L);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        RedisClient shortTimeoutClient = new StockAdmissionGateConfiguration()
                .admissionGateRedisClient(uri, Duration.ofMillis(200));
        RedisClient adminClient = new StockAdmissionGateConfiguration()
                .admissionGateRedisClient(uri, Duration.ofSeconds(30));
        clients.add(shortTimeoutClient);
        clients.add(adminClient);
        StockAdmissionGate gate = new StockAdmissionGate(inventory, meters, shortTimeoutClient,
                Duration.ofMinutes(5), Duration.ofMinutes(5), Duration.ofMillis(100), true);
        List<StockClaimRequest> claim = List.of(
                new StockClaimRequest(LOCATION, SELLER, "half-open-" + UUID.randomUUID(), 1));
        assertThat(gate.admit("warm-" + UUID.randomUUID(), claim)).isTrue();

        try (StatefulRedisConnection<String, String> admin = adminClient.connect()) {
            admin.sync().clientPause(1_500);
            assertThat(gate.admit("open-" + UUID.randomUUID(), claim)).isTrue();
            assertThat(failOpenCount(meters, "timeout")).isEqualTo(1);
            Thread.sleep(150);
            int callers = 8;
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(callers);
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return gate.admit("probe-" + UUID.randomUUID(), claim);
                }));
            }
            start.countDown();
            for (Future<Boolean> future : futures) {
                assertThat(future.get(5, TimeUnit.SECONDS)).isTrue();
            }
            pool.shutdownNow();
        }

        // 최초 timeout 1건 + half-open probe 1건만 Redis를 기다린다. 나머지는 half_open 사유로 즉시 우회한다.
        assertThat(failOpenCount(meters, "timeout")).isEqualTo(2);
        assertThat(failOpenCount(meters, "half_open")).isGreaterThanOrEqualTo(1);
        gate.destroy();
    }

    @Test
    void breakerClosesAfterRedisRecoversAndHalfOpenProbeSucceeds() throws Exception {
        String uri = "redis://" + REDIS.getHost() + ":" + REDIS.getFirstMappedPort();
        LocationClient inventory = mock(LocationClient.class);
        when(inventory.availableStock(any(), any(), anyString())).thenReturn(100L);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        RedisClient shortTimeoutClient = new StockAdmissionGateConfiguration()
                .admissionGateRedisClient(uri, Duration.ofMillis(200));
        RedisClient adminClient = new StockAdmissionGateConfiguration()
                .admissionGateRedisClient(uri, Duration.ofSeconds(30));
        clients.add(shortTimeoutClient);
        clients.add(adminClient);
        StockAdmissionGate gate = new StockAdmissionGate(inventory, meters, shortTimeoutClient,
                Duration.ofMinutes(5), Duration.ofMinutes(5), Duration.ofMillis(100), true);
        List<StockClaimRequest> claim = List.of(
                new StockClaimRequest(LOCATION, SELLER, "recover-" + UUID.randomUUID(), 1));
        assertThat(gate.admit("warm-" + UUID.randomUUID(), claim)).isTrue();

        try (StatefulRedisConnection<String, String> admin = adminClient.connect()) {
            admin.sync().clientPause(1_000);
            assertThat(gate.admit("open-" + UUID.randomUUID(), claim)).isTrue();
        }
        assertThat(failOpenCount(meters, "timeout")).isEqualTo(1);
        Thread.sleep(1_200);

        assertThat(gate.admit("probe-" + UUID.randomUUID(), claim)).isTrue();
        double breakerOpenAfterRecovery = failOpenCount(meters, "breaker_open");
        double settleSkippedAfterRecovery = meters.get("atlas.order.admission.gate.settle")
                .tag("result", "skipped").counter().count();
        for (int i = 0; i < 20; i++) {
            String key = "after-recovery-" + i;
            assertThat(gate.admit(key, claim)).isTrue();
            gate.confirm(key);
            gate.release(key);
        }
        assertThat(failOpenCount(meters, "breaker_open")).isEqualTo(breakerOpenAfterRecovery);
        assertThat(meters.get("atlas.order.admission.gate.settle").tag("result", "skipped").counter().count())
                .isEqualTo(settleSkippedAfterRecovery);
        gate.destroy();
    }

    @Test
    void unreachableRedisFallsThroughInsteadOfRejectingOrders() {
        LocationClient inventory = mock(LocationClient.class);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        StockAdmissionGate gate = gate("redis://127.0.0.1:1", inventory, meters);

        // 판단할 수 없으면 거절하지 않는다. 정본 검증(location의 조건부 UPDATE)이 뒤에 남아 있다.
        List<StockClaimRequest> claim = List.of(new StockClaimRequest(LOCATION, SELLER, "sku", 1));
        assertThat(gate.admit("order-x", claim)).isTrue();
        // 한 번 실패하면 cool-down 동안은 Redis를 건드리지 않으므로 요청마다 timeout을 기다리지 않는다.
        long started = System.nanoTime();
        for (int i = 0; i < 200; i++) {
            assertThat(gate.admit("order-" + i, claim)).isTrue();
        }
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(500));
        // 통과한 이유를 구분한다: 처음 한 번은 연결 오류, 이후 200번은 breaker가 열려 있어서다.
        assertThat(failOpenCount(meters, "error")).isEqualTo(1);
        assertThat(failOpenCount(meters, "breaker_open")).isEqualTo(200);
        assertThat(meters.get("atlas.order.admission.gate").tag("result", "fail_open").counter().count())
                .isEqualTo(201);
        gate.destroy();
    }

    @Test
    void inventoryLookupFailureDoesNotOpenTheRedisBreaker() {
        LocationClient inventory = mock(LocationClient.class);
        String sku = "location-fail-" + UUID.randomUUID();
        when(inventory.availableStock(any(), any(), eq(sku)))
                .thenThrow(new LocationClientException(LocationClientException.Failure.RETRYABLE_UNKNOWN,
                        "INVENTORY_UNAVAILABLE", "location down"))
                .thenReturn(5L);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        StockAdmissionGate gate = gate("redis://" + REDIS.getHost() + ":" + REDIS.getFirstMappedPort(), inventory,
                meters);
        String key = "order-location-fail-" + UUID.randomUUID();
        List<StockClaimRequest> claim = List.of(new StockClaimRequest(LOCATION, SELLER, sku, 1));

        assertThat(gate.admit(key, claim)).isTrue();
        assertThat(failOpenCount(meters, "location_unavailable")).isEqualTo(1);
        assertThat(failOpenCount(meters, "breaker_open")).isZero();

        // Redis breaker가 열리지 않았으므로 다음 요청은 정상적으로 시드되고 승인된다.
        assertThat(gate.admit("order-recovered-" + UUID.randomUUID(), claim)).isTrue();
        assertThat(failOpenCount(meters, "location_unavailable")).isEqualTo(1);
        verify(inventory, times(2)).availableStock(any(), any(), eq(sku));
        gate.destroy();
    }

    @Test
    void manySkusSharingSeedLockStripesAreEachSeededOnceAndAdmitOnlyTheirStock() throws Exception {
        LocationClient inventory = mock(LocationClient.class);
        when(inventory.availableStock(any(), any(), anyString())).thenReturn(1L);
        StockAdmissionGate gate = gate("redis://" + REDIS.getHost() + ":" + REDIS.getFirstMappedPort(), inventory);
        // stripe 수(256)보다 많은 SKU로 서로 다른 SKU가 같은 lock을 공유하는 경우를 만든다.
        int skuCount = 600;
        String run = UUID.randomUUID().toString();
        AtomicInteger admitted = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(32);
        try {
            List<Future<?>> calls = new ArrayList<>();
            for (int sku = 0; sku < skuCount; sku++) {
                List<StockClaimRequest> claim = List.of(new StockClaimRequest(LOCATION, SELLER, "stripe-" + run + "-" + sku, 1));
                for (int buyer = 0; buyer < 4; buyer++) {
                    String key = "order-" + run + "-" + sku + "-" + buyer;
                    calls.add(pool.submit(() -> {
                        if (gate.admit(key, claim)) {
                            admitted.incrementAndGet();
                        }
                    }));
                }
            }
            for (Future<?> call : calls) {
                call.get();
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(admitted.get()).isEqualTo(skuCount);
        verify(inventory, times(skuCount)).availableStock(any(), any(), anyString());
        gate.destroy();
    }

    @Test
    void pendingQuantityUsesStockTtlAndIsDeletedWhenReleased() {
        String uri = "redis://" + REDIS.getHost() + ":" + REDIS.getFirstMappedPort();
        LocationClient inventory = mock(LocationClient.class);
        String sku = "pending-" + UUID.randomUUID();
        when(inventory.availableStock(any(), any(), eq(sku))).thenReturn(5L);
        RedisClient client = new StockAdmissionGateConfiguration()
                .admissionGateRedisClient(uri, Duration.ofSeconds(30));
        clients.add(client);
        StockAdmissionGate gate = new StockAdmissionGate(inventory, new SimpleMeterRegistry(), client,
                Duration.ofSeconds(2), Duration.ofMinutes(5), Duration.ofSeconds(2), true);
        List<StockClaimRequest> claim = List.of(new StockClaimRequest(LOCATION, SELLER, sku, 1));
        String key = "pending-order-" + UUID.randomUUID();
        String stockKey = "atlas:adm:stock:" + LOCATION + ":" + SELLER + ":" + sku;
        String pendingKey = "atlas:adm:pend:" + stockKey;

        assertThat(gate.admit(key, claim)).isTrue();

        try (StatefulRedisConnection<String, String> admin = client.connect()) {
            long pendingTtl = admin.sync().pttl(pendingKey);
            long decisionTtl = admin.sync().pttl("atlas:adm:decision:" + key);
            assertThat(pendingTtl).isGreaterThan(0).isLessThanOrEqualTo(2_000);
            assertThat(decisionTtl).isGreaterThan(250_000);
            assertThat(admin.sync().exists(pendingKey)).isEqualTo(1L);

            gate.release(key);

            assertThat(admin.sync().exists(pendingKey)).isZero();
        }
        gate.destroy();
    }

    private static double failOpenCount(SimpleMeterRegistry meters, String reason) {
        return meters.get("atlas.order.admission.gate.fail_open").tag("reason", reason).counter().count();
    }
}
