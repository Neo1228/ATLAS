package com.atlas.ai.config;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * LLM 연결 설정. {@code providers}가 비어 있으면 기존 단일 공급자 설정을 쓴다.
 *
 * <p>API key는 환경 변수에서만 받고 로그와 예외에 남기지 않는다. 여러 공급자는 OpenAI 호환
 * {@code /chat/completions} 엔드포인트를 순서대로 시도한다.
 */
@ConfigurationProperties(prefix = "atlas.llm")
public record LlmProperties(
        boolean enabled,
        boolean multiProvider,
        String baseUrl,
        String apiKey,
        String model,
        Duration connectTimeout,
        Duration readTimeout,
        int maxAttempts,
        Duration retryBackoff,
        List<Provider> providers,
        CircuitBreaker circuitBreaker) {

    public LlmProperties {
        connectTimeout = connectTimeout == null ? Duration.ofSeconds(2) : connectTimeout;
        readTimeout = readTimeout == null ? Duration.ofSeconds(30) : readTimeout;
        maxAttempts = maxAttempts < 1 ? 2 : maxAttempts;
        retryBackoff = retryBackoff == null ? Duration.ofMillis(300) : retryBackoff;
        providers = providers == null ? List.of() : List.copyOf(providers);
        circuitBreaker = circuitBreaker == null ? new CircuitBreaker(true, 3, Duration.ofSeconds(30)) : circuitBreaker;
        Set<String> names = new HashSet<>();
        for (Provider provider : providers) {
            if (provider.name() == null || provider.name().isBlank()) continue;
            if (!names.add(provider.name())) {
                throw new IllegalArgumentException("duplicate atlas.llm.providers name: " + provider.name());
            }
        }
    }

    /** 연속 실패 뒤 cooldown 동안 공급자를 건너뛰는 설정. */
    public record CircuitBreaker(@DefaultValue("true") boolean enabled,
            @DefaultValue("3") int failureThreshold,
            @DefaultValue("PT30S") Duration cooldown) {
        public CircuitBreaker {
            if (failureThreshold < 1) throw new IllegalArgumentException("failureThreshold must be positive");
            if (cooldown == null || cooldown.isNegative() || cooldown.isZero()) {
                throw new IllegalArgumentException("cooldown must be positive");
            }
        }

        public static CircuitBreaker disabled() {
            return new CircuitBreaker(false, 1, Duration.ofSeconds(1));
        }
    }

    /** 공급자 하나의 연결값. 비어 있는 model 또는 base URL은 조립 단계에서 건너뛴다. */
    public record Provider(
            String name,
            String baseUrl,
            String apiKey,
            String model,
            Duration connectTimeout,
            Duration readTimeout) {
    }
}
