package com.atlas.ai.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.ai.dto.request.ChatCompletionRequest;
import com.atlas.ai.dto.response.ChatCompletionResponse;
import com.atlas.ai.exception.LlmException;
import com.atlas.ai.config.LlmProperties;
import com.atlas.ai.service.LlmProviderObserver;
import com.atlas.ai.provider.OpenAiChatClient;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import java.util.Set;
import org.junit.jupiter.api.Nested;

class ChatCompletionServiceImplTest {
    private static final ObjectMapper MAPPER = JsonMapper.builder().build();
    private MockWebServer server;

    @BeforeEach
    void start() throws IOException {
        server = new MockWebServer();
        server.start();
    }

    @AfterEach
    void stop() throws IOException {
        server.shutdown();
    }

    private ChatCompletionServiceImpl service(Duration readTimeout) {
        return new ChatCompletionServiceImpl(client(server, readTimeout), 2, Duration.ZERO);
    }

    private static OpenAiChatClient client(MockWebServer target, Duration readTimeout) {
        return client("test", target, readTimeout);
    }

    private static OpenAiChatClient client(String name, MockWebServer target, Duration readTimeout) {
        return new OpenAiChatClient(name, RestClient.builder(), MAPPER, target.url("/v1").toString(),
                "test-key", "test-model", Duration.ofSeconds(1), readTimeout);
    }

    private static ChatCompletionRequest request(long remainingBudget) {
        return new ChatCompletionRequest(List.of(ChatCompletionRequest.Message.system("s"), ChatCompletionRequest.Message.user("러닝화 찾아줘")),
                List.of(new ChatCompletionRequest.Tool("search_products", "search",
                        Map.of("type", "object", "properties", Map.of()))), 600, remainingBudget);
    }

    @Test
    void sendsToolsAndClampsResponseTokensToRemainingBudgetThenParsesToolCalls() throws Exception {
        server.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setBody("""
                {"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,
                  "tool_calls":[{"id":"call_1","type":"function",
                    "function":{"name":"search_products","arguments":"{\\"query\\":\\"러닝화\\"}"}}]}}],
                 "usage":{"prompt_tokens":120,"completion_tokens":15}}
                """));

        ChatCompletionResponse response = service(Duration.ofSeconds(2)).complete(request(250));

