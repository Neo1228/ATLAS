package com.atlas.payment.provider.paypal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.atlas.payment.provider.PayPalReconciliationProvider.PayPalDisputePage;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

class PayPalRestClientReconciliationTest {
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
