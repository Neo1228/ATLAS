package com.atlas.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.application.config.EventDeadLetterConfiguration.EventDeadLetterProperties;
import com.atlas.application.dto.response.EventDeadLetterHttpResponse;
import com.atlas.application.exception.ApplicationException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;

/** DLQ 운영자 조회·replay는 Kafka 없이 저장소 경계를 가짜로 바꿔 검증한다. */
class EventDeadLetterOperatorServiceTest {
    private static final String TOPIC = "atlas.settlement.ledger-entries";
    private static final EventDeadLetterProperties PROPERTIES = new EventDeadLetterProperties(
            "localhost:9092", List.of(TOPIC), Duration.ofDays(14), 20, 100);

    @Test
    void inspectReadsBoundedBatchFromDlqWithoutPublishing() {
        FakeStore store = new FakeStore(List.of(
                record(1, 10, "key-1", "value-1", originalHeaders(TOPIC, 2, 10)),
                record(1, 11, "key-2", "value-2", originalHeaders(TOPIC, 2, 11))));
        EventDeadLetterOperatorService service = new EventDeadLetterOperatorService(PROPERTIES, () -> store);

        EventDeadLetterHttpResponse.Page page = service.inspect(TOPIC, 1);

        assertThat(page.dlqTopic()).isEqualTo(TOPIC + ".dlq");
        assertThat(page.limit()).isEqualTo(1);
        assertThat(page.records()).hasSize(1);
        assertThat(page.records().getFirst().key()).isEqualTo("key-1");
        assertThat(page.records().getFirst().value()).isEqualTo("value-1");
        assertThat(page.records().getFirst().headers())
                .extracting(EventDeadLetterHttpResponse.Header::key)
                .contains("dlq-original-topic", "dlq-original-partition", "dlq-original-offset");
        assertThat(store.readLimit).isEqualTo(1);
        assertThat(store.published).isEmpty();
        assertThat(store.closed).isTrue();
    }

    @Test
    void replayPublishesBackToOriginalTopicWithStableReplayHeader() {
        FakeStore store = new FakeStore(List.of(
                record(1, 10, "key-1", "value-1", originalHeaders(TOPIC, 2, 42))));
        EventDeadLetterOperatorService service = new EventDeadLetterOperatorService(PROPERTIES, () -> store);

        EventDeadLetterHttpResponse.Replay replay = service.replay(TOPIC, 20);

        assertThat(replay.originalTopic()).isEqualTo(TOPIC);
        assertThat(replay.replayed()).isEqualTo(1);
        assertThat(replay.records().getFirst().replayId()).isEqualTo(TOPIC + ":2:42");
        assertThat(store.published).hasSize(1);
        Published published = store.published.getFirst();
        assertThat(published.originalTopic()).isEqualTo(TOPIC);
        assertThat(published.record().key()).isEqualTo("key-1");
        assertThat(published.record().value()).isEqualTo("value-1");
        assertThat(published.replayId()).isEqualTo(TOPIC + ":2:42");

        ProducerRecord<String, String> wire = EventDeadLetterOperatorService.replayRecord(
                TOPIC, store.records.getFirst(), published.replayId());
        assertThat(wire.topic()).isEqualTo(TOPIC);
        assertThat(wire.partition()).isEqualTo(2);
        assertThat(wire.key()).isEqualTo("key-1");
        assertThat(wire.value()).isEqualTo("value-1");
        assertThat(header(wire, "dlq-replay")).isEqualTo(TOPIC + ":2:42");
        assertThat(header(wire, "dlq-original-topic")).isEqualTo(TOPIC);
        assertThat(store.closed).isTrue();
    }

    @Test
    void replayFallsBackToDlqCoordinatesWhenOriginalHeadersAreAbsent() {
        FakeStore store = new FakeStore(List.of(record(1, 7, "raw-key", "{not json", List.of())));
        EventDeadLetterOperatorService service = new EventDeadLetterOperatorService(PROPERTIES, () -> store);

        EventDeadLetterHttpResponse.Replay replay = service.replay(TOPIC, 20);

        assertThat(replay.records().getFirst().replayId()).isEqualTo(TOPIC + ".dlq:1:7");
    }