        assertThat(response.message().toolCalls()).singleElement().satisfies(call -> {
            assertThat(call.name()).isEqualTo("search_products");
            assertThat(call.argumentsJson()).isEqualTo("{\"query\":\"러닝화\"}");
        });
        assertThat(response.usage().total()).isEqualTo(135);
        RecordedRequest sent = server.takeRequest(1, TimeUnit.SECONDS);
        assertThat(sent.getPath()).isEqualTo("/v1/chat/completions");
        assertThat(sent.getHeader("Authorization")).isEqualTo("Bearer test-key");
        JsonNode body = MAPPER.readTree(sent.getBody().readUtf8());
        assertThat(body.path("max_tokens").asInt()).isEqualTo(250);
        assertThat(body.path("tools").path(0).path("function").path("name").asString()).isEqualTo("search_products");
    }

    @Test
    void retriesUnavailableProviderButNotReadTimeoutBecauseTheProviderMayHaveBilledIt() {
        server.enqueue(new MockResponse().setResponseCode(503));
        server.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setBody("""
                {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"ok"}}],
                 "usage":{"prompt_tokens":1,"completion_tokens":1}}
                """));
        assertThat(service(Duration.ofSeconds(2)).complete(request(1000)).message().content()).isEqualTo("ok");
        assertThat(server.getRequestCount()).isEqualTo(2);

        server.enqueue(new MockResponse().setBody("{}").setHeadersDelay(2, TimeUnit.SECONDS));
        assertThatThrownBy(() -> service(Duration.ofMillis(200)).complete(request(1000)))
                .isInstanceOfSatisfying(LlmException.class,
                        failure -> assertThat(failure.code()).isEqualTo(LlmException.Code.TIMEOUT));
        assertThat(server.getRequestCount()).isEqualTo(3);
    }

    @Test
    void unavailableProviderFallsBackToTheNextProvider() throws Exception {
        MockWebServer fallback = new MockWebServer();
        fallback.start();
        try {
            server.enqueue(new MockResponse().setResponseCode(503));
            fallback.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setBody("""
                    {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"fallback"}}],
                     "usage":{"prompt_tokens":1,"completion_tokens":1}}
                    """));
            List<String> events = new ArrayList<>();
            LlmProviderObserver observer = new LlmProviderObserver() {
                @Override
                public void attempt(String provider, String outcome, Duration latency) {
                    events.add(provider + ":" + outcome);
                }

                @Override
                public void failover(String fromProvider, String toProvider) {
                    events.add(fromProvider + "->" + toProvider);
                }
            };
            var service = new ChatCompletionServiceImpl(
                    List.of(client("primary", server, Duration.ofSeconds(2)),
                            client("fallback", fallback, Duration.ofSeconds(2))),
                    1, Duration.ZERO, observer);

            assertThat(service.complete(request(1000)).message().content()).isEqualTo("fallback");
            assertThat(server.getRequestCount()).isEqualTo(1);
            assertThat(fallback.getRequestCount()).isEqualTo(1);
            assertThat(events).containsExactly("primary:unavailable", "primary->fallback", "fallback:success");
        } finally {
            fallback.shutdown();
        }
    }

    @Test
    void readTimeoutDoesNotFailOverToAnotherProvider() throws Exception {
        MockWebServer fallback = new MockWebServer();
        fallback.start();
        try {
            server.enqueue(new MockResponse().setBody("{}").setHeadersDelay(2, TimeUnit.SECONDS));
            fallback.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setBody("""
                    {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"must not be used"}}]}
                    """));
            var service = new ChatCompletionServiceImpl(
                    List.of(client(server, Duration.ofMillis(200)), client(fallback, Duration.ofSeconds(2))),
                    2, Duration.ZERO);

            assertThatThrownBy(() -> service.complete(request(1000)))
                    .isInstanceOfSatisfying(LlmException.class,
                            failure -> assertThat(failure.code()).isEqualTo(LlmException.Code.TIMEOUT));
            assertThat(fallback.getRequestCount()).isZero();
        } finally {
            fallback.shutdown();
        }
    }

    @Test
    void opensCircuitAfterConsecutiveFailuresAndProbesAfterCooldown() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-07T00:00:00Z"));
        var service = new ChatCompletionServiceImpl(
                List.of(client("primary", server, Duration.ofSeconds(2))),
                1, Duration.ZERO, LlmProviderObserver.NOOP,
                new LlmProperties.CircuitBreaker(true, 3, Duration.ofSeconds(30)), clock);

        for (int i = 0; i < 3; i++) {
            server.enqueue(new MockResponse().setResponseCode(503));
            assertThatThrownBy(() -> service.complete(request(1000)))
                    .isInstanceOfSatisfying(LlmException.class,
                            failure -> assertThat(failure.code()).isEqualTo(LlmException.Code.UNAVAILABLE));
        }
        assertThat(server.getRequestCount()).isEqualTo(3);

        assertThatThrownBy(() -> service.complete(request(1000)))
                .isInstanceOfSatisfying(LlmException.class,
                        failure -> assertThat(failure.code()).isEqualTo(LlmException.Code.UNAVAILABLE));
        assertThat(server.getRequestCount()).isEqualTo(3);

        clock.advance(Duration.ofSeconds(31));
        server.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setBody("""
                {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"recovered"}}]}
                """));
        assertThat(service.complete(request(1000)).message().content()).isEqualTo("recovered");
        assertThat(server.getRequestCount()).isEqualTo(4);
    }

    @Test
    void retries429AfterRetryAfterHeaderInsteadOfShortBackoff() {
        server.enqueue(new MockResponse().setResponseCode(429).setHeader("Retry-After", "1"));
        server.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setBody("""
                {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"after-wait"}}],
                 "usage":{"prompt_tokens":1,"completion_tokens":1}}
                """));
        var service = new ChatCompletionServiceImpl(client(server, Duration.ofSeconds(2)), 2, Duration.ZERO);
        long started = System.nanoTime();

        assertThat(service.complete(request(1000)).message().content()).isEqualTo("after-wait");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(server.getRequestCount()).isEqualTo(2);
        assertThat(elapsedMs).as("Retry-After 1s를 짧은 backoff 대신 기다린다").isGreaterThanOrEqualTo(900);
    }

    @Test
    void longRetryAfterStillFallsBackToAnotherProviderWithoutWaiting() throws Exception {
        MockWebServer fallback = new MockWebServer();
        fallback.start();
        try {
            server.enqueue(new MockResponse().setResponseCode(429).setHeader("Retry-After", "3600"));
            fallback.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setBody("""
                    {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"fallback"}}],
                     "usage":{"prompt_tokens":1,"completion_tokens":1}}
                    """));
            var service = new ChatCompletionServiceImpl(
                    List.of(client("primary", server, Duration.ofSeconds(2)),
                            client("fallback", fallback, Duration.ofSeconds(2))),
                    2, Duration.ZERO);
            long started = System.nanoTime();

            assertThat(service.complete(request(1000)).message().content()).isEqualTo("fallback");
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

            assertThat(server.getRequestCount()).isEqualTo(1);
            assertThat(fallback.getRequestCount()).isEqualTo(1);
            assertThat(elapsedMs).as("fallback 제공자가 있으면 Retry-After 대기를 시작하지 않는다").isLessThan(1000);
        } finally {
            fallback.shutdown();
        }
    }

    @Test
    void longRetryAfterStopsRetryInsteadOfBlockingTheRequestThread() {
        server.enqueue(new MockResponse().setResponseCode(429).setHeader("Retry-After", "3600"));
        var service = new ChatCompletionServiceImpl(client(server, Duration.ofSeconds(2)), 3, Duration.ZERO);
        long started = System.nanoTime();

        assertThatThrownBy(() -> service.complete(request(1000)))
                .isInstanceOfSatisfying(LlmException.class,
                        failure -> assertThat(failure.code()).isEqualTo(LlmException.Code.UNAVAILABLE));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(elapsedMs).as("5초 상한을 넘는 Retry-After는 기다리지 않는다").isLessThan(1000);
    }

    @Test
    void authenticationFailureDoesNotFailOverToAnotherProvider() throws Exception {
        MockWebServer fallback = new MockWebServer();
        fallback.start();
        try {
            server.enqueue(new MockResponse().setResponseCode(401));
            fallback.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setBody("""
                    {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"must not be used"}}]}
                    """));
            var service = new ChatCompletionServiceImpl(
                    List.of(client(server, Duration.ofSeconds(2)), client(fallback, Duration.ofSeconds(2))),
                    1, Duration.ZERO);

            assertThatThrownBy(() -> service.complete(request(1000)))
                    .isInstanceOfSatisfying(LlmException.class,
                            failure -> assertThat(failure.code()).isEqualTo(LlmException.Code.INVALID_RESPONSE));
            assertThat(fallback.getRequestCount()).isZero();
        } finally {
            fallback.shutdown();
        }
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        private MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void exhaustedBudgetIsRefusedWithoutCallingTheProvider() {
        assertThatThrownBy(() -> service(Duration.ofSeconds(2)).complete(request(0)))
                .isInstanceOfSatisfying(LlmException.class,
                        failure -> assertThat(failure.code()).isEqualTo(LlmException.Code.BUDGET_EXHAUSTED));
        assertThat(server.getRequestCount()).isZero();
    }

    @Nested
    static class ShoppingAssistantReplyAmountGuardTest {

        private static final Set<Long> SERVER = Set.of(39_000L, 78_000L, 50_000L);
        private static final String LINK = "https://www.sandbox.paypal.com/checkoutnow?token=5O190127TN364715T";

        @Test
        void acceptsServerAmountsInEveryCurrencyNotationAndTheIssuedApprovalLink() {
            assertThat(ShoppingAssistantServiceImpl.ReplyAmountGuard.matchesServer(
                    "1개 39,000원, 2개면 78000 KRW, 상한은 ₩50,000이고 3만 9천원짜리도 있어요. 2개 담았습니다.",
                    SERVER, null)).isTrue();
            assertThat(ShoppingAssistantServiceImpl.ReplyAmountGuard.matchesServer("승인 링크: " + LINK, SERVER, LINK)).isTrue();
        }

        @Test
        void rejectsAnyAmountOrLinkTheServerDidNotProduce() {
            assertThat(ShoppingAssistantServiceImpl.ReplyAmountGuard.matchesServer("합계 38,000원입니다", SERVER, null)).isFalse();
            assertThat(ShoppingAssistantServiceImpl.ReplyAmountGuard.matchesServer("3.9만원입니다", SERVER, null)).isFalse();
            assertThat(ShoppingAssistantServiceImpl.ReplyAmountGuard.matchesServer("About $29.90", SERVER, null)).isFalse();
            assertThat(ShoppingAssistantServiceImpl.ReplyAmountGuard.matchesServer("결제: https://paypal.evil.example/pay", SERVER, LINK)).isFalse();
            assertThat(ShoppingAssistantServiceImpl.ReplyAmountGuard.matchesServer("결제: " + LINK, SERVER, null)).isFalse();
        }

    }
}
