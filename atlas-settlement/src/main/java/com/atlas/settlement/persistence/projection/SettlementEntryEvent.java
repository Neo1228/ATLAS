package com.atlas.settlement.persistence.projection;

import java.time.Instant;
import java.util.UUID;

/**
 * 원장 항목 삽입 이벤트 한 건(ADR-0167). 순서 키는 ({@code txId}, {@code eventSeq}), 항목의 사실(계정, 금액)은 원장에서
 * join 한 값이다.
 */
public record SettlementEntryEvent(long eventSeq, long txId, UUID ledgerEntryId, UUID sellerId, UUID journalId,
        String accountCode, String entrySide, long amountWon, Instant recordedAt, Instant occurredAt) { }
