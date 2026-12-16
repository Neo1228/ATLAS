package com.atlas.ai.service.impl;

import com.atlas.ai.dto.request.ChatCompletionRequest;
import com.atlas.ai.dto.response.ChatCompletionResponse;
import com.atlas.ai.exception.LlmException;
import com.atlas.ai.provider.OpenAiChatClient;
import com.atlas.ai.service.ChatCompletionService;
import com.atlas.ai.config.LlmProperties;
import com.atlas.ai.service.LlmProviderObserver;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 예산, 재시도, 활성화 여부, 공급자 cooldown을 적용한다. HTTP 형식은 {@link OpenAiChatClient}가 맡는다.
 *
 * <p>재시도와 공급자 failover는 요청이 공급자에 닿지 않았거나 공급자가 처리하지 않았다고 밝힌 경우
 * (연결 실패, 429, 502·503·504)만 한다. 응답 시간 초과는 이미 과금됐을 수 있어 다른 공급자로 보내지 않는다.
 * 공급자는 설정 순서대로 시도하고, 한 라운드에서 모두 실패하면 다음 라운드를 시작한다. 동기 HTTP 요청 안에서
 * 호출되므로 대기는 짧게 둔다.
 *
 * <p>circuit breaker가 켜져 있으면 공급자별 연속 실패가 임계에 닿을 때 cooldown 동안 그 공급자를 건너뛴다.
 * cooldown이 지나면 probe 한 번만 보내고, 성공하면 닫고 실패하면 다시 연다. 인증 오류(INVALID_RESPONSE)는
 * 공급자 장애가 아니므로 circuit 실패로 세지 않는다.
 */
public class ChatCompletionServiceImpl implements ChatCompletionService {
    /** 동기 요청 스레드가 업스트림 Retry-After를 기다릴 수 있는 최대 시간. 초과하면 재시도하지 않는다. */
    private static final Duration MAX_RETRY_AFTER = Duration.ofSeconds(5);
    private final List<OpenAiChatClient> clients;
    private final int maxAttempts;
    private final Duration retryBackoff;
    private final LlmProviderObserver observer;
    private final LlmProperties.CircuitBreaker circuitSettings;
    private final Clock clock;
    private final Map<String, ProviderCircuit> circuits = new ConcurrentHashMap<>();

    /** 꺼진 서비스. */
    public ChatCompletionServiceImpl() {
        this(List.of(), 1, Duration.ZERO, LlmProviderObserver.NOOP, LlmProperties.CircuitBreaker.disabled(), Clock.systemUTC());
    }

    public ChatCompletionServiceImpl(OpenAiChatClient client, int maxAttempts, Duration retryBackoff) {
        this(client == null ? List.of() : List.of(client), maxAttempts, retryBackoff,
                LlmProviderObserver.NOOP, LlmProperties.CircuitBreaker.disabled(), Clock.systemUTC());
    }

    public ChatCompletionServiceImpl(List<OpenAiChatClient> clients, int maxAttempts, Duration retryBackoff) {
        this(clients, maxAttempts, retryBackoff, LlmProviderObserver.NOOP,
                LlmProperties.CircuitBreaker.disabled(), Clock.systemUTC());
    }

    public ChatCompletionServiceImpl(List<OpenAiChatClient> clients, int maxAttempts, Duration retryBackoff,
            LlmProviderObserver observer) {
        this(clients, maxAttempts, retryBackoff, observer, LlmProperties.CircuitBreaker.disabled(), Clock.systemUTC());
    }

    public ChatCompletionServiceImpl(List<OpenAiChatClient> clients, int maxAttempts, Duration retryBackoff,
            LlmProviderObserver observer, LlmProperties.CircuitBreaker circuitSettings, Clock clock) {
        if (maxAttempts < 1) throw new IllegalArgumentException("maxAttempts must be positive");
        this.clients = List.copyOf(clients);
        this.maxAttempts = maxAttempts;
        this.retryBackoff = retryBackoff;
        this.observer = observer == null ? LlmProviderObserver.NOOP : observer;
        this.circuitSettings = circuitSettings == null ? LlmProperties.CircuitBreaker.disabled() : circuitSettings;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        for (OpenAiChatClient client : this.clients) {
            circuits.put(client.name(), new ProviderCircuit());
        }
    }

    @Override
    public boolean enabled() {
        return !clients.isEmpty();
    }

