package com.atlas.application.provider.location;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.order.exception.LocationClientException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class RemoteLocationClientCellGuardTest {
    private static final UUID CELL_A = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private static final UUID CELL_B = UUID.fromString("00000000-0000-0000-0000-00000000000b");

    @Test
    void workerThreadsShareTheSamePermitLimitPerCell() throws Exception {
        RemoteLocationClient.CellGuard guard = new RemoteLocationClient.CellGuard(1, false, 1, Duration.ofSeconds(1), Clock.systemUTC(),
                new SimpleMeterRegistry());
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread worker = new Thread(() -> guard.call(CELL_A, () -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
            return null;
        }));
        worker.start();
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

        assertThatThrownBy(() -> guard.call(CELL_A, () -> null))
                .isInstanceOf(LocationClientException.class)
                .hasMessageContaining("Inventory in-flight call limit reached");
        release.countDown();
        worker.join(5_000);
        assertThat(worker.isAlive()).isFalse();
    }

    @Test
    void slowCellDoesNotConsumeAnotherCellsPermit() throws Exception {
        RemoteLocationClient.CellGuard guard = new RemoteLocationClient.CellGuard(1, false, 1, Duration.ofSeconds(1), Clock.systemUTC(),
                new SimpleMeterRegistry());
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread slow = new Thread(() -> guard.call(CELL_A, () -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
            return "slow";
        }));
        slow.start();
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

        assertThat(guard.call(CELL_B, () -> "fast")).isEqualTo("fast");

        release.countDown();
        slow.join(5_000);
        assertThat(slow.isAlive()).isFalse();
    }

    @Test
    void circuitOpensAfterFailuresAndAllowsOneProbeAfterCooldown() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-08T00:00:00Z"));
        RemoteLocationClient.CellGuard guard = new RemoteLocationClient.CellGuard(0, true, 2, Duration.ofSeconds(5), clock,
                new SimpleMeterRegistry());

        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> guard.call(CELL_A, () -> {
                throw new LocationClientException(LocationClientException.Failure.RETRYABLE_UNKNOWN,
                        "INVENTORY_UNAVAILABLE", "down");
            })).isInstanceOf(LocationClientException.class);
        }
        AtomicInteger sent = new AtomicInteger();
        assertThatThrownBy(() -> guard.call(CELL_A, () -> {
            sent.incrementAndGet();
            return null;
        })).isInstanceOfSatisfying(LocationClientException.class, exception ->
                assertThat(exception.providerCode()).isEqualTo("INVENTORY_CIRCUIT_OPEN"));
        assertThat(sent).hasValue(0);

        clock.advance(Duration.ofSeconds(6));
        assertThat(guard.call(CELL_A, () -> {
            sent.incrementAndGet();
            return "probe";
        })).isEqualTo("probe");
        assertThat(sent).hasValue(1);

        assertThat(guard.call(CELL_A, () -> {
            sent.incrementAndGet();
            return "healthy";
        })).isEqualTo("healthy");
        assertThat(sent).hasValue(2);
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        private MutableClock(Instant now) {
            this.now = now;
        }

        private void advance(Duration duration) {
            now = now.plus(duration);
        }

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
            return now;
        }
    }
}
