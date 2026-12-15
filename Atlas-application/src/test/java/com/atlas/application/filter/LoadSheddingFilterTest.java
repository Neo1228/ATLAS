package com.atlas.application.filter;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.application.config.LoadSheddingConfiguration.LoadSheddingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Nested;

class LoadSheddingFilterTest {
    private static final Clock CLOCK = new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.EPOCH;
        }
    };

    @Test
    void admittedRequestReachesTheChain() throws Exception {
        Fixture fixture = fixture(false, 1);
        MockHttpServletRequest request = request("GET", "/api/orders/abc");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        fixture.filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isSameAs(request);
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(fixture.limiter.inFlight(RequestPriority.NORMAL)).isZero();
    }

    @Test
    void saturatedPriorityGets503WithRetryAfter() throws Exception {
        Fixture fixture = fixture(false, 1);
        assertThat(fixture.limiter.tryAcquire(RequestPriority.LOW)).isTrue();

        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        fixture.filter.doFilter(request("GET", "/api/products/1"), response, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getHeader("Retry-After")).isIn("1", "2", "3");
        assertThat(response.getContentAsString()).contains("LOAD_SHED", "LOW");
        assertThat(fixture.meters.counter("atlas.http.load_shedding.requests",
                "priority", "low", "result", "shed").count()).isEqualTo(1);
    }

    @Test
    void criticalRequestWaitsForBoundedPermit() throws Exception {
        Fixture fixture = fixture(false, 1, false, Duration.ofMillis(50));
        assertThat(fixture.limiter.tryAcquire(RequestPriority.CRITICAL)).isTrue();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            executor.submit(() -> {
                try {
                    Thread.sleep(10);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
                fixture.limiter.release(RequestPriority.CRITICAL, 0);
            });
            MockHttpServletResponse response = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            fixture.filter.doFilter(request("POST", "/api/webhooks/paypal"), response, chain);
            assertThat(chain.getRequest()).isNotNull();
            assertThat(response.getStatus()).isEqualTo(200);
        } finally {
            executor.shutdown();
            executor.awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void compactResponseKeepsLoadShedContract() throws Exception {
        Fixture fixture = fixture(false, 1, true);
        assertThat(fixture.limiter.tryAcquire(RequestPriority.LOW)).isTrue();

        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        fixture.filter.doFilter(request("GET", "/api/products/1"), response, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getHeader("Retry-After")).isIn("1", "2", "3");
        assertThat(response.getContentAsString()).contains("LOAD_SHED", "LOW", "/api/products/1");
    }

    @Test
    void dryRunRecordsWouldShedAndLetsTheRequestThrough() throws Exception {
        Fixture fixture = fixture(true, 1);
        assertThat(fixture.limiter.tryAcquire(RequestPriority.LOW)).isTrue();

        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        fixture.filter.doFilter(request("GET", "/api/products/1"), response, chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(fixture.meters.counter("atlas.http.load_shedding.requests",
                "priority", "low", "result", "would_shed").count()).isEqualTo(1);
    }

    @Test
    void actuatorPathIsExempt() throws Exception {
        Fixture fixture = fixture(false, 1);
        assertThat(fixture.limiter.tryAcquire(RequestPriority.LOW)).isTrue();

        MockFilterChain chain = new MockFilterChain();
        fixture.filter.doFilter(request("GET", "/actuator/health"), new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    void globalAdmissionReleasesTokenAfterRequest() throws Exception {
        AtomicInteger releases = new AtomicInteger();
        GlobalConcurrencyGate gate = new GlobalConcurrencyGate() {
            @Override
            public Permit tryAcquire(RequestPriority priority) {
                return Permit.admitted("token-1");
            }

            @Override
            public void release(RequestPriority priority, String token) {
                if ("token-1".equals(token)) releases.incrementAndGet();
            }
        };
        LoadSheddingProperties properties = new LoadSheddingProperties(true, false, 2, 2, 2, 2, 2,
                Duration.ofMillis(500), Duration.ofSeconds(1), 20, 0.9, 1, false, Duration.ZERO);
        AdaptiveConcurrencyLimiter limiter = new AdaptiveConcurrencyLimiter(properties, CLOCK);
        LoadSheddingMetrics metrics = new LoadSheddingMetrics(new SimpleMeterRegistry(), limiter);
        LoadSheddingFilter filter = new LoadSheddingFilter(properties, new RoutePriorityPolicy(), limiter, metrics,
                Optional.of(gate), new ObjectMapper());

        filter.doFilter(request("POST", "/api/webhooks/paypal"), new MockHttpServletResponse(), new MockFilterChain());

        assertThat(releases).hasValue(1);
    }

    @Test
    void globalGateRejectionShedsAndReleasesLocalPermit() throws Exception {
        GlobalConcurrencyGate gate = new GlobalConcurrencyGate() {
            @Override
            public Permit tryAcquire(RequestPriority priority) {
                return Permit.rejected();
            }

            @Override
            public void release(RequestPriority priority, String token) {
            }
        };
        LoadSheddingProperties properties = new LoadSheddingProperties(true, false, 2, 2, 2, 2, 2,
                Duration.ofMillis(500), Duration.ofSeconds(1), 20, 0.9, 1, false, Duration.ZERO);
        AdaptiveConcurrencyLimiter limiter = new AdaptiveConcurrencyLimiter(properties, CLOCK);
        LoadSheddingMetrics metrics = new LoadSheddingMetrics(new SimpleMeterRegistry(), limiter);
        LoadSheddingFilter filter = new LoadSheddingFilter(properties, new RoutePriorityPolicy(), limiter, metrics,
                Optional.of(gate), new ObjectMapper());
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request("POST", "/api/webhooks/paypal"), response, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(limiter.inFlight(RequestPriority.CRITICAL)).isZero();
    }

    @Test
    void criticalRequestStillUsesItsOwnLimit() throws Exception {
        Fixture fixture = fixture(false, 1);
        assertThat(fixture.limiter.tryAcquire(RequestPriority.CRITICAL)).isTrue();

        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        fixture.filter.doFilter(request("POST", "/api/webhooks/paypal"), response, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(503);
    }

    private static Fixture fixture(boolean dryRun, int lowLimit) {
        return fixture(dryRun, lowLimit, false, Duration.ZERO);
    }

    private static Fixture fixture(boolean dryRun, int lowLimit, boolean compactResponse) {
        return fixture(dryRun, lowLimit, compactResponse, Duration.ZERO);
    }

    private static Fixture fixture(boolean dryRun, int lowLimit, boolean compactResponse, Duration criticalWait) {
        LoadSheddingProperties properties = new LoadSheddingProperties(true, dryRun, 1, 1, 1, lowLimit, 1,
                Duration.ofMillis(500), Duration.ofSeconds(1), 20, 0.9, 1, compactResponse, criticalWait);
        AdaptiveConcurrencyLimiter limiter = new AdaptiveConcurrencyLimiter(properties, CLOCK);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        LoadSheddingMetrics metrics = new LoadSheddingMetrics(meters, limiter);
        LoadSheddingFilter filter = new LoadSheddingFilter(properties, new RoutePriorityPolicy(), limiter, metrics,
                Optional.empty(), new ObjectMapper());
        return new Fixture(filter, limiter, meters);
    }

    private static MockHttpServletRequest request(String method, String path) {
        return new MockHttpServletRequest(method, path);
    }

    private record Fixture(LoadSheddingFilter filter, AdaptiveConcurrencyLimiter limiter, SimpleMeterRegistry meters) {
    }

    @Nested
    static class LoadSheddingMetricsTest {

        private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        private final LoadSheddingProperties properties = new LoadSheddingProperties(true, false, 2, 3, 4, 5, 6,
                Duration.ofMillis(500), Duration.ofSeconds(1), 20, 0.9, 1, false, Duration.ZERO);
        private final AdaptiveConcurrencyLimiter limiter = new AdaptiveConcurrencyLimiter(properties, Clock.systemUTC());
        private final LoadSheddingMetrics metrics = new LoadSheddingMetrics(meters, limiter);

        @Test
        void recordsAdmittedShedAndWouldShedByPriority() {
            metrics.recordAdmitted(RequestPriority.CRITICAL, Duration.ofMillis(12));
            metrics.recordShed(RequestPriority.LOW, false);
            metrics.recordShed(RequestPriority.LOW, true);

            assertThat(meters.counter("atlas.http.load_shedding.requests",
                    "priority", "critical", "result", "admitted").count()).isEqualTo(1);
            assertThat(meters.counter("atlas.http.load_shedding.requests",
                    "priority", "low", "result", "shed").count()).isEqualTo(1);
            assertThat(meters.counter("atlas.http.load_shedding.requests",
                    "priority", "low", "result", "would_shed").count()).isEqualTo(1);
            assertThat(meters.get("atlas.http.load_shedding.duration").tag("priority", "critical").timer().count())
                    .isEqualTo(1);
        }

        @Test
        void exposesLimitAndInFlightGaugesForEveryPriority() {
            assertThat(meters.get("atlas.http.load_shedding.limit").tag("priority", "critical").gauge().value())
                    .isEqualTo(2);
            assertThat(meters.get("atlas.http.load_shedding.in_flight").tag("priority", "critical").gauge().value())
                    .isZero();
        }

    }

    @Nested
    static class RoutePriorityPolicyTest {

        private final RoutePriorityPolicy policy = new RoutePriorityPolicy();

        @Test
        void realPaymentCompletionPathsAreCritical() {
            assertThat(priority("POST", "/api/webhooks/paypal")).isEqualTo(RequestPriority.CRITICAL);
            assertThat(priority("POST", "/api/checkouts/abc/payment")).isEqualTo(RequestPriority.CRITICAL);
            assertThat(priority("GET", "/api/checkouts/abc/payment/return")).isEqualTo(RequestPriority.CRITICAL);
            assertThat(priority("POST", "/api/orders/abc/payment")).isEqualTo(RequestPriority.CRITICAL);
            assertThat(priority("GET", "/api/orders/abc/payment/return")).isEqualTo(RequestPriority.CRITICAL);
            assertThat(priority("POST", "/api/campaigns/c/tickets/t/checkout"))
                    .isEqualTo(RequestPriority.CRITICAL);
            assertThat(priority("POST", "/api/internal/order-inventory/reservations"))
                    .isEqualTo(RequestPriority.CRITICAL);
            assertThat(priority("POST", "/api/internal/settlement/payouts/p/approve"))
                    .isEqualTo(RequestPriority.CRITICAL);
        }

        @Test
        void realTransactionStartAndCancelPathsAreHigh() {
            assertThat(priority("POST", "/api/checkouts/abc/reconcile")).isEqualTo(RequestPriority.HIGH);
            assertThat(priority("POST", "/api/checkouts/abc/cancel")).isEqualTo(RequestPriority.HIGH);
            assertThat(priority("POST", "/api/orders/abc/cancel")).isEqualTo(RequestPriority.HIGH);
            assertThat(priority("GET", "/api/orders/abc/payment/cancel")).isEqualTo(RequestPriority.HIGH);
            assertThat(priority("PUT", "/api/buyers/b/cart/items/s/sku")).isEqualTo(RequestPriority.HIGH);
            assertThat(priority("POST", "/api/buyers/b/cart/checkout")).isEqualTo(RequestPriority.HIGH);
            assertThat(priority("POST", "/api/auth/login")).isEqualTo(RequestPriority.HIGH);
            assertThat(priority("POST", "/api/campaigns/c/tickets")).isEqualTo(RequestPriority.HIGH);
            assertThat(priority("POST", "/api/skus/s/sku/queue-tickets")).isEqualTo(RequestPriority.HIGH);
            assertThat(priority("DELETE", "/api/internal/accounts/a/suspension")).isEqualTo(RequestPriority.HIGH);
            assertThat(priority("POST", "/api/internal/order-inventory/reservations/w/release"))
                    .isEqualTo(RequestPriority.HIGH);
        }

        @Test
        void realReadPathsAreNormalLowOrBackground() {
            assertThat(priority("GET", "/api/orders/abc")).isEqualTo(RequestPriority.NORMAL);
            assertThat(priority("GET", "/api/campaigns/c")).isEqualTo(RequestPriority.NORMAL);
            assertThat(priority("GET", "/api/products/search")).isEqualTo(RequestPriority.LOW);
            assertThat(priority("POST", "/api/buyers/b/assistant/turns")).isEqualTo(RequestPriority.LOW);
            assertThat(priority("GET", "/api/internal/payment/paypal/webhook-retries/pending"))
                    .isEqualTo(RequestPriority.BACKGROUND);
            assertThat(priority("GET", "/api/internal/settlement/paypal/balance-report/operator/runs"))
                    .isEqualTo(RequestPriority.BACKGROUND);
        }

        @Test
        void encodedAndSemicolonPathsUseTheDecodedRoute() {
            assertThat(priority("GET", "/api/%70roducts/1")).isEqualTo(RequestPriority.LOW);
            assertThat(priority("POST", "/api/orders/a/payment;x=1")).isEqualTo(RequestPriority.CRITICAL);
        }

        @Test
        void nonStandardMethodFallsBackToNormalInsteadOfThrowing() {
            assertThat(priority("PROPFIND", "/api/products/1")).isEqualTo(RequestPriority.NORMAL);
        }

        @Test
        void unknownPathFallsBackToNormal() {
            assertThat(priority("GET", "/unmapped/path")).isEqualTo(RequestPriority.NORMAL);
        }

        private RequestPriority priority(String method, String path) {
            return policy.priorityOf(new MockHttpServletRequest(method, path));
        }

    }
}
