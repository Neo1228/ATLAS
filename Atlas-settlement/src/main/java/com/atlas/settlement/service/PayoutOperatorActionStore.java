package com.atlas.settlement.service;

import com.atlas.settlement.exception.SettlementException;
import com.atlas.settlement.model.PayoutOperatorActionType;
import java.time.Instant;
import java.util.UUID;

/** 지급 운영자 조치의 멱등 감사 이력 저장을 계약으로 노출합니다. SQL은 PayoutOperatorActionRepository에만 둔다. */
public interface PayoutOperatorActionStore {

    boolean record(UUID payoutId, String idempotencyKey, PayoutOperatorActionType action, String actor, String reason, Instant now);

    boolean matches(UUID payoutId, String idempotencyKey, PayoutOperatorActionType action, String actor,
            String reason);

    /** 멱등 이력이 같은 사실이 아니면 CONFLICT로 실패한다. 호출자는 기존 record 계약을 유지한다. */
    static void recordOrConflict(PayoutOperatorActionStore store, UUID payoutId, String idempotencyKey,
            PayoutOperatorActionType action, String actor, String reason, Instant now) {
        if (!store.record(payoutId, idempotencyKey, action, actor, reason, now)) {
            throw new SettlementException(SettlementException.Code.CONFLICT,
                    "Payout operator idempotency key was reused for different facts");
        }
    }
}
