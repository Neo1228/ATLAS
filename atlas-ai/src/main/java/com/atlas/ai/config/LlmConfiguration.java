package com.atlas.ai.config;

import com.atlas.ai.service.LlmProviderObserver;
import com.atlas.ai.provider.OpenAiChatClient;
import com.atlas.ai.service.ChatCompletionService;
import com.atlas.ai.service.LlmCircuitSettings;
import com.atlas.ai.service.impl.ChatCompletionServiceImpl;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

/**
 * LLM 클라이언트 조립. 기본은 꺼짐이다. 켜려면 {@code ATLAS_LLM_ENABLED=true}와 base URL, model을 준다.
 * API key는 환경 변수로만 받고 설정 파일과 로그에 쓰지 않는다. key가 없는 로컬 OpenAI 호환 서버도 쓸 수 있게
 * key는 선택이다.
 *
 * <p>{@code atlas.llm.multi-provider=true}이면 {@code atlas.llm.providers}를 순서대로 시도한다. 각 공급자는
 * OpenAI 호환 endpoint이며, model 또는 base URL이 비면 건너뛴다. 첫 공급자가 연결 실패·429·502·503·504를
 * 내면 다음 공급자로 넘어간다. 응답 시간 초과는 이미 과금됐을 수 있어 다른 공급자로 재시도하지 않는다.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(LlmProperties.class)
public class LlmConfiguration {

    ChatCompletionService chatCompletionService(RestClient.Builder builder, ObjectMapper mapper,
            LlmProperties properties) {
        return chatCompletionService(builder, mapper, properties, null);
    }

    @Bean
    ChatCompletionService chatCompletionService(RestClient.Builder builder, ObjectMapper mapper,
            LlmProperties properties, ObjectProvider<LlmProviderObserver> observers) {
        LlmProviderObserver observer = observers == null
                ? LlmProviderObserver.NOOP
                : observers.getIfAvailable(() -> LlmProviderObserver.NOOP);
        if (!properties.enabled()) return new ChatCompletionServiceImpl();
        List<OpenAiChatClient> clients = new ArrayList<>();
        if (properties.multiProvider()) {
            int index = 0;
            for (LlmProperties.Provider provider : properties.providers()) {
                index++;
                if (blank(provider.baseUrl()) || blank(provider.model())) continue;
                String name = blank(provider.name()) ? "provider-" + index : provider.name();
                clients.add(client(name, builder, mapper, provider, properties));
            }
            if (clients.isEmpty()) {
                throw new IllegalStateException("atlas.llm.multi-provider=true requires at least one provider with base-url and model");
            }
        } else {
            if (blank(properties.baseUrl()) || blank(properties.model())) {
                throw new IllegalStateException("atlas.llm.enabled=true requires atlas.llm.base-url and atlas.llm.model");
            }
            clients.add(new OpenAiChatClient("legacy", builder, mapper, properties.baseUrl(), properties.apiKey(),
                    properties.model(), properties.connectTimeout(), properties.readTimeout()));
        }
        LlmCircuitSettings circuit = properties.circuitBreaker().enabled()
                ? new LlmCircuitSettings(true, properties.circuitBreaker().failureThreshold(),
                        properties.circuitBreaker().cooldown())
                : LlmCircuitSettings.disabled();
        return new ChatCompletionServiceImpl(clients, properties.maxAttempts(), properties.retryBackoff(), observer,
                circuit, Clock.systemUTC());
    }

    private static OpenAiChatClient client(String name, RestClient.Builder builder, ObjectMapper mapper,
            LlmProperties.Provider provider, LlmProperties defaults) {
        Duration connectTimeout = provider.connectTimeout() == null
                ? defaults.connectTimeout() : provider.connectTimeout();
        Duration readTimeout = provider.readTimeout() == null
                ? defaults.readTimeout() : provider.readTimeout();
        return new OpenAiChatClient(name, builder, mapper, provider.baseUrl(), provider.apiKey(), provider.model(),
                connectTimeout, readTimeout);
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
