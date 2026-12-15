package com.atlas.order.dto.response;

import java.util.UUID;

/** 운영자가 보는 claim 보상 checkout 상태와 경과 시간. */
public record ClaimCompensationResponse(UUID checkoutId, double ageSeconds, String refundStatus) {
}
