package com.atlas.ai.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.ai.dto.request.ChatCompletionRequest;
import com.atlas.ai.dto.response.ChatCompletionResponse;
import com.atlas.ai.service.ChatCompletionService;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * 실제 OpenAI 키로 다중 공급자 조립과 호출을 확인하는 smoke. 기본 {@code check}에서는 건너뛴다.
 *
 * <pre>
 * ATLAS_LLM_LIVE_SMOKE=true OPENAI_API_KEY=... ATLAS_LLM_OPENAI_MODEL=gpt-4o-mini \
 * ./gradlew :atlas-application:test --tests '*OpenAiMultiProviderSmokeTest'
 * </pre>
 *
 * <p>키는 환경 변수에서만 읽고 출력하지 않는다.
 */
@EnabledIfEnvironmentVariable(named = "ATLAS_LLM_LIVE_SMOKE", matches = "true")
class OpenAiMultiProviderSmokeTest {

    @Test
    void callsOpenAiThroughTheMultiProviderConfiguration() {
        String baseUrl = envOr("ATLAS_LLM_OPENAI_BASE_URL", "https://api.openai.com/v1");
        String model = System.getenv("ATLAS_LLM_OPENAI_MODEL");
        String apiKey = System.getenv("OPENAI_API_KEY");
        assertThat(model).as("ATLAS_LLM_OPENAI_MODEL").isNotBlank();
        assertThat(apiKey).as("OPENAI_API_KEY").isNotBlank();

        LlmProperties properties = properties(List.of(
                new LlmProperties.Provider("openai", baseUrl, apiKey, model, null, null)));
        ChatCompletionService service = new LlmConfiguration().chatCompletionService(
                RestClient.builder(), JsonMapper.builder().build(), properties);

        ChatCompletionResponse response = service.complete(new ChatCompletionRequest(
                List.of(ChatCompletionRequest.Message.user("Reply with exactly: OK")),
                List.of(), 16, 1000));

        assertThat(service.enabled()).isTrue();
        assertThat(response.message().content()).isNotBlank();
        assertThat(response.usage()).isNotNull();
    }

    @Test
    void fallsBackToOpenAiWhenTheFirstProviderIsUnreachable() {
        String baseUrl = envOr("ATLAS_LLM_OPENAI_BASE_URL", "https://api.openai.com/v1");
        String model = System.getenv("ATLAS_LLM_OPENAI_MODEL");
        String apiKey = System.getenv("OPENAI_API_KEY");
        assertThat(model).as("ATLAS_LLM_OPENAI_MODEL").isNotBlank();
        assertThat(apiKey).as("OPENAI_API_KEY").isNotBlank();

        LlmProperties properties = properties(List.of(
                new LlmProperties.Provider("unreachable", "http://127.0.0.1:9/v1", apiKey, model, null, null),
                new LlmProperties.Provider("openai", baseUrl, apiKey, model, null, null)));
        ChatCompletionService service = new LlmConfiguration().chatCompletionService(
                RestClient.builder(), JsonMapper.builder().build(), properties);

        ChatCompletionResponse response = service.complete(new ChatCompletionRequest(
                List.of(ChatCompletionRequest.Message.user("Reply with exactly: OK")),
                List.of(), 16, 1000));

        assertThat(response.message().content()).isNotBlank();
        assertThat(response.usage()).isNotNull();
    }

    private static LlmProperties properties(List<LlmProperties.Provider> providers) {
        return new LlmProperties(true, true, "", "", "",
                Duration.ofSeconds(1), Duration.ofSeconds(60), 1, Duration.ZERO, providers,
                new LlmProperties.CircuitBreaker(true, 3, Duration.ofSeconds(30)));
    }

    private static String envOr(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
