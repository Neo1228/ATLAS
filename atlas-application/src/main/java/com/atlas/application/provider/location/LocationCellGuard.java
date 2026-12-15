package com.atlas.application.provider.location;

import com.atlas.order.exception.LocationClientException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

/**
 * 위치 서비스 cell 하나의 동시 호출 상한과 circuit breaker를 소유한다.
 *
 * <p>global 상한은 느린 cell 하나가 모든 permit을 점유해 정상 cell 호출까지 막는 noisy-neighbor를 만든다.
 * 이 guard는 locationId별로 permit과 연속 실패를 분리한다. 장애 cell 호출은 {@code RETRYABLE_UNKNOWN}으로
 * 거절되고, 호출자는 같은 멱등 키로 재시도한다. 원격 부수 효과와 로컬 transaction은 분리된 채 유지된다.
 */
class LocationCellGuard {
    private final int maxConcurrentCalls;
    private final boolean circuitEnabled;
    private final int failureThreshold;
    private final Duration openDuration;
    private final Clock clock;
    private final MeterRegistry meters;
    private final ConcurrentMap<UUID, Cell> cells = new ConcurrentHashMap<>();

    LocationCellGuard(int maxConcurrentCalls, boolean circuitEnabled, int failureThreshold, Duration openDuration,
            Clock clock, MeterRegistry meters) {
        if (circuitEnabled && failureThreshold < 1) {
            throw new IllegalArgumentException("Circuit failure threshold must be positive");
        }
        if (circuitEnabled && (openDuration == null || openDuration.isNegative() || openDuration.isZero())) {
            throw new IllegalArgumentException("Circuit open duration must be positive");
        }
        this.maxConcurrentCalls = maxConcurrentCalls;
        this.circuitEnabled = circuitEnabled;
        this.failureThreshold = failureThreshold;
        this.openDuration = openDuration;
        this.clock = clock;
        this.meters = meters;
    }

    <T> T call(UUID locationId, Supplier<T> action) {
        Cell cell = cells.computeIfAbsent(locationId, this::newCell);
        if (cell.permits != null && !cell.permits.tryAcquire()) {
            cell.bulkheadRejected.increment();
            throw new LocationClientException(LocationClientException.Failure.RETRYABLE_UNKNOWN,
                    "INVENTORY_BUSY", "Inventory in-flight call limit reached for this location");
        }
        try {
            if (!cell.allow(clock.instant())) {
                cell.circuitRejected.increment();
                throw new LocationClientException(LocationClientException.Failure.RETRYABLE_UNKNOWN,
                        "INVENTORY_CIRCUIT_OPEN", "Inventory location circuit is open");
            }
            try {
                T result = action.get();
                cell.success();
                cell.successCalls.increment();
                return result;
            } catch (LocationClientException exception) {
                if (exception.failure() == LocationClientException.Failure.RETRYABLE_UNKNOWN) {
                    cell.failure(clock.instant());
                    cell.failureCalls.increment();
                } else {
                    cell.success();
                    cell.rejectedCalls.increment();
                }
                throw exception;
            } catch (RuntimeException exception) {
                // 공급자 계약으로 분류되지 않은 예외가 probe를 영구 점유하지 않게 한다.
                cell.success();
                throw exception;
            }
        } finally {
            if (cell.permits != null) cell.permits.release();
        }
    }

    private Cell newCell(UUID locationId) {
        Cell cell = new Cell(maxConcurrentCalls > 0 ? new Semaphore(maxConcurrentCalls) : null,
                Counter.builder("atlas.inventory.location.calls")
                        .description("Inventory location calls by outcome")
                        .tag("location", locationId.toString()).tag("outcome", "success").register(meters),
                Counter.builder("atlas.inventory.location.calls")
                        .description("Inventory location calls by outcome")
                        .tag("location", locationId.toString()).tag("outcome", "failure").register(meters),
                Counter.builder("atlas.inventory.location.calls")
                        .description("Inventory location calls by outcome")
                        .tag("location", locationId.toString()).tag("outcome", "rejected").register(meters),
                Counter.builder("atlas.inventory.location.bulkhead.rejected")
                        .description("Inventory location calls rejected before sending")
                        .tag("location", locationId.toString()).tag("reason", "bulkhead").register(meters),
                Counter.builder("atlas.inventory.location.circuit.rejected")
                        .description("Inventory location calls rejected before sending")
                        .tag("location", locationId.toString()).tag("reason", "circuit").register(meters));
        Gauge.builder("atlas.inventory.location.circuit.open", cell,
                        value -> value.isOpen(clock.instant()) ? 1 : 0)
                .description("1 when the inventory location circuit is open")
                .tag("location", locationId.toString())
                .register(meters);
        return cell;
    }

    private final class Cell {
        private final Semaphore permits;
        private final Counter successCalls;
        private final Counter failureCalls;
        private final Counter rejectedCalls;
        private final Counter bulkheadRejected;
        private final Counter circuitRejected;
        private int failures;
        private Instant openUntil;
        private boolean probeInFlight;

        private Cell(Semaphore permits, Counter successCalls, Counter failureCalls, Counter rejectedCalls,
                Counter bulkheadRejected, Counter circuitRejected) {
            this.permits = permits;
            this.successCalls = successCalls;
            this.failureCalls = failureCalls;
            this.rejectedCalls = rejectedCalls;
            this.bulkheadRejected = bulkheadRejected;
            this.circuitRejected = circuitRejected;
        }

        private synchronized boolean allow(Instant now) {
            if (!circuitEnabled || openUntil == null) return true;
            if (now.isBefore(openUntil)) return false;
            if (probeInFlight) return false;
            probeInFlight = true;
            return true;
        }

        private synchronized boolean isOpen(Instant now) {
            return circuitEnabled && openUntil != null && now.isBefore(openUntil);
        }

        private synchronized void success() {
            failures = 0;
            openUntil = null;
            probeInFlight = false;
        }

        private synchronized void failure(Instant now) {
            if (!circuitEnabled) return;
            if (probeInFlight) {
                openUntil = now.plus(openDuration);
                probeInFlight = false;
                failures = 0;
                return;
            }
            if (++failures >= failureThreshold) {
                openUntil = now.plus(openDuration);
                failures = 0;
            }
        }
    }
}
