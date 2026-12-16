package com.atlas.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.settlement.dto.response.SettlementEntryEventResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * topic 계약의 소비자 쪽 고정. 같은 JSON 을 생산자 쪽 {@code SettlementEntryEventPayloadContractTest}가 필드 집합으로 고정한다.
 * 모르는 버전과 종류는 건너뛰지 않고 멈춰야 한다(ADR-0103).
 */
class SettlementEntryEventConsumerTest {
    private static final String ENTRY_JSON = """
            {"schemaVersion":1,"kind":"ENTRY","eventId":"018f0000-0000-7000-8000-000000000011","ledgerEntryId":"018f0000-0000-7000-8000-000000000011",
             "sellerId":"018f0000-0000-7000-8000-000000000012","journalId":"018f0000-0000-7000-8000-000000000013",
             "accountCode":"SELLER_PAYABLE","entrySide":"CREDIT","amountWon":9700,
             "recordedAt":"2026-12-01T01:02:03.456789Z","txId":77,"eventSeq":42,
             "occurredAt":"2026-12-01T01:02:03.457Z"}""";

    private final SettlementEntryEventConsumer consumer = new SettlementEntryEventConsumer(null, null, new SimpleMeterRegistry());

    @Test
    void parsesTheEntryContractIncludingTheOrderingKey() {
        SettlementEntryEventResponse message = consumer.parse(ENTRY_JSON);

        assertThat(message).isEqualTo(new SettlementEntryEventResponse.Entry(42, 77,
                UUID.fromString("018f0000-0000-7000-8000-000000000011"),
                UUID.fromString("018f0000-0000-7000-8000-000000000012"),
                UUID.fromString("018f0000-0000-7000-8000-000000000013"), "SELLER_PAYABLE", "CREDIT", 9_700,
                Instant.parse("2026-12-01T01:02:03.456789Z"), Instant.parse("2026-12-01T01:02:03.457Z")));
    }

    @Test
    void parsesTheChecksumContract() {
        SettlementEntryEventResponse message = consumer.parse("""
                {"schemaVersion":1,"kind":"CHECKSUM","eventId":"018f0000-0000-7000-8000-000000000012:checksum:0:0:77:42","sellerId":"018f0000-0000-7000-8000-000000000012",
                 "fromTxId":0,"fromEventSeq":0,"toTxId":77,"toEventSeq":42,"entryCount":3,
                 "signedAmountWon":9700,"entryHash":-123456789}""");

        assertThat(message).isEqualTo(new SettlementEntryEventResponse.Checksum(
                UUID.fromString("018f0000-0000-7000-8000-000000000012"), 0, 0, 77, 42, 3, 9_700, -123_456_789L));
    }

    @Test
    void missingOrInvalidSchemaVersionOrKindIsDeadLetterableRequestError() {
        assertThatThrownBy(() -> consumer.parse(ENTRY_JSON.replace("\"schemaVersion\":1,", "")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> consumer.parse(ENTRY_JSON.replace("\"schemaVersion\":1", "\"schemaVersion\":\"1\"")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> consumer.parse(ENTRY_JSON.replace("\"kind\":\"ENTRY\",", "")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> consumer.parse(ENTRY_JSON.replace("\"kind\":\"ENTRY\"", "\"kind\":123")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void stopsOnAnUnknownSchemaVersionOrKindInsteadOfSkipping() {
        assertThatThrownBy(() -> consumer.parse(ENTRY_JSON.replace("\"schemaVersion\":1", "\"schemaVersion\":2")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("schemaVersion 2");
        assertThatThrownBy(() -> consumer.parse(ENTRY_JSON.replace("\"kind\":\"ENTRY\"", "\"kind\":\"VOID\"")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("kind VOID");
    }
    @Test
    void rejectsEntryValuesThatViolateProjectionConstraintsBeforeTheyBlockTheBatch() {
        assertThatThrownBy(() -> consumer.parse(ENTRY_JSON.replace("\"amountWon\":9700", "\"amountWon\":0")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("amountWon");
        assertThatThrownBy(() -> consumer.parse(ENTRY_JSON.replace("\"entrySide\":\"CREDIT\"",
                "\"entrySide\":\"BOTH\""))).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("entrySide");
        assertThatThrownBy(() -> consumer.parse(ENTRY_JSON.replace("\"accountCode\":\"SELLER_PAYABLE\"",
                "\"accountCode\":\"" + "A".repeat(33) + "\""))).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("accountCode");
    }

    @Test
    void rejectsMissingOrNonIntegralNumericFieldsInsteadOfDefaultingToZero() {
        assertThatThrownBy(() -> consumer.parse(ENTRY_JSON.replace("\"amountWon\":9700", "\"amountWon\":\"9700\"")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("amountWon");
        assertThatThrownBy(() -> consumer.parse(ENTRY_JSON.replace("\"txId\":77,", "")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("txId");
        assertThatThrownBy(() -> consumer.parse(ENTRY_JSON.replace("\"amountWon\":9700", "\"amountWon\":9700.5")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("amountWon");
    }

}
