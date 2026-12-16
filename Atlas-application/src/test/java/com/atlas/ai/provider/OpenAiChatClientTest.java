package com.atlas.ai.provider;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class OpenAiChatClientTest {
    private static final Instant NOW = Instant.parse("2026-12-16T00:00:00Z");

    @Test
    void parsesRetryAfterDeltaSecondsAndHttpDate() {
        assertThat(OpenAiChatClient.parseRetryAfter(" 3 ", NOW)).isEqualTo(Duration.ofSeconds(3));
        assertThat(OpenAiChatClient.parseRetryAfter("Wed, 16 Dec 2026 00:00:05 GMT", NOW))
                .isEqualTo(Duration.ofSeconds(5));
        assertThat(OpenAiChatClient.parseRetryAfter("Wed, 16 Dec 2026 00:00:00 GMT", NOW))
                .isEqualTo(Duration.ZERO);
        assertThat(OpenAiChatClient.parseRetryAfter("not-a-date", NOW)).isNull();
        assertThat(OpenAiChatClient.parseRetryAfter(null, NOW)).isNull();
    }
}
