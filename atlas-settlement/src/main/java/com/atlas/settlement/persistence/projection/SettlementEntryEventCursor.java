package com.atlas.settlement.persistence.projection;

/**
 * relay cursor 와 대사 구간의 끝. {@code checksumDue}는 마지막 대사 구간 발행 뒤 설정한 간격이 지났는지(DB 시계 기준)다.
 */
public record SettlementEntryEventCursor(long txId, long eventSeq, long checksumTxId, long checksumEventSeq,
        boolean checksumDue) {
    public static final SettlementEntryEventCursor START = new SettlementEntryEventCursor(0L, 0L, 0L, 0L, false);
}
