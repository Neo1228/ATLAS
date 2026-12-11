package com.atlas.settlementprojection.model;

import java.time.Instant;
import java.util.UUID;

/**
 * topic 의 JSON 계약(settlement 쪽 {@code SettlementEntryEventBrokerPublisher.EntryPayload}, ChecksumPayload)을 읽은 값.
 * 두 모듈은 독립 배포라 클래스를 공유하지 않고 계약 시험이 필드 집합을 맞춘다.
 */
public sealed interface LedgerEventMessage {
    UUID sellerId();

    /** 원장 항목 삽입 1건. 순서 키는 (txId, eventSeq). */
    record Entry(UUID ledgerEntryId, UUID sellerId, String accountCode, String entrySide, long amountWon,
            Instant recordedAt, long txId, long eventSeq, Instant occurredAt) implements LedgerEventMessage {
    }

    /** (from, to] 구간에 대한 원본의 판매자별 대사 값. 같은 partition 에서 구간 안의 모든 항목 뒤에 도착한다. */
    record Checksum(UUID sellerId, long fromTxId, long fromEventSeq, long toTxId, long toEventSeq,
            long entryCount, long signedAmountWon, long entryHash) implements LedgerEventMessage {
    }
}