    @Test
    void replayValidatesAllRecordsBeforePublishingAny() {
        FakeStore store = new FakeStore(List.of(
                record(1, 10, "key-1", "value-1", originalHeaders(TOPIC, 2, 10)),
                record(1, 11, "key-2", "value-2", originalHeaders("atlas.catalog.product-changes", 2, 11))));
        EventDeadLetterOperatorService service = new EventDeadLetterOperatorService(
                PROPERTIES, () -> store);

        assertThatThrownBy(() -> service.replay(TOPIC, 20))
                .isInstanceOf(ApplicationException.class)
                .extracting(exception -> ((ApplicationException) exception).code())
                .isEqualTo(ApplicationException.Code.CONFLICT);
        assertThat(store.published).isEmpty();
        assertThat(store.closed).isTrue();
    }

    @Test
    void rejectsUnknownAndDlqTopicsAndCapsBatchLimit() {
        FakeStore store = new FakeStore(List.of());
        EventDeadLetterOperatorService service = new EventDeadLetterOperatorService(PROPERTIES, () -> store);

        assertThatThrownBy(() -> service.inspect("atlas.unknown", 1))
                .isInstanceOf(ApplicationException.class);
        assertThatThrownBy(() -> service.inspect(TOPIC + ".dlq", 1))
                .isInstanceOf(ApplicationException.class);
        EventDeadLetterHttpResponse.Page page = service.inspect(TOPIC, 1_000);
        assertThat(page.limit()).isEqualTo(100);
        assertThat(store.readLimit).isEqualTo(100);
        EventDeadLetterHttpResponse.Page defaultLimit = service.inspect(TOPIC, null);
        assertThat(defaultLimit.limit()).isEqualTo(20);
    }

    @Test
    void propertiesRejectSilentlyShortRetentionAndInvalidBatchSettings() {
        assertThatThrownBy(() -> new EventDeadLetterProperties("localhost:9092", List.of(TOPIC),
                Duration.ofHours(23), 20, 100))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at least one day");
        assertThatThrownBy(() -> new EventDeadLetterProperties("localhost:9092", List.of(TOPIC + ".dlq"),
                Duration.ofDays(14), 20, 100))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new EventDeadLetterProperties("localhost:9092", List.of(TOPIC),
                Duration.ofDays(14), 50, 20))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static EventDeadLetterOperatorService.DlqRecord record(
            int partition, long offset, String key, String value,
            List<EventDeadLetterOperatorService.DlqHeader> headers) {
        return new EventDeadLetterOperatorService.DlqRecord(
                TOPIC + ".dlq", partition, offset, 1_700_000_000_000L, key, value, headers);
    }

    private static List<EventDeadLetterOperatorService.DlqHeader> originalHeaders(
            String topic, int partition, long offset) {
        return List.of(
                new EventDeadLetterOperatorService.DlqHeader("dlq-original-topic", topic),
                new EventDeadLetterOperatorService.DlqHeader("dlq-original-partition", Integer.toString(partition)),
                new EventDeadLetterOperatorService.DlqHeader("dlq-original-offset", Long.toString(offset)));
    }

    private static String header(ProducerRecord<String, String> record, String name) {
        var header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    private record Published(String originalTopic, EventDeadLetterOperatorService.DlqRecord record, String replayId) {
    }

    private static final class FakeStore extends EventDeadLetterOperatorService.DlqStore {
        private final List<EventDeadLetterOperatorService.DlqRecord> records;
        private final List<Published> published = new ArrayList<>();
        private int readLimit;
        private boolean closed;

        private FakeStore(List<EventDeadLetterOperatorService.DlqRecord> records) {
            this.records = new ArrayList<>(records);
        }

        @Override
        public List<EventDeadLetterOperatorService.DlqRecord> read(String dlqTopic, int limit) {
            this.readLimit = limit;
            return records;
        }

        @Override
        public void publish(String originalTopic, EventDeadLetterOperatorService.DlqRecord record, String replayId) {
            published.add(new Published(originalTopic, record, replayId));
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
