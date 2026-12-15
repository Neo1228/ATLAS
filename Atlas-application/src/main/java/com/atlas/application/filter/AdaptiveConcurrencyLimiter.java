package com.atlas.application.filter;

import com.atlas.application.config.LoadSheddingConfiguration.LoadSheddingProperties;
import java.time.Clock;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * priority별 in-flight 상한과 지연 기반 adaptive limit를 관리한다.
 *
 * <p>limit는 시작값에서 latency target을 넘으면 줄고, target의 70% 아래로 안정되면 늘어난다.
 * 낮은 priority는 CRITICAL/HIGH가 포화된 동안 새 작업을 받지 않는다. 모든 판정은 즉시 끝나며
 * 요청을 큐에 넣어 기다리게 하지 않는다.
 */
@Component
public class AdaptiveConcurrencyLimiter {
    private static final double EWMA_ALPHA = 0.2;
    private static final double RECOVERY_RATIO = 0.7;
    private final LoadSheddingProperties properties;
    private final Clock clock;
    private final Map<RequestPriority, PriorityState> states = new EnumMap<>(RequestPriority.class);

    public AdaptiveConcurrencyLimiter(LoadSheddingProperties properties, Clock clock) {
        this.properties = Objects.requireNonNull(properties);
        this.clock = Objects.requireNonNull(clock);
        long now = clock.millis();
        for (RequestPriority priority : RequestPriority.values()) {
            int maximum = properties.limit(priority);
            states.put(priority, new PriorityState(priority, maximum, Math.max(1, maximum / 4), now));
        }
    }

    public boolean enabled() {
        return properties.enabled();
    }

    public boolean tryAcquire(RequestPriority priority) {
        Objects.requireNonNull(priority);
        if (!properties.enabled()) return true;
        if (priority.isBelowHigh() && highPrioritySaturated()) return false;
        return states.get(priority).tryAcquire(clock.millis());
    }

    public void release(RequestPriority priority, long elapsedNanos) {
        PriorityState state = states.get(priority);
        // 설정이 요청 처리 중에 꺼져도 이미 잡은 permit은 반드시 돌려준다.
        if (!properties.enabled() && state.inFlight() == 0) return;
        state.release(Math.max(0, elapsedNanos / 1_000_000L), clock.millis());
    }

    public int inFlight(RequestPriority priority) {
        return states.get(priority).inFlight();
    }

    public int limit(RequestPriority priority) {
        return states.get(priority).limit();
    }

    private boolean highPrioritySaturated() {
        return saturated(RequestPriority.CRITICAL) || saturated(RequestPriority.HIGH);
    }

    private boolean saturated(RequestPriority priority) {
        PriorityState state = states.get(priority);
        return state.inFlight() >= properties.limit(priority);
    }

    private final class PriorityState {
        private final RequestPriority priority;
        private final int minimum;
        private final int maximum;
        private int limit;
        private int inFlight;
        private double ewmaMillis;
        private long samples;
        private long lastAdjustMillis;

        private PriorityState(RequestPriority priority, int maximum, int minimum, long now) {
            this.priority = priority;
            this.minimum = minimum;
            this.maximum = maximum;
            this.limit = maximum;
            this.lastAdjustMillis = now;
        }

        synchronized boolean tryAcquire(long now) {
            maybeAdjust(now);
            if (inFlight >= limit) return false;
            inFlight++;
            return true;
        }

        synchronized void release(long elapsedMillis, long now) {
            if (inFlight > 0) inFlight--;
            if (samples == 0) ewmaMillis = elapsedMillis;
            else ewmaMillis = EWMA_ALPHA * elapsedMillis + (1 - EWMA_ALPHA) * ewmaMillis;
            samples++;
            maybeAdjust(now);
        }

        synchronized int inFlight() {
            return inFlight;
        }

        synchronized int limit() {
            return limit;
        }

        private void maybeAdjust(long now) {
            long intervalMillis = properties.adjustInterval().toMillis();
            if (now - lastAdjustMillis < intervalMillis || samples < properties.minSamples()) return;
            double target = properties.latencyTarget().toMillis();
            if (ewmaMillis > target) {
                limit = Math.max(minimum, (int) Math.floor(limit * properties.decreaseFactor()));
            } else if (ewmaMillis < target * RECOVERY_RATIO) {
                limit = Math.min(maximum, limit + properties.increaseStep());
            }
            samples = 0;
            lastAdjustMillis = now;
        }
    }
}
