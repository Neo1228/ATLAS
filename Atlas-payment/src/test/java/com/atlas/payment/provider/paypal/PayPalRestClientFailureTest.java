package com.atlas.payment.provider.paypal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.atlas.payment.dto.request.PaymentWebhookSignatureRequest;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.client.ClientAuthorizationException;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;
import com.atlas.payment.provider.PayPalReconciliationProvider.PayPalDisputePage;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Nested;

/**
 * 실제 연결 실패(닫힌 포트)에서 모든 PayPal 호출이 provider 장애 예외로 감싸지는지 확인한다.
 * 감싸지 않은 호출은 서비스의 UNKNOWN 처리와 복구 경로를 건너뛰고 HTTP 500 으로 새어 나간다.
 * 실제 Sandbox 장애 주입(EXP-050)에서 승인 반영 중 주문 조회가 이렇게 실패했다.
 */
class PayPalRestClientFailureTest {
    private PayPalRestClient client;
    private PayPalProperties properties;

    @BeforeEach
    void unreachableProvider() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        properties = new PayPalProperties();
        properties.setBaseUrl("http://127.0.0.1:" + closedPort);
        properties.setClientId("test-client");
        properties.setClientSecret("test-secret");
        OAuth2AuthorizedClient authorized = mock(OAuth2AuthorizedClient.class);
        when(authorized.getAccessToken()).thenReturn(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER,
                "test-token", Instant.now(), Instant.now().plusSeconds(300)));
        OAuth2AuthorizedClientManager manager = mock(OAuth2AuthorizedClientManager.class);
        when(manager.authorize(any(OAuth2AuthorizeRequest.class))).thenReturn(authorized);
        client = new PayPalRestClient(RestClient.builder(), properties, manager, new ObjectMapper(),
                Duration.ofMillis(500), Duration.ofSeconds(1));
    }

    @Test
    void orderLookupFailureIsProviderUnavailable() {
        assertUnavailable(() -> client.getOrder("ORDER-1"));
    }

    @Test
    void authorizationVoidFailureIsProviderUnavailable() {
        assertUnavailable(() -> client.voidAuthorization("AUTH-1", "void-request-1"));
    }

    @Test
    void writeAndRefundCallsAreProviderUnavailable() {
        assertUnavailable(() -> client.authorizeOrder("ORDER-1", "authorize-request-1"));
        assertUnavailable(() -> client.captureAuthorization("AUTH-1", new BigDecimal("1.00"), "USD",
                "capture-request-1"));
        assertUnavailable(() -> client.refundCapture("CAPTURE-1", new BigDecimal("1.00"), "USD",
                "refund-request-1"));
        assertUnavailable(() -> client.getRefund("REFUND-1"));
    }

    /**
     * 토큰 발급 실패는 RestClientException 이 아니라 ClientAuthorizationException 으로 올라온다.
     * 감싸지 않으면 결제 서비스의 UNKNOWN 처리를 건너뛰고 HTTP 500 으로 샌다. 잘못된 client
     * 자격 증명으로 실제 Sandbox 토큰 endpoint 를 호출해 같은 예외를 확인했다(EXP-081).
     */
    @Test
    void oauthTokenFailureIsProviderUnavailable() {
        OAuth2AuthorizedClientManager failing = mock(OAuth2AuthorizedClientManager.class);
        when(failing.authorize(any(OAuth2AuthorizeRequest.class))).thenThrow(new ClientAuthorizationException(
                new OAuth2Error("invalid_token_response", "Client Authentication failed", null), "paypal"));
        PayPalRestClient oauthFailing = new PayPalRestClient(RestClient.builder(), properties, failing,
                new ObjectMapper(), Duration.ofMillis(500), Duration.ofSeconds(1));

        assertUnavailable(() -> oauthFailing.getOrder("ORDER-1"));
        assertUnavailable(() -> oauthFailing.captureAuthorization("AUTH-1", new BigDecimal("1.00"), "USD",
                "capture-request-1"));
    }

    /**
     * 서명 헤더가 비면 실제 PayPal 은 200 FAILURE 가 아니라 400 을 준다. 닫힌 포트로 연결하므로
     * PayPal 을 호출했다면 장애 예외가 났을 것이다. 호출 없이 검증 실패로 끝나야 한다.
     */
    @Test
    void blankWebhookSignatureIsRejectedWithoutCallingPayPal() {
        properties.setWebhookId("local-webhook-id");
        PaymentWebhookSignatureRequest blankSignature = new PaymentWebhookSignatureRequest("SHA256withRSA",
                "https://api-m.sandbox.paypal.com/v1/notifications/certs/CERT-1", "transmission-1", " ",
                "2026-11-25T00:00:00Z");

        assertThat(client.verifyWebhook(blankSignature, "{\"id\":\"WH-1\"}").verified()).isFalse();
    }

    private static void assertUnavailable(ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOf(PayPalRestClient.PayPalUnavailableException.class);
    }

    @Nested
    static class PayPalRestClientRoutingTest {


        @Test
        void captureUsesDedicatedBaseUrlWhileOrderLookupAndAuthorizationUseApiBaseUrl() throws IOException {
            List<String> apiRequests = new ArrayList<>();
            List<String> captureRequests = new ArrayList<>();
            List<Integer> apiConnectionPorts = new ArrayList<>();
            List<Integer> captureConnectionPorts = new ArrayList<>();
            HttpServer apiServer = startServer(apiRequests, apiConnectionPorts, path -> path.endsWith("/authorize")
                    ? "{\"id\":\"AUTH-1\",\"status\":\"CREATED\"}"
                    : "{\"id\":\"ORDER-1\",\"status\":\"APPROVED\",\"purchase_units\":["
                            + "{\"amount\":{\"currency_code\":\"USD\",\"value\":\"1.00\"}}]}");
            HttpServer captureServer = startServer(captureRequests, captureConnectionPorts,
                    path -> "{\"id\":\"CAPTURE-1\",\"status\":\"COMPLETED\","
                            + "\"amount\":{\"currency_code\":\"USD\",\"value\":\"1.00\"}}");
            try {
                PayPalProperties properties = new PayPalProperties();
                properties.setBaseUrl(localUrl(apiServer));
                properties.setCaptureBaseUrl(localUrl(captureServer));
                properties.setClientId("test-client");
                properties.setClientSecret("test-secret");
                properties.setLocalProxyEnabled(true);
                properties.validateBaseUrl();

                OAuth2AuthorizedClient authorized = mock(OAuth2AuthorizedClient.class);
                when(authorized.getAccessToken()).thenReturn(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER,
                        "test-token", Instant.now(), Instant.now().plusSeconds(300)));
                OAuth2AuthorizedClientManager manager = mock(OAuth2AuthorizedClientManager.class);
                when(manager.authorize(any(OAuth2AuthorizeRequest.class))).thenReturn(authorized);
                PayPalRestClient client = new PayPalRestClient(RestClient.builder(), properties, manager,
                        new ObjectMapper(), Duration.ofMillis(500), Duration.ofSeconds(1));

                client.getOrder("ORDER-1");
                client.authorizeOrder("ORDER-1", "authorize-request-1");
                client.captureAuthorization("AUTH-1", new BigDecimal("1.00"), "USD", "capture-request-1");
                client.captureAuthorization("AUTH-2", new BigDecimal("1.00"), "USD", "capture-request-2");

                assertThat(apiRequests).containsExactly(
                        "GET /v2/checkout/orders/ORDER-1",
                        "POST /v2/checkout/orders/ORDER-1/authorize");
                assertThat(apiConnectionPorts).hasSize(2);
                assertThat(apiConnectionPorts.get(0)).isEqualTo(apiConnectionPorts.get(1));
                assertThat(captureRequests).containsExactly(
                        "POST /v2/payments/authorizations/AUTH-1/capture",
                        "POST /v2/payments/authorizations/AUTH-2/capture");
                assertThat(captureConnectionPorts).hasSize(2);
                assertThat(captureConnectionPorts.get(0)).isEqualTo(captureConnectionPorts.get(1));
            } finally {
                apiServer.stop(0);
                captureServer.stop(0);
            }
        }

        private static HttpServer startServer(List<String> requests, List<Integer> connectionPorts,
                Function<String, String> responseForPath)
                throws IOException {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                String path = exchange.getRequestURI().getPath();
                requests.add(exchange.getRequestMethod() + " " + path);
                connectionPorts.add(exchange.getRemoteAddress().getPort());
                byte[] body = responseForPath.apply(path).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(body);
                }
            });
            server.start();
            return server;
        }

        private static String localUrl(HttpServer server) {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

    }

    @Nested
    static class PayPalRestClientReconciliationTest {

        @Test
        void readsProviderTransactionDisputeAndRefundFactsWithoutMoneyMovingCalls() throws IOException {
            List<String> requests = new ArrayList<>();
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                String target = exchange.getRequestMethod() + " " + exchange.getRequestURI();
                requests.add(target);
                String path = exchange.getRequestURI().getPath();
                String body = switch (path) {
                    case "/v1/reporting/transactions" -> """
                            {"page":1,"total_pages":2,"transaction_details":[{"transaction_info":{
                              "transaction_id":"CAPTURE-1","transaction_status":"S","transaction_event_code":"T0006",
                              "transaction_amount":{"value":"12.34","currency_code":"USD"}}}]}
                            """;
                    case "/v1/customer/disputes" -> """
                            {"items":[{"dispute_id":"D-1"}],"links":[{"rel":"next",
                              "href":"https://api-m.sandbox.paypal.com/v1/customer/disputes?page=2"}]}
                            """;
                    case "/v1/customer/disputes/D-1" -> """
                            {"dispute_id":"D-1","status":"RESOLVED","dispute_life_cycle_stage":"RESOLVED",
                             "update_time":"2026-11-30T12:00:00Z","dispute_amount":{"value":"12.34","currency_code":"USD"},
                             "disputed_transactions":[{"seller_transaction_id":"CAPTURE-1",
                               "seller_transaction_amount":{"value":"12.34","currency_code":"USD"}}],
                             "dispute_outcome":{"outcome_code":"RESOLVED_BUYER_FAVOUR",
                               "amount_refunded":{"value":"12.34","currency_code":"USD"}}}
                            """;
                    case "/v2/payments/refunds/R-1" -> """
                            {"id":"R-1","status":"COMPLETED","amount":{"value":"12.34","currency_code":"USD"}}
                            """;
                    default -> "{}";
                };
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(bytes);
                }
            });
            server.start();
            try {
                PayPalProperties properties = new PayPalProperties();
                properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
                properties.setClientId("test-client");
                properties.setClientSecret("test-secret");
                properties.setLocalProxyEnabled(true);
                properties.validateBaseUrl();
                OAuth2AuthorizedClient authorized = mock(OAuth2AuthorizedClient.class);
                when(authorized.getAccessToken()).thenReturn(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER,
                        "test-token", Instant.now(), Instant.now().plusSeconds(300)));
                OAuth2AuthorizedClientManager manager = mock(OAuth2AuthorizedClientManager.class);
                when(manager.authorize(any(OAuth2AuthorizeRequest.class))).thenReturn(authorized);
                PayPalRestClient client = new PayPalRestClient(RestClient.builder(), properties, manager,
                        new ObjectMapper(), Duration.ofMillis(500), Duration.ofSeconds(1));

                var transactions = client.searchTransactions(Instant.parse("2026-11-29T00:00:00Z"),
                        Instant.parse("2026-11-30T00:00:00Z"), 1);
                PayPalDisputePage disputes = client.listDisputes(Instant.parse("2026-11-29T00:00:00Z"),
                        Instant.parse("2026-11-30T00:00:00Z"), 1);
                var dispute = client.getDispute(disputes.disputeIds().getFirst());
                var refund = client.getRefundSnapshot("R-1");

                assertThat(transactions.transactions()).containsExactly(new PayPalTransactionPage.PayPalTransactionRecord(
                        "CAPTURE-1", "S", "T0006", new BigDecimal("12.34"), "USD"));
                assertThat(transactions.hasMore()).isTrue();
                assertThat(disputes.disputeIds()).containsExactly("D-1");
                assertThat(disputes.page()).isEqualTo(1);
                assertThat(disputes.hasMore()).isTrue();
                assertThat(dispute.outcomeCode()).isEqualTo("RESOLVED_BUYER_FAVOUR");
                assertThat(refund.refundId()).isEqualTo("R-1");
                assertThat(refund.status()).isEqualTo("COMPLETED");
                assertThat(requests).hasSize(4).allMatch(request -> request.startsWith("GET "));
                assertThat(requests.get(1)).contains("page_size=50", "page=1", "update_time_after=");
            } finally {
                server.stop(0);
            }
        }


    }
}
