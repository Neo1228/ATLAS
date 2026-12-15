package com.atlas.order.persistence.projection;

import java.time.Instant;
import java.util.UUID;

/** claim 보상 대기 checkout과 최신 보상 환불 상태. */
public record ClaimCompensationRow(UUID checkoutId, Instant updatedAt, String refundStatus) {
}
