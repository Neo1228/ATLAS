package com.atlas.settlement.service;

import com.atlas.settlement.dto.response.SettlementReconciliationResponse;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** provider·원장 대조용 읽기 전용 원장 소스 조회. */
public interface SettlementReconciliationQuery {
    Set<UUID> captureSourcesWithJournal(Collection<UUID> attemptIds);

    Set<UUID> refundSourcesWithJournal(Collection<UUID> refundIds);

    /** source_refund_id가 주어진 id에 속하는 환불 분개 요약. */
    List<SettlementReconciliationResponse.RefundJournal> refundJournals(Collection<UUID> refundIds);

    /** source_attempt_id가 있는 원장 capture 분개의 journal·attempt 식별자. */
    List<SettlementReconciliationResponse.CaptureJournal> captureJournalSources();
}
