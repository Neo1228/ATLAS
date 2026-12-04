package com.atlas.order.service.impl;

import com.atlas.order.model.LocationReservationWorkflowState;
import com.atlas.order.persistence.projection.ReservationWorkflowLocationPlan;
import com.atlas.order.persistence.projection.ReservationWorkflowLocationSnapshot;
import com.atlas.order.persistence.projection.ReservationWorkflowSnapshot;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

final class ReservationWorkflowPolicy {
    private ReservationWorkflowPolicy() {
    }

    static boolean terminal(LocationReservationWorkflowState state) {
        return state == LocationReservationWorkflowState.RESERVED
                || state == LocationReservationWorkflowState.FAILED
                || state == LocationReservationWorkflowState.CANCELLED
                || state == LocationReservationWorkflowState.CLAIMED
                || state == LocationReservationWorkflowState.NEEDS_REVIEW;
    }

    static Duration backoff(int attempt, Duration base, Duration max) {
        int shift = Math.min(Math.max(attempt - 1, 0), 10);
        long multiplier = 1L << shift;
        Duration delay = base.multipliedBy(multiplier);
        if (delay.compareTo(max) > 0) delay = max;
        long jitterMillis = delay.toMillis() <= 1 ? 0
                : ThreadLocalRandom.current().nextLong(Math.max(1, delay.toMillis() / 4));
        return delay.plusMillis(jitterMillis);
    }

    static boolean reservationUsable(ReservationWorkflowLocationSnapshot location, Instant now,
            Duration minimumRemaining) {
        return reservationUsable(location.remoteExpiresAt(), now, minimumRemaining);
    }

    static boolean reservationUsable(Instant expiresAt, Instant now, Duration minimumRemaining) {
        return expiresAt != null && expiresAt.isAfter(now.plus(minimumRemaining));
    }

    static boolean samePlans(ReservationWorkflowSnapshot workflow, List<ReservationWorkflowLocationPlan> plans) {
        if (workflow.locations().size() != plans.size()) return false;
        List<ReservationWorkflowLocationPlan> existing = workflow.locations().stream()
                .map(location -> new ReservationWorkflowLocationPlan(location.fulfillmentLocationId(), location.items()))
                .toList();
        return existing.equals(plans);
    }
}
