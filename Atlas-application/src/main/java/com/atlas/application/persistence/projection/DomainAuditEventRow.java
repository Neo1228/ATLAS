package com.atlas.application.persistence.projection;

/** relay가 읽은 감사 이벤트 한 건. {@code txId}는 cursor 비교용 xid8의 문자열이고 {@code payloadJson}은 jsonb 원문이다. */
public record DomainAuditEventRow(String eventId, String txId, String occurredAt, String sourceTable, String sourceId,
        String eventType, String aggregateType, String aggregateId, String actor, String payloadJson) {
}
