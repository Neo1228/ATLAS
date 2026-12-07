package com.atlas.application.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.ai.config.LlmConfiguration;
import com.atlas.ai.dto.request.ChatCompletionRequest;
import com.atlas.ai.service.ChatCompletionService;
import com.atlas.ai.exception.LlmException;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 실제 OpenAI 호출과 실제 연결 실패로 공급자 metric을 만든다. 기본 테스트에서는 key와 Pushgateway가 없어 skip한다.
 * 결과는 Grafana 대시보드 캡처에만 쓰며, CI 필수 검증이 아니다.
 */
@EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
@EnabledIfEnvironmentVariable(named = "PUSHGATEWAY_URL", matches = ".+")
class LlmProviderMetricsLiveProbeTest {

    private static final String DEAD_BASE_URL = "http://127.0.0.1:9/v1";

    @Test
    void pushesRealProviderMetricsToPushgateway() throws Exception {
        String model = env("ATLAS_LLM_OPENAI_MODEL");
        String openAiBaseUrl = envOrDefault("ATLAS_LLM_OPENAI_BASE_URL", "https://api.openai.com/v1");
        String apiKey = env("OPENAI_API_KEY");
        String pushgateway = env("PUSHGATEWAY_URL");
        int calls = Integer.parseInt(System.getenv().getOrDefault("ATLAS_LLM_PROBE_CALLS", "2"));
        if (calls < 1 || calls > 10) throw new IllegalStateException("ATLAS_LLM_PROBE_CALLS must be 1..10");

        PrometheusMeterRegistry fallbackRegistry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        context(fallbackRegistry)
                .withPropertyValues(
                        "atlas.llm.providers[0].name=dead",
                        "atlas.llm.providers[0].base-url=" + DEAD_BASE_URL,
                        "atlas.llm.providers[0].model=dead-model",
                        "atlas.llm.providers[1].name=openai",
                        "atlas.llm.providers[1].base-url=" + openAiBaseUrl,
                        "atlas.llm.providers[1].api-key=" + apiKey,
                        "atlas.llm.providers[1].model=" + model,
                        "atlas.llm.circuit-breaker.enabled=true",
                        "atlas.llm.circuit-breaker.failure-threshold=3")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ChatCompletionService service = context.getBean(ChatCompletionService.class);
                    for (int i = 0; i < calls; i++) {
                        assertThat(service.complete(new ChatCompletionRequest(
                                List.of(ChatCompletionRequest.Message.user("Reply with exactly: OK")),
                                List.of(), 16, 1000)).message().content()).isNotBlank();
                    }
                });

        PrometheusMeterRegistry circuitRegistry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        context(circuitRegistry)
                .withPropertyValues(
                        "atlas.llm.providers[0].name=dead",
                        "atlas.llm.providers[0].base-url=" + DEAD_BASE_URL,
                        "atlas.llm.providers[0].model=dead-model",
                        "atlas.llm.circuit-breaker.enabled=true",
                        "atlas.llm.circuit-breaker.failure-threshold=2")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ChatCompletionService service = context.getBean(ChatCompletionService.class);
                    for (int i = 0; i < calls; i++) {
                        assertThatThrownBy(() -> service.complete(request()))
                                .isInstanceOf(LlmException.class);
                    }
                    assertThatThrownBy(() -> service.complete(request()))
                            .isInstanceOf(LlmException.class)
                            .hasMessageContaining("cooling down");
                });

        push(pushgateway, "fallback", fallbackRegistry.scrape());
        push(pushgateway, "circuit", circuitRegistry.scrape());
    }

    private static ApplicationContextRunner context(MeterRegistry registry) {
        ObjectMapper mapper = JsonMapper.builder().build();
        return new ApplicationContextRunner()
                .withUserConfiguration(LlmConfiguration.class, LlmProviderMetricsConfiguration.class)
                .withBean(RestClient.Builder.class, RestClient::builder)
                .withBean(ObjectMapper.class, () -> mapper)
                .withBean(MeterRegistry.class, () -> registry)
                .withPropertyValues(
                        "atlas.llm.enabled=true",
                        "atlas.llm.multi-provider=true",
                        "atlas.llm.connect-timeout=PT1S",
                        "atlas.llm.read-timeout=PT60S",
                        "atlas.llm.max-attempts=1");
    }

    private static ChatCompletionRequest request() {
        return new ChatCompletionRequest(List.of(ChatCompletionRequest.Message.user("Reply with exactly: OK")),
                List.of(), 16, 1000);
    }

    private static void push(String baseUrl, String group, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create(baseUrl + "/metrics/job/atlas-llm-provider-" + group))
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = HttpClient.newHttpClient().send(request,
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isBetween(200, 299);
    }

    private static String env(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException(name + " is missing");
        return value;
    }

    private static String envOrDefault(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
