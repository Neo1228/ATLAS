package com.atlas.order.persistence.projection;

import java.time.Instant;

/** relay가 건너뛴 예약 이벤트와 운영자 격리 사유. */
public record QuarantinedReservationEvent(ReservationEvent event, String actor, String reason,
        Instant quarantinedAt, String replayActor, Instant replayedAt) {
}
