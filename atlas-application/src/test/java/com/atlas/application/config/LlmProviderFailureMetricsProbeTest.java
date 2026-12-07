package com.atlas.application.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.ai.config.LlmConfiguration;
import com.atlas.ai.dto.request.ChatCompletionRequest;
import com.atlas.ai.exception.LlmException;
import com.atlas.ai.service.ChatCompletionService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 실제 연결 실패와 circuit open만으로 metric을 만든다. 성공 공급자 호출이 없어도 circuit 경로의
 * dashboard panel을 실제 값으로 캡처하기 위한 보조 probe다. 기본 테스트에서는 skip한다.
 */
@EnabledIfEnvironmentVariable(named = "PUSHGATEWAY_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "ATLAS_LLM_FAILURE_PROBE", matches = "true")
class LlmProviderFailureMetricsProbeTest {

    @Test
    void pushesCircuitFailureMetricsToPushgateway() throws Exception {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        new ApplicationContextRunner()
                .withUserConfiguration(LlmConfiguration.class, LlmProviderMetricsConfiguration.class)
                .withBean(RestClient.Builder.class, RestClient::builder)
                .withBean(ObjectMapper.class, () -> JsonMapper.builder().build())
                .withBean(MeterRegistry.class, () -> registry)
                .withPropertyValues(
                        "atlas.llm.enabled=true",
                        "atlas.llm.multi-provider=true",
                        "atlas.llm.connect-timeout=PT1S",
                        "atlas.llm.read-timeout=PT1S",
                        "atlas.llm.max-attempts=1",
                        "atlas.llm.providers[0].name=dead",
                        "atlas.llm.providers[0].base-url=http://127.0.0.1:9/v1",
                        "atlas.llm.providers[0].model=dead-model",
                        "atlas.llm.circuit-breaker.enabled=true",
                        "atlas.llm.circuit-breaker.failure-threshold=2")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ChatCompletionService service = context.getBean(ChatCompletionService.class);
                    for (int i = 0; i < 2; i++) {
                        assertThatThrownBy(() -> service.complete(request()))
                                .isInstanceOf(LlmException.class);
                    }
                    assertThatThrownBy(() -> service.complete(request()))
                            .isInstanceOf(LlmException.class)
                            .hasMessageContaining("cooling down");
                });

        String pushgateway = System.getenv("PUSHGATEWAY_URL");
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create(pushgateway + "/metrics/job/atlas-llm-provider-failure"))
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString(registry.scrape()))
                .build();
        HttpResponse<String> response = HttpClient.newHttpClient().send(request,
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isBetween(200, 299);
    }

    private static ChatCompletionRequest request() {
        return new ChatCompletionRequest(List.of(ChatCompletionRequest.Message.user("Reply with exactly: OK")),
                List.of(), 16, 1000);
    }
}
