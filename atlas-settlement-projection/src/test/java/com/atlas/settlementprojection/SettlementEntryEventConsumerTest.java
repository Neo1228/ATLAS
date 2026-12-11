package com.atlas.settlementprojection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.settlementprojection.model.LedgerEventMessage;
import com.atlas.settlementprojection.provider.event.SettlementEntryEventConsumer;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * topic 계약의 소비자 쪽 고정. 같은 JSON 을 생산자 쪽 {@code SettlementEntryEventPayloadContractTest}가 필드 집합으로 고정한다.
 * 모르는 버전과 종류는 건너뛰지 않고 멈춰야 한다(ADR-0103).
 */
class SettlementEntryEventConsumerTest {
    private static final String ENTRY_JSON = """
            {"schemaVersion":1,"kind":"ENTRY","ledgerEntryId":"018f0000-0000-7000-8000-000000000011",
             "sellerId":"018f0000-0000-7000-8000-000000000012","journalId":"018f0000-0000-7000-8000-000000000013",
             "accountCode":"SELLER_PAYABLE","entrySide":"CREDIT","amountWon":9700,
             "recordedAt":"2026-12-01T01:02:03.456789Z","txId":77,"eventSeq":42,
             "occurredAt":"2026-12-01T01:02:03.457Z"}""";

    private final SettlementEntryEventConsumer consumer = new SettlementEntryEventConsumer(null);

    @Test
    void parsesTheEntryContractIncludingTheOrderingKey() {
        LedgerEventMessage message = consumer.parse(ENTRY_JSON);

        assertThat(message).isEqualTo(new LedgerEventMessage.Entry(
                UUID.fromString("018f0000-0000-7000-8000-000000000011"),
                UUID.fromString("018f0000-0000-7000-8000-000000000012"), "SELLER_PAYABLE", "CREDIT", 9_700,
                Instant.parse("2026-12-01T01:02:03.456789Z"), 77, 42, Instant.parse("2026-12-01T01:02:03.457Z")));
    }

    @Test
    void parsesTheChecksumContract() {
        LedgerEventMessage message = consumer.parse("""
                {"schemaVersion":1,"kind":"CHECKSUM","sellerId":"018f0000-0000-7000-8000-000000000012",
                 "fromTxId":0,"fromEventSeq":0,"toTxId":77,"toEventSeq":42,"entryCount":3,
                 "signedAmountWon":9700,"entryHash":-123456789}""");

        assertThat(message).isEqualTo(new LedgerEventMessage.Checksum(
                UUID.fromString("018f0000-0000-7000-8000-000000000012"), 0, 0, 77, 42, 3, 9_700, -123_456_789L));
    }

    @Test
    void stopsOnAnUnknownSchemaVersionOrKindInsteadOfSkipping() {
        assertThatThrownBy(() -> consumer.parse(ENTRY_JSON.replace("\"schemaVersion\":1", "\"schemaVersion\":2")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("schemaVersion 2");
        assertThatThrownBy(() -> consumer.parse(ENTRY_JSON.replace("\"kind\":\"ENTRY\"", "\"kind\":\"VOID\"")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("kind VOID");
    }
}