    @Override
    public ChatCompletionResponse complete(ChatCompletionRequest request) {
        if (clients.isEmpty()) throw new LlmException(LlmException.Code.DISABLED, "LLM is disabled");
        if (request.remainingTokenBudget() <= 0) {
            throw new LlmException(LlmException.Code.BUDGET_EXHAUSTED, "Conversation token budget is exhausted");
        }
        int maxTokens = (int) Math.max(1, Math.min(request.maxCompletionTokens(), request.remainingTokenBudget()));
        LlmException last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            Duration retryAfter = null;
            for (int index = 0; index < clients.size(); index++) {
                OpenAiChatClient client = clients.get(index);
                ProviderCircuit circuit = circuits.get(client.name());
                if (!circuit.allow(clock.instant())) {
                    observer.attempt(client.name(), "circuit_open", Duration.ZERO);
                    notifyFailover(index);
                    continue;
                }
                long started = System.nanoTime();
                try {
                    ChatCompletionResponse response = client.send(request, maxTokens);
                    circuit.success();
                    observer.attempt(client.name(), "success", Duration.ofNanos(System.nanoTime() - started));
                    return response.usage() != null ? response
                            : new ChatCompletionResponse(response.message(), response.finishReason(),
                                    estimate(request, maxTokens));
                } catch (LlmException failure) {
                    if (failure.code() == LlmException.Code.UNAVAILABLE || failure.code() == LlmException.Code.TIMEOUT) {
                        circuit.failure(clock.instant());
                    } else {
                        // 인증·형식 오류는 공급자가 응답한 것이다. circuit을 닫고 probe 상태를 해제한다.
                        circuit.success();
                    }
                    observer.attempt(client.name(), failure.code().name().toLowerCase(Locale.ROOT),
                            Duration.ofNanos(System.nanoTime() - started));
                    if (failure.code() != LlmException.Code.UNAVAILABLE) throw failure;
                    last = failure;
                    if (failure.retryAfter() != null
                            && (retryAfter == null || failure.retryAfter().compareTo(retryAfter) > 0)) {
                        retryAfter = failure.retryAfter();
                    }
                    notifyFailover(index);
                }
            }
            if (attempt < maxAttempts) {
                if (retryAfter != null && retryAfter.compareTo(MAX_RETRY_AFTER) > 0) break;
                pause(attempt, retryAfter);
            }
        }
        if (last == null) {
            throw new LlmException(LlmException.Code.UNAVAILABLE, "all LLM providers are cooling down");
        }
        throw last;
    }

    private void notifyFailover(int index) {
        if (index + 1 < clients.size()) {
            observer.failover(clients.get(index).name(), clients.get(index + 1).name());
        }
    }

    /**
     * 공급자가 usage를 보내지 않으면 상한을 지키기 위해 과대 추정한다. 프롬프트는 문자 1개를 1토큰으로
     * (영문은 대개 4문자당 1토큰, 한글은 음절당 1토큰 안팎), 응답은 허용한 최대치로 센다.
     */
    private static ChatCompletionResponse.Usage estimate(ChatCompletionRequest request, int maxTokens) {
        long chars = 0;
        for (ChatCompletionRequest.Message message : request.messages()) {
            chars += message.content() == null ? 0 : message.content().length();
        }
        return new ChatCompletionResponse.Usage(chars, maxTokens);
    }

    private void pause(int attempt, Duration retryAfter) {
        Duration backoff = retryBackoff.multipliedBy(attempt);
        Duration wait = retryAfter == null || backoff.compareTo(retryAfter) >= 0 ? backoff : retryAfter;
        if (wait.isZero() || wait.isNegative()) return;
        try {
            Thread.sleep(wait.toMillis());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new LlmException(LlmException.Code.UNAVAILABLE, "Interrupted while retrying the LLM call");
        }
    }

    private final class ProviderCircuit {
        private int failures;
        private Instant openUntil;
        private boolean probeInFlight;

        synchronized boolean allow(Instant now) {
            if (!circuitSettings.enabled()) return true;
            if (openUntil == null) return true;
            if (now.isBefore(openUntil)) return false;
            if (probeInFlight) return false;
            probeInFlight = true;
            return true;
        }

        synchronized void success() {
            failures = 0;
            openUntil = null;
            probeInFlight = false;
        }

        synchronized void failure(Instant now) {
            if (!circuitSettings.enabled()) return;
            if (probeInFlight) {
                openUntil = now.plus(circuitSettings.cooldown());
                probeInFlight = false;
                return;
            }
            failures++;
            if (failures >= circuitSettings.failureThreshold()) {
                openUntil = now.plus(circuitSettings.cooldown());
                failures = 0;
            }
        }
    }
}
