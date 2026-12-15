package com.atlas.ai.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.ai.dto.request.ChatCompletionRequest;
import com.atlas.ai.service.ChatCompletionService;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Nested;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class LlmConfigurationTest {
    private static final ObjectMapper MAPPER = JsonMapper.builder().build();
    private MockWebServer primary;
    private MockWebServer fallback;

    @BeforeEach
    void start() throws IOException {
        primary = new MockWebServer();
        primary.start();
        fallback = new MockWebServer();
        fallback.start();
    }

    @AfterEach
    void stop() throws IOException {
        primary.shutdown();
        fallback.shutdown();
    }

    @Test
    void assemblesProvidersInConfiguredOrderAndSkipsBlankEntries() {
        LlmProperties properties = new LlmProperties(true, true, "", "", "",
                Duration.ofSeconds(1), Duration.ofSeconds(2), 1, Duration.ZERO,
                List.of(
                        new LlmProperties.Provider("blank", "", "", "m", null, null),
                        new LlmProperties.Provider("primary", primary.url("/v1").toString(), "k", "m", null, null),
                        new LlmProperties.Provider("fallback", fallback.url("/v1").toString(), "k", "m", null, null)),
                new LlmProperties.CircuitBreaker(true, 3, Duration.ofSeconds(30)));
        ChatCompletionService service = new LlmConfiguration().chatCompletionService(
                RestClient.builder(), MAPPER, properties);

        primary.enqueue(new MockResponse().setResponseCode(503));
        fallback.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setBody("""
                {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"fallback"}}]}
                """));

        assertThat(service.enabled()).isTrue();
        assertThat(service.complete(new ChatCompletionRequest(
                List.of(ChatCompletionRequest.Message.user("hi")), List.of(), 100, 1000))
                .message().content()).isEqualTo("fallback");
        assertThat(primary.getRequestCount()).isEqualTo(1);
        assertThat(fallback.getRequestCount()).isEqualTo(1);
    }

    @Test
    void duplicateProviderNamesAreRejected() {
        assertThatThrownBy(() -> new LlmProperties(true, true, "", "", "",
                Duration.ofSeconds(1), Duration.ofSeconds(2), 1, Duration.ZERO,
                List.of(new LlmProperties.Provider("same", "http://a/v1", "", "m", null, null),
                        new LlmProperties.Provider("same", "http://b/v1", "", "m", null, null)),
                new LlmProperties.CircuitBreaker(true, 3, Duration.ofSeconds(30))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("duplicate atlas.llm.providers name");
    }

    @Test
    void disabledConfigurationDoesNotRequireProviderSettings() {
        LlmProperties properties = new LlmProperties(false, true, "", "", "",
                Duration.ofSeconds(1), Duration.ofSeconds(2), 2, Duration.ZERO, List.of(),
                new LlmProperties.CircuitBreaker(true, 3, Duration.ofSeconds(30)));

        ChatCompletionService service = new LlmConfiguration().chatCompletionService(
                RestClient.builder(), MAPPER, properties);

        assertThat(service.enabled()).isFalse();
    }

    @Nested
    static class LlmConfigurationContextTest {


        @Test
        void bindsPropertiesWithDefaultCircuitSettings() {
            new ApplicationContextRunner()
                    .withUserConfiguration(LlmConfiguration.class)
                    .withBean(RestClient.Builder.class, RestClient::builder)
                    .withBean(ObjectMapper.class, () -> JsonMapper.builder().build())
                    .run(context -> assertThat(context).hasNotFailed());
        }

    }
}
