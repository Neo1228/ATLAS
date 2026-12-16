package com.atlas.application.dto.response;

import java.util.List;

/** 운영자 DLQ 조회·replay 응답. 원문과 header를 그대로 보여 주되 record를 삭제하지 않는다. */
public final class EventDeadLetterHttpResponse {
    private EventDeadLetterHttpResponse() {
    }

    public record Header(String key, String value) {
    }

    public record DlqEntry(
            String dlqTopic,
            int partition,
            long offset,
            long timestamp,
            String key,
            String value,
            List<Header> headers) {
        public DlqEntry {
            headers = List.copyOf(headers);
        }
    }

    public record Page(String dlqTopic, int limit, List<DlqEntry> records) {
        public Page {
            records = List.copyOf(records);
        }
    }

    public record ReplayedRecord(int partition, long offset, String replayId) {
    }

    public record Replay(
            String dlqTopic,
            String originalTopic,
            int limit,
            int replayed,
            List<ReplayedRecord> records) {
        public Replay {
            records = List.copyOf(records);
        }
    }
}
