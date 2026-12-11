package com.atlas.settlement.dto.response;

import java.time.Instant;
import java.util.UUID;

/**
 * 정산 조회 투영으로 내보내는 원장 항목 이벤트와 대사 구간 값. 투영이 topic에서 읽은 같은 JSON도 이 타입으로 받으므로
 * 생산자와 소비자의 값 계약은 한 곳이다.
 */
public sealed interface SettlementEntryEventResponse {
    UUID sellerId();

    record Entry(long eventSeq, long txId, UUID ledgerEntryId, UUID sellerId, UUID journalId,
            String accountCode, String entrySide, long amountWon, Instant recordedAt, Instant occurredAt)
            implements SettlementEntryEventResponse {
    }

    /** (from, to] 구간의 판매자별 대사 값. 구간 끝은 ({@code toTxId}, {@code toEventSeq}) 순서 키다. */
    record Checksum(UUID sellerId, long fromTxId, long fromEventSeq, long toTxId, long toEventSeq,
            long entryCount, long signedAmountWon, long entryHash) implements SettlementEntryEventResponse {
    }
}
