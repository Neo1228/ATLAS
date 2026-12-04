package com.atlas.application.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class InternalReservationBulkheadFilterTest {

    @Test
    void rejectsReservationRequestWhenPermitIsHeld() throws Exception {
        InternalReservationBulkheadFilter filter =
                new InternalReservationBulkheadFilter(1, Duration.ZERO);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Integer> first = executor.submit(() -> {
                MockHttpServletResponse response = new MockHttpServletResponse();
                filter.doFilter(request(), response, (ignoredRequest, ignoredResponse) -> {
                    entered.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IOException(exception);
                    }
                });
                return response.getStatus();
            });
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            MockHttpServletResponse rejected = new MockHttpServletResponse();
            filter.doFilter(request(), rejected, (ignoredRequest, ignoredResponse) -> { });

            assertThat(rejected.getStatus()).isEqualTo(429);
            assertThat(rejected.getHeader("Retry-After")).isEqualTo("1");
            release.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(200);
        }
    }

    @Test
    void ignoresNonReservationPathsWhenPermitIsHeld() throws Exception {
        InternalReservationBulkheadFilter filter =
                new InternalReservationBulkheadFilter(1, Duration.ZERO);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Integer> first = executor.submit(() -> {
                filter.doFilter(request(), new MockHttpServletResponse(), (ignoredRequest, ignoredResponse) -> {
                    entered.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IOException(exception);
                    }
                });
                return 200;
            });
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            MockHttpServletResponse other = new MockHttpServletResponse();
            filter.doFilter(new MockHttpServletRequest("GET", "/api/products"), other,
                    (ignoredRequest, ignoredResponse) -> { });

            assertThat(other.getStatus()).isEqualTo(200);
            release.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(200);
        }
    }

    private static MockHttpServletRequest request() {
        return new MockHttpServletRequest("POST", "/api/internal/order-inventory/reservations");
    }
}
