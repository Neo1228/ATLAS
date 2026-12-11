package com.atlas.settlement.dto.response;

import java.time.Instant;
import java.util.UUID;

/** 정산 조회 투영으로 내보내는 원장 항목 이벤트와 대사 구간 값. */
public final class SettlementEntryEventResponse {
    private SettlementEntryEventResponse() {
    }

    public record Entry(long eventSeq, long txId, UUID ledgerEntryId, UUID sellerId, UUID journalId,
            String accountCode, String entrySide, long amountWon, Instant recordedAt, Instant occurredAt) {
    }

    /** (from, to] 구간의 판매자별 대사 값. 구간 끝은 ({@code toTxId}, {@code toEventSeq}) 순서 키다. */
    public record Checksum(UUID sellerId, long fromTxId, long fromEventSeq, long toTxId, long toEventSeq,
            long entryCount, long signedAmountWon, long entryHash) {
    }
}
