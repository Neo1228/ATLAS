package com.atlas.application.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.atlas.application.exception.EventInFlightException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.listener.ConsumerAwareRecordRecoverer;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.BackOffExecution;
import org.springframework.util.backoff.FixedBackOff;

/**
 * inbox 임대가 살아 있는 이벤트는 DLQ 대상이 아니라 대기 대상이라는 계약(ADR-0169, EventInFlightException)을
 * 고정한다. 다른 재시도 실패는 설정한 횟수 뒤 DLQ로 가고, DLQ 전송이 성공한 건만 dead_lettered counter에 센다.
 */
class NotificationEventConfigurationTest {
    @Test
    void inFlightEventWaitsWithoutEverReachingDlq() {
        BackOff backOff = NotificationEventConfiguration.backOffFor(new EventInFlightException("busy"), 3,
                Duration.ofSeconds(1), Duration.ofSeconds(10));

        assertThat(backOff).isInstanceOf(FixedBackOff.class);
        FixedBackOff fixed = (FixedBackOff) backOff;
        assertThat(fixed.getInterval()).isEqualTo(2_000L);
        assertThat(fixed.getMaxAttempts()).as("횟수 제한 없이 임대 만료를 기다린다")
                .isEqualTo(FixedBackOff.UNLIMITED_ATTEMPTS);
    }

    @Test
    void wrappedInFlightEventAlsoWaitsWithoutDlq() {
        BackOff backOff = NotificationEventConfiguration.backOffFor(
                new IllegalStateException("listener wrapper", new EventInFlightException("busy")), 3,
                Duration.ofSeconds(1), Duration.ofSeconds(10));

        assertThat(((FixedBackOff) backOff).getMaxAttempts()).isEqualTo(FixedBackOff.UNLIMITED_ATTEMPTS);
    }

    @Test
    void otherFailuresRetryTheConfiguredAttempts() {
        BackOffExecution execution = NotificationEventConfiguration
                .backOffFor(new IllegalStateException("db down"), 3, Duration.ofSeconds(1), Duration.ofSeconds(10))
                .start();

        assertThat(execution.nextBackOff()).isEqualTo(1_000L);
        assertThat(execution.nextBackOff()).isEqualTo(2_000L);
        assertThat(execution.nextBackOff()).isEqualTo(BackOffExecution.STOP);
    }

    @Test
    void deadLetterMetricCountsOnlySuccessfulDlqPublishes() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        DeadLetterPublishingRecoverer delegate = mock(DeadLetterPublishingRecoverer.class);
        ConsumerAwareRecordRecoverer recoverer = NotificationEventConfiguration.deadLetterRecoverer(delegate, meters);
        ConsumerRecord<String, String> record = new ConsumerRecord<>("atlas.notification.events", 1, 7L, "acct", "{}");
        IllegalArgumentException failure = new IllegalArgumentException("bad payload");

        recoverer.accept(record, null, failure);
        verify(delegate).accept(record, null, failure);
        assertThat(meters.get("atlas.notification.consumer.dead_lettered").counter().count()).isEqualTo(1.0);

        doThrow(new IllegalStateException("dlq down")).when(delegate)
                .accept(any(ConsumerRecord.class), any(), any());
        assertThatThrownBy(() -> recoverer.accept(record, null, failure))
                .isInstanceOf(IllegalStateException.class);
        assertThat(meters.get("atlas.notification.consumer.dead_lettered").counter().count())
                .as("DLQ 전송 실패는 offset 재시도 대상이라 보낸 건으로 세지 않는다").isEqualTo(1.0);
    }
}
