package com.atlas.settlement.service;

import com.atlas.settlement.model.PayoutDispatchMetrics;
import com.atlas.settlement.model.PayoutDispatchPlan;
import com.atlas.settlement.model.PayoutDispatchRecord;
import com.atlas.settlement.model.PayoutDispatchState;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 지급 dispatch 요청과 처리 상태의 저장을 계약으로 노출합니다. SQL은 PayoutDispatchRepository에만 둔다. */
public interface PayoutDispatchStore {

    Optional<PayoutDispatchRecord> find(UUID payoutId);

    PayoutDispatchRecord enqueue(PayoutDispatchPlan p);

    List<PayoutDispatchRecord> claim(int limit, Duration leaseDuration);

    boolean reschedule(PayoutDispatchRecord r, Duration delay, String safeCode, PayoutDispatchState resultingStatus);

    /**
     * 보류(PayoutHoldCheck) 때문에 보내지 않은 행을 PENDING으로 돌린다. 청구가 올린 시도 횟수를 되돌려, 보류가 송금
     * 시도 한도를 쓰지 않게 한다(ADR-0118). PayPal 배치가 아직 없는 행만 대상이다.
     */
    boolean deferHeld(PayoutDispatchRecord r, Duration delay, String holdCode);

    boolean transition(PayoutDispatchRecord r, PayoutDispatchState status, String safeCode);

    boolean cancelPending(UUID payoutId);

    /**
     * PayPal 생성 요청 직전 시각을 남긴다. worker는 이것이 커밋된 뒤에만 createBatch를 부르므로, 값이 없는 행은
     * PayPal이 sender_batch_id를 본 적이 없다(ADR-0118 결정 7). 처음 시각을 유지한다.
     */
    void recordProviderHandoff(UUID payoutId);

    /**
     * 검토 중인 행을 다시 대기시키고 시도 횟수를 0으로 되돌린다. 나이 기준 시각(first_enqueued_at)은 바꾸지 않는다.
     * 넘기기 전 행에서는 승인 때 고정한 환율 스냅샷의 나이이고(ADR-0030), 넘겼을 수 있는 행에서는 sender_batch_id
     * 30일 창의 시작이다(ADR-0118 결정 7).
     */
    boolean requeueNeedsReview(UUID payoutId);

    boolean resolveNeedsReview(UUID payoutId, PayoutDispatchState result, String batchId, String itemId, Long feeMinor, Long feeWon, String safeCode);

    boolean recordProviderEvidence(PayoutDispatchRecord r, String batchId, String batchStatus, String itemId, String itemStatus, Long feeMinor, String feeCurrency, Long feeWon);

    PayoutDispatchMetrics metricsSnapshot();

    List<PayoutDispatchRecord> findNeedsReview(int limit, int offset);
}
