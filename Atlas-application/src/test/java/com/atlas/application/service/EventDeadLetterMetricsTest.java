package com.atlas.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.application.config.EventDeadLetterConfiguration.EventDeadLetterProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

class EventDeadLetterMetricsTest {
    private static final String TOPIC = "atlas.settlement.ledger-entries";
    private static final EventDeadLetterProperties PROPERTIES = new EventDeadLetterProperties(
            "localhost:9092", List.of(TOPIC), Duration.ofDays(14), 20, 100);

    @Test
    void refreshPublishesRecordCountAndOldestAgePerAllowedTopic() {
        Instant now = Instant.parse("2026-12-17T00:00:00Z");
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        EventDeadLetterMetrics metrics = new EventDeadLetterMetrics(PROPERTIES, meters,
                Clock.fixed(now, ZoneOffset.UTC), topic -> {
                    assertThat(topic).isEqualTo(TOPIC + ".dlq");
                    return new EventDeadLetterMetrics.DlqStatus(3, now.minusSeconds(400));
                });

        metrics.refresh();

        assertThat(meters.find("atlas.event.dlq.records").tag("topic", TOPIC).gauge().value()).isEqualTo(3);
        assertThat(meters.find("atlas.event.dlq.oldest_age_seconds").tag("topic", TOPIC).gauge().value())
                .isEqualTo(400);
    }
}
