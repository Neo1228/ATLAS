package com.atlas.application.provider.location;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.order.dto.request.LocationReservationRequest.Item;
import com.atlas.order.exception.LocationClientException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.client.RestClient;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class RemoteLocationClientTest {

    private static final UUID LOCATION = UUID.fromString("00000000-0000-0000-0000-000000000001");

    private MockWebServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = new MockWebServer();
        server.start();
    }

    @AfterEach
    void stopServer() throws IOException {
        server.shutdown();
    }

    @ParameterizedTest
    @ValueSource(strings = {"simple", "jdk"})
    void unknownReservationStatusIsRetryableUnknownInsteadOfAnAnswer(String httpClient) {
        // inventory-location 이 따로 배포되어 이 서비스가 모르는 상태를 먼저 보내도 확정 거절로 보지 않는다.
        server.enqueue(new MockResponse().setResponseCode(201)
                .setHeader("Content-Type", "application/json")
                .setBody("{\"reservationId\":\"" + UUID.randomUUID() + "\",\"status\":\"ON_HOLD\","
                        + "\"expiresAt\":\"" + Instant.now().plusSeconds(120) + "\"}"));
        RemoteLocationClient client = new RemoteLocationClient(RestClient.builder(),
                LOCATION + "=" + server.url("/").toString(), "x".repeat(32),
                Duration.ofSeconds(1), Duration.ofSeconds(2), httpClient, 0, false, 1,
                Duration.ofSeconds(1), Clock.systemUTC(), new SimpleMeterRegistry());

        assertThatThrownBy(() -> client.reserve(LOCATION, UUID.randomUUID(), "order-1:" + LOCATION,
                List.of(new Item(UUID.randomUUID(), "sku-a", 1))))
                .isInstanceOfSatisfying(LocationClientException.class, exception -> {
                    assertThat(exception.failure()).isEqualTo(LocationClientException.Failure.RETRYABLE_UNKNOWN);
                    assertThat(exception.providerCode()).isEqualTo("UNKNOWN_RESERVATION_STATUS");
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"simple", "jdk"})
    void slowTrickleResponseEndsAtTotalRequestDeadline(String httpClient) throws Exception {
        // read-timeout 250ms보다 짧은 간격(100ms)으로 본문을 보내면 per-read timeout은 피하지만
        // 요청 전체 deadline은 250ms에 끊어야 한다.
        server.enqueue(new MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("{\"available\":1}")
                .throttleBody(2, 100, TimeUnit.MILLISECONDS));
        RemoteLocationClient client = new RemoteLocationClient(RestClient.builder(),
                LOCATION + "=" + server.url("/").toString(), "x".repeat(32),
                Duration.ofSeconds(1), Duration.ofMillis(250), httpClient, 0, false, 1,
                Duration.ofSeconds(1), Clock.systemUTC(), new SimpleMeterRegistry());

        assertThatThrownBy(() -> client.availableStock(LOCATION, UUID.randomUUID(), "sku-a"))
                .isInstanceOfSatisfying(LocationClientException.class, exception -> {
                    assertThat(exception.failure()).isEqualTo(LocationClientException.Failure.RETRYABLE_UNKNOWN);
                    assertThat(exception.providerCode()).isEqualTo("INVENTORY_UNAVAILABLE");
                });
    }

    @Test
    void requestAndWorkerThreadsShareTheSameBulkheadLimit() throws Exception {
        // 상한 1: 첫 요청 스레드 호출이 응답을 기다리는 동안 요청 스레드와 복구 worker 모두 보내기 전에 거절된다.
        server.enqueue(new MockResponse().setBodyDelay(1500, TimeUnit.MILLISECONDS).setBody("{\"available\":5}")
                .setHeader("Content-Type", "application/json"));
        server.enqueue(new MockResponse().setBody("{\"available\":7}").setHeader("Content-Type", "application/json"));
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        RemoteLocationClient client = new RemoteLocationClient(RestClient.builder(),
                LOCATION + "=" + server.url("/").toString(), "x".repeat(32),
                Duration.ofSeconds(1), Duration.ofSeconds(5), "simple", 1, false, 1,
                Duration.ofSeconds(1), Clock.systemUTC(), meters);
        UUID seller = UUID.randomUUID();
        ExecutorService threads = Executors.newCachedThreadPool();
        try {
            CountDownLatch held = new CountDownLatch(1);
            Future<Long> holding = threads.submit(() -> {
                RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
                try {
                    held.countDown();
                    return client.availableStock(LOCATION, seller, "sku-a");
                } finally {
                    RequestContextHolder.resetRequestAttributes();
                }
            });
            held.await();
            assertThat(server.takeRequest(5, TimeUnit.SECONDS)).isNotNull();
            Future<Throwable> rejected = threads.submit(() -> {
                RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
                try {
                    client.availableStock(LOCATION, seller, "sku-a");
                    return null;
                } catch (LocationClientException exception) {
                    return exception;
                } finally {
                    RequestContextHolder.resetRequestAttributes();
                }
            });
            assertThat(rejected.get(5, TimeUnit.SECONDS)).isInstanceOfSatisfying(LocationClientException.class, exception -> {
                assertThat(exception.failure()).isEqualTo(LocationClientException.Failure.RETRYABLE_UNKNOWN);
                assertThat(exception.providerCode()).isEqualTo("INVENTORY_BUSY");
            });
            assertThat(server.getRequestCount()).as("rejected call sends nothing").isEqualTo(1);
            assertThatThrownBy(() -> threads.submit(() -> client.availableStock(LOCATION, seller, "sku-a"))
                    .get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(LocationClientException.class)
                    .as("worker thread shares the same limit");
            assertThat(holding.get(5, TimeUnit.SECONDS)).isEqualTo(5L);
            assertThat(meters.get("atlas.inventory.location.bulkhead.rejected").counter().count()).isEqualTo(2.0);
        } finally {
            threads.shutdownNow();
        }
    }
}
