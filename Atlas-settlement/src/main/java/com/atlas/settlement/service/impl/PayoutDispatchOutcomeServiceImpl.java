package com.atlas.settlement.service.impl;

import com.atlas.settlement.model.PayoutDispatchRecord;
import com.atlas.settlement.model.PayoutDispatchState;
import com.atlas.settlement.service.PayoutDispatchOutcomeService;
import com.atlas.settlement.service.PayoutDispatchStore;
import com.atlas.settlement.service.SettlementPayoutService;
import java.time.Duration;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PayoutDispatchOutcomeServiceImpl implements PayoutDispatchOutcomeService {
    private final PayoutDispatchStore repository;
    private final SettlementPayoutService payouts;

    public PayoutDispatchOutcomeServiceImpl(PayoutDispatchStore repository, SettlementPayoutService payouts) {
        this.repository = repository;
        this.payouts = payouts;
    }

    @Transactional
    @Override
    public boolean complete(PayoutDispatchRecord r, String batchId, String batchStatus, String itemId,
                            String itemStatus, long feeMinor, long feeWon) {
        if (!repository.recordProviderEvidence(r, batchId, batchStatus, itemId, itemStatus, feeMinor, "USD", feeWon)) return false;
        if (!repository.transition(r, PayoutDispatchState.COMPLETED, null)) return false;
        payouts.confirmProviderSuccess(r.payoutId(), r.providerDebitBookValueWon(), r.payoutFxRoundingExpenseWon(), feeWon);
        return true;
    }

    @Transactional
    @Override
    public boolean fail(PayoutDispatchRecord r, String batchId, String batchStatus, String itemId,
            String itemStatus, String safeCode, Long feeMinor, Long feeWon) {
        if (!repository.recordProviderEvidence(r, batchId, batchStatus, itemId, itemStatus,
                feeMinor, feeMinor == null ? null : "USD", feeWon)) return false;
        if (!repository.transition(r, PayoutDispatchState.FAILED, safeCode)) return false;
        payouts.failWithProviderEvidence(r.payoutId(), safeCode);
        return true;
    }

    @Transactional
    @Override
    public boolean review(PayoutDispatchRecord r, String safeCode) {
        if (!repository.transition(r, PayoutDispatchState.NEEDS_REVIEW, safeCode)) return false;
        payouts.markProviderNeedsReview(r.payoutId(), safeCode);
        return true;
    }

    @Transactional
    @Override
    public boolean cancel(PayoutDispatchRecord r) {
        return repository.transition(r, PayoutDispatchState.CANCELLED, "PAYOUT_CANCELLED");
    }

    @Transactional
    @Override
    public boolean unclaimed(PayoutDispatchRecord r, String batchId, String batchStatus, String itemId,
            String itemStatus, Long feeMinor, Long feeWon, Duration delay) {
        if (!repository.recordProviderEvidence(r, batchId, batchStatus, itemId, itemStatus,
                feeMinor, feeMinor == null ? null : "USD", feeWon)) return false;
        if (!repository.reschedule(r, delay, null, PayoutDispatchState.WAITING_PROVIDER)) return false;
        payouts.markProviderUnclaimed(r.payoutId());
        return true;
    }

    @Transactional
    @Override
    public boolean retry(PayoutDispatchRecord r, Duration delay, String code) {
        if (!repository.reschedule(r, delay, code,
                r.providerBatchId() == null ? PayoutDispatchState.PENDING : PayoutDispatchState.WAITING_PROVIDER)) return false;
        if (r.providerBatchId() == null && ("PROVIDER_UNKNOWN".equals(code) || "DISPATCH_ERROR".equals(code))) {
            payouts.markProviderUnknown(r.payoutId());
        }
        return true;
    }

    /** 보류로 보내지 않은 행을 시도 횟수를 쓰지 않고 미룬다. 지급 상태는 바꾸지 않는다(ADR-0118). */
    @Transactional
    @Override
    public boolean held(PayoutDispatchRecord r, Duration delay, String holdCode) {
        return repository.deferHeld(r, delay, holdCode);
    }

    @Transactional
    @Override
    public boolean accepted(PayoutDispatchRecord r, String batchId, String batchStatus, String itemId,
            String itemStatus, Long feeMinor, Long feeWon, Duration delay) {
        if (!repository.recordProviderEvidence(r, batchId, batchStatus, itemId, itemStatus,
                feeMinor, feeMinor == null ? null : "USD", feeWon)) return false;
        if (!repository.reschedule(r, delay, null, PayoutDispatchState.WAITING_PROVIDER)) return false;
        payouts.markProviderAccepted(r.payoutId());
        return true;
    }

    @Transactional
    @Override
    public boolean reviewWithEvidence(PayoutDispatchRecord r, String batchId, String batchStatus,
                                      String itemId, String itemStatus, String code) {
        if (!repository.recordProviderEvidence(r, batchId, batchStatus, itemId, itemStatus, null, null, null)) return false;
        if (!repository.transition(r, PayoutDispatchState.NEEDS_REVIEW, code)) return false;
        payouts.markProviderNeedsReview(r.payoutId(), code);
        return true;
    }
}
