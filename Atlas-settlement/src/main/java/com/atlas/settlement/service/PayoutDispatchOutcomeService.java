package com.atlas.settlement.service;

import com.atlas.settlement.model.PayoutDispatchRecord;
import java.time.Duration;

/** Provider 결과를 payout dispatch 상태 전이와 settlement 반영으로 연결한다. */
public interface PayoutDispatchOutcomeService {
    boolean complete(PayoutDispatchRecord record, String batchId, String batchStatus, String itemId,
            String itemStatus, long feeMinor, long feeWon);

    boolean fail(PayoutDispatchRecord record, String batchId, String batchStatus, String itemId,
            String itemStatus, String safeCode, Long feeMinor, Long feeWon);

    boolean review(PayoutDispatchRecord record, String safeCode);

    boolean cancel(PayoutDispatchRecord record);

    boolean unclaimed(PayoutDispatchRecord record, String batchId, String batchStatus, String itemId,
            String itemStatus, Long feeMinor, Long feeWon, Duration delay);

    boolean retry(PayoutDispatchRecord record, Duration delay, String code);

    boolean held(PayoutDispatchRecord record, Duration delay, String holdCode);

    boolean accepted(PayoutDispatchRecord record, String batchId, String batchStatus, String itemId,
            String itemStatus, Long feeMinor, Long feeWon, Duration delay);

    boolean reviewWithEvidence(PayoutDispatchRecord record, String batchId, String batchStatus,
            String itemId, String itemStatus, String code);
}
