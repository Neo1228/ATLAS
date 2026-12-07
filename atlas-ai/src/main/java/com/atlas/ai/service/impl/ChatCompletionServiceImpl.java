package com.atlas.ai.service.impl;

import com.atlas.ai.dto.request.ChatCompletionRequest;
import com.atlas.ai.dto.response.ChatCompletionResponse;
import com.atlas.ai.exception.LlmException;
import com.atlas.ai.service.LlmProviderObserver;
import com.atlas.ai.provider.OpenAiChatClient;
import com.atlas.ai.service.ChatCompletionService;
import java.time.Duration;
import java.util.List;
import java.util.Locale;

/**
 * 예산, 재시도, 활성화 여부를 적용한다. HTTP 형식은 {@link OpenAiChatClient}가 맡는다.
 *
 * <p>재시도와 공급자 failover는 요청이 공급자에 닿지 않았거나 공급자가 처리하지 않았다고 밝힌 경우
 * (연결 실패, 429, 502·503·504)만 한다. 응답 시간 초과는 이미 과금됐을 수 있어 다른 공급자로 보내지 않는다.
 * 공급자는 설정 순서대로 시도하고, 한 라운드에서 모두 실패하면 다음 라운드를 시작한다. 동기 HTTP 요청 안에서
 * 호출되므로 대기는 짧게 둔다.
 */
public class ChatCompletionServiceImpl implements ChatCompletionService {
    private final List<OpenAiChatClient> clients;
    private final int maxAttempts;
    private final Duration retryBackoff;
    private final LlmProviderObserver observer;

    /** 꺼진 서비스. */
    public ChatCompletionServiceImpl() {
        this(List.of(), 1, Duration.ZERO, LlmProviderObserver.NOOP);
    }

    public ChatCompletionServiceImpl(OpenAiChatClient client, int maxAttempts, Duration retryBackoff) {
        this(client == null ? List.of() : List.of(client), maxAttempts, retryBackoff, LlmProviderObserver.NOOP);
    }

    public ChatCompletionServiceImpl(List<OpenAiChatClient> clients, int maxAttempts, Duration retryBackoff) {
        this(clients, maxAttempts, retryBackoff, LlmProviderObserver.NOOP);
    }

    public ChatCompletionServiceImpl(List<OpenAiChatClient> clients, int maxAttempts, Duration retryBackoff,
            LlmProviderObserver observer) {
        if (maxAttempts < 1) throw new IllegalArgumentException("maxAttempts must be positive");
        this.clients = List.copyOf(clients);
        this.maxAttempts = maxAttempts;
        this.retryBackoff = retryBackoff;
        this.observer = observer == null ? LlmProviderObserver.NOOP : observer;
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
            for (int index = 0; index < clients.size(); index++) {
                OpenAiChatClient client = clients.get(index);
                long started = System.nanoTime();
                try {
                    ChatCompletionResponse response = client.send(request, maxTokens);
                    observer.attempt(client.name(), "success", Duration.ofNanos(System.nanoTime() - started));
                    return response.usage() != null ? response
                            : new ChatCompletionResponse(response.message(), response.finishReason(),
                                    estimate(request, maxTokens));
                } catch (LlmException failure) {
                    observer.attempt(client.name(), failure.code().name().toLowerCase(Locale.ROOT),
                            Duration.ofNanos(System.nanoTime() - started));
                    if (failure.code() != LlmException.Code.UNAVAILABLE) throw failure;
                    last = failure;
                    if (index + 1 < clients.size()) {
                        observer.failover(client.name(), clients.get(index + 1).name());
                    }
                }
            }
            if (attempt < maxAttempts) pause(attempt);
        }
        throw last;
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

    private void pause(int attempt) {
        try {
            Thread.sleep(retryBackoff.multipliedBy(attempt));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new LlmException(LlmException.Code.UNAVAILABLE, "Interrupted while retrying the LLM call");
        }
    }
}
