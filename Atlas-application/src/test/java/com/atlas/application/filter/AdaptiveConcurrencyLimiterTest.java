package com.atlas.application.filter;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.application.config.LoadSheddingConfiguration.LoadSheddingProperties;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class AdaptiveConcurrencyLimiterTest {
    private final MutableClock clock = new MutableClock();
    private final LoadSheddingProperties properties = properties(true, 2, 2, 1, 1, 1);

    @Test
    void enforcesPriorityOwnLimitAndReleasesCapacity() {
        AdaptiveConcurrencyLimiter limiter = new AdaptiveConcurrencyLimiter(properties, clock);
        assertThat(limiter.tryAcquire(RequestPriority.NORMAL)).isTrue();
        assertThat(limiter.tryAcquire(RequestPriority.NORMAL)).isFalse();
        assertThat(limiter.inFlight(RequestPriority.NORMAL)).isEqualTo(1);

        limiter.release(RequestPriority.NORMAL, 10_000_000);

        assertThat(limiter.inFlight(RequestPriority.NORMAL)).isZero();
        assertThat(limiter.tryAcquire(RequestPriority.NORMAL)).isTrue();
    }

    @Test
    void saturatedHighPriorityBlocksLowPriority() {
        AdaptiveConcurrencyLimiter limiter = new AdaptiveConcurrencyLimiter(properties, clock);
        assertThat(limiter.tryAcquire(RequestPriority.HIGH)).isTrue();
        assertThat(limiter.tryAcquire(RequestPriority.HIGH)).isTrue();

        assertThat(limiter.tryAcquire(RequestPriority.LOW)).isFalse();
        assertThat(limiter.tryAcquire(RequestPriority.BACKGROUND)).isFalse();
    }

    @Test
    void saturatedHighPriorityAlsoBlocksNormalPriority() {
        AdaptiveConcurrencyLimiter limiter = new AdaptiveConcurrencyLimiter(
                properties(true, 2, 2, 2, 1, 1), clock);
        assertThat(limiter.tryAcquire(RequestPriority.HIGH)).isTrue();
        assertThat(limiter.tryAcquire(RequestPriority.HIGH)).isTrue();

        assertThat(limiter.tryAcquire(RequestPriority.NORMAL)).isFalse();
    }

    @Test
    void criticalPriorityIsNotBlockedByHighSaturation() {
        AdaptiveConcurrencyLimiter limiter = new AdaptiveConcurrencyLimiter(properties, clock);
        limiter.tryAcquire(RequestPriority.HIGH);
        limiter.tryAcquire(RequestPriority.HIGH);

        assertThat(limiter.tryAcquire(RequestPriority.CRITICAL)).isTrue();
    }

    @Test
    void highLatencyReducesTheLimit() {
        AdaptiveConcurrencyLimiter limiter = new AdaptiveConcurrencyLimiter(
                properties(true, 4, 10, 10, 10, 10), clock);
        assertThat(limiter.limit(RequestPriority.CRITICAL)).isEqualTo(4);
        for (int i = 0; i < 4; i++) {
            assertThat(limiter.tryAcquire(RequestPriority.CRITICAL)).isTrue();
        }
        clock.advance(Duration.ofSeconds(1));
        for (int i = 0; i < 4; i++) limiter.release(RequestPriority.CRITICAL, 1_000_000_000L);

        assertThat(limiter.limit(RequestPriority.CRITICAL)).isLessThan(4);
        assertThat(limiter.limit(RequestPriority.CRITICAL)).isGreaterThanOrEqualTo(1);
    }

    @Test
    void lowLatencyDoesNotGrowPastConfiguredMaximum() {
        AdaptiveConcurrencyLimiter limiter = new AdaptiveConcurrencyLimiter(
                properties(true, 4, 10, 10, 10, 10), clock);
        for (int i = 0; i < 8; i++) {
            assertThat(limiter.tryAcquire(RequestPriority.CRITICAL)).isTrue();
            limiter.release(RequestPriority.CRITICAL, 1_000_000L);
            clock.advance(Duration.ofSeconds(1));
        }

        assertThat(limiter.limit(RequestPriority.CRITICAL)).isEqualTo(4);
    }

    @Test
    void lowLatencyRecoversAfterReduction() {
        AdaptiveConcurrencyLimiter limiter = new AdaptiveConcurrencyLimiter(
                properties(true, 4, 10, 10, 10, 10), clock);
        for (int i = 0; i < 4; i++) assertThat(limiter.tryAcquire(RequestPriority.CRITICAL)).isTrue();
        clock.advance(Duration.ofSeconds(1));
        for (int i = 0; i < 4; i++) limiter.release(RequestPriority.CRITICAL, 1_000_000_000L);
        assertThat(limiter.limit(RequestPriority.CRITICAL)).isLessThan(4);

        for (int round = 0; round < 20; round++) {
            clock.advance(Duration.ofSeconds(1));
            int limit = limiter.limit(RequestPriority.CRITICAL);
            for (int i = 0; i < limit; i++) {
                assertThat(limiter.tryAcquire(RequestPriority.CRITICAL)).isTrue();
                limiter.release(RequestPriority.CRITICAL, 1_000_000L);
            }
        }

        assertThat(limiter.limit(RequestPriority.CRITICAL)).isEqualTo(4);
    }

    @Test
    void disabledLimiterAdmitsWithoutCounting() {
        AdaptiveConcurrencyLimiter limiter = new AdaptiveConcurrencyLimiter(
                properties(false, 1, 1, 1, 1, 1), clock);
        for (int i = 0; i < 10; i++) assertThat(limiter.tryAcquire(RequestPriority.NORMAL)).isTrue();
        assertThat(limiter.inFlight(RequestPriority.NORMAL)).isZero();
    }

    private static LoadSheddingProperties properties(boolean enabled, int critical, int high, int normal, int low,
            int background) {
        return new LoadSheddingProperties(enabled, false, critical, high, normal, low, background,
                Duration.ofMillis(100), Duration.ofMillis(100), 2, 0.6, 1, false, Duration.ZERO);
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.EPOCH;

        void advance(Duration duration) {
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
