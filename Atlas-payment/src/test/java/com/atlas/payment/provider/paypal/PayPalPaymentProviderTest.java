package com.atlas.payment.provider.paypal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.atlas.payment.exception.PaymentException;
import com.atlas.payment.provider.PaymentOperation;
import com.atlas.payment.dto.request.PaymentRequest;
import java.net.ConnectException;
import java.time.Clock;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import com.atlas.payment.dto.response.PaymentProviderResponse;
import com.atlas.payment.dto.response.PaymentRefundProviderResponse;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Nested;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

/**
 * Provider 장애가 UNKNOWN으로 흡수되는 구조에서, 원인을 로그로 남기는지 검증합니다.
 *
 * <p>이 로그가 없으면 운영자는 "PayPal 장애"와 "base URL·자격 증명 오류"를 구분할 수
 * 없습니다. 실제로 로컬 결제 측정이 세 번 실패했을 때 이 정보가 없어 원인 파악에
 * 시간이 걸렸습니다.
 */
class PayPalPaymentProviderTest {
    private final PayPalRestClient client = mock(PayPalRestClient.class);
    private final PayPalPaymentProvider provider = new PayPalPaymentProvider(client, Clock.systemUTC());
    private ListAppender<ILoggingEvent> appender;
    private Logger providerLogger;

    @BeforeEach
    void attachLogCapture() {
        providerLogger = (Logger) LoggerFactory.getLogger(PayPalPaymentProvider.class);
        appender = new ListAppender<>();
        appender.start();
        providerLogger.addAppender(appender);
        providerLogger.setLevel(Level.WARN);
    }

    @AfterEach
    void detachLogCapture() {
        providerLogger.detachAppender(appender);
    }

    @Test
    void logsStageAndCauseWhenTheProviderIsUnavailable() {
        when(client.createOrder(any(), any(), any(), any(), any(), any()))
                .thenThrow(new PayPalRestClient.PayPalUnavailableException(
                        "PayPal API request failed", new ConnectException("Connection refused")));

        PaymentRequest request = new PaymentRequest(PaymentOperation.AUTHORIZATION,
                UUID.randomUUID(), UUID.randomUUID(), 1000L, "USD", null, null,
                "create-1", "auth-1", "capture-1", "void-1", "return", "cancel");

        assertThatThrownBy(() -> provider.perform(request))
                .isInstanceOf(PaymentException.class)
                .hasFieldOrPropertyWithValue("code", PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE)
                // The cause must survive: it is the only way to tell a network failure
                // from a provider rejection after the service maps this to UNKNOWN.
                .hasCauseInstanceOf(PayPalRestClient.PayPalUnavailableException.class);

        assertThat(appender.list).hasSize(1);
        ILoggingEvent event = appender.list.getFirst();
        assertThat(event.getFormattedMessage())
                .contains("stage=perform")
                .contains("failureType=PayPalUnavailableException")
                .contains("causeType=ConnectException");
    }

    @Nested
    static class PayPalPaymentProviderStatusTest {

        private static final String ORDER_AMOUNT =
                "\"purchase_units\":[{\"amount\":{\"currency_code\":\"USD\",\"value\":\"10.00\"}}]";
        private final Map<String, String> responses = new ConcurrentHashMap<>();
        private final Map<String, Integer> calls = new ConcurrentHashMap<>();
        private HttpServer server;
        private PayPalPaymentProvider provider;

        @BeforeEach
        void startPayPal() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                String key = exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath();
                calls.merge(key, 1, Integer::sum);
                byte[] body = responses.getOrDefault(key, "{}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(body);
                }
            });
            server.start();
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            PayPalProperties properties = new PayPalProperties();
            properties.setBaseUrl(url);
            properties.setCaptureBaseUrl(url);
            properties.setClientId("test-client");
            properties.setClientSecret("test-secret");
            properties.setLocalProxyEnabled(true);
            properties.validateBaseUrl();
            OAuth2AuthorizedClient authorized = mock(OAuth2AuthorizedClient.class);
            when(authorized.getAccessToken()).thenReturn(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER,
                    "test-token", Instant.now(), Instant.now().plusSeconds(300)));
            OAuth2AuthorizedClientManager manager = mock(OAuth2AuthorizedClientManager.class);
            when(manager.authorize(any(OAuth2AuthorizeRequest.class))).thenReturn(authorized);
            provider = new PayPalPaymentProvider(new PayPalRestClient(RestClient.builder(), properties, manager,
                    new ObjectMapper(), Duration.ofMillis(500), Duration.ofSeconds(1)), Clock.systemUTC());
        }

        @AfterEach
        void stopPayPal() {
            server.stop(0);
        }

        @Test
        void statusesOutsideTheHandledSetLeaveThePaymentUnknown() {
            responses.put("GET /v2/checkout/orders/ORDER-1",
                    "{\"id\":\"ORDER-1\",\"status\":\"NEW_ORDER_STATUS\"," + ORDER_AMOUNT + "}");
            assertThat(provider.completeApproval(request(PaymentOperation.AUTHORIZATION, null), "ORDER-1").outcome())
                    .isEqualTo(PaymentProviderResponse.Outcome.UNKNOWN);

            // 대소문자가 다른 값도 PayPal 계약 값이 아니므로 승인으로 보지 않는다.
            responses.put("GET /v2/checkout/orders/ORDER-1",
                    "{\"id\":\"ORDER-1\",\"status\":\"approved\"," + ORDER_AMOUNT + "}");
            assertThat(provider.perform(request(PaymentOperation.AUTHORIZATION, null)).outcome())
                    .isEqualTo(PaymentProviderResponse.Outcome.UNKNOWN);

            responses.put("GET /v2/checkout/orders/ORDER-1",
                    "{\"id\":\"ORDER-1\",\"status\":\"APPROVED\"," + ORDER_AMOUNT + "}");
            responses.put("POST /v2/checkout/orders/ORDER-1/authorize",
                    "{\"id\":\"AUTH-1\",\"status\":\"NEW_AUTHORIZATION_STATUS\"}");
            assertThat(provider.perform(request(PaymentOperation.AUTHORIZATION, null)).outcome())
                    .isEqualTo(PaymentProviderResponse.Outcome.UNKNOWN);

            // capture 요청 응답은 COMPLETED와 PENDING만 확정하고, 거절도 UNKNOWN으로 남긴다.
            responses.put("POST /v2/payments/authorizations/AUTH-1/capture",
                    "{\"id\":\"CAPTURE-1\",\"status\":\"DECLINED\","
                            + "\"amount\":{\"currency_code\":\"USD\",\"value\":\"10.00\"}}");
            assertThat(provider.perform(request(PaymentOperation.CAPTURE, "AUTH-1")).outcome())
                    .isEqualTo(PaymentProviderResponse.Outcome.UNKNOWN);

            responses.put("GET /v2/payments/refunds/REFUND-1", "{\"id\":\"REFUND-1\",\"status\":\"NEW_REFUND_STATUS\"}");
            PaymentRefundProviderResponse refund = provider.getRefund("REFUND-1");
            assertThat(refund.outcome()).isEqualTo(PaymentRefundProviderResponse.Outcome.UNKNOWN);
            assertThat(refund.providerStatus()).isEqualTo("NEW_REFUND_STATUS");
        }

        @Test
        void authorizationResponseWithoutStatusIsUnknown() {
            responses.put("GET /v2/checkout/orders/ORDER-1",
                    "{\"id\":\"ORDER-1\",\"status\":\"APPROVED\"," + ORDER_AMOUNT + "}");
            responses.put("POST /v2/checkout/orders/ORDER-1/authorize", "{\"id\":\"AUTH-1\"}");

            PaymentProviderResponse result = provider.perform(request(PaymentOperation.AUTHORIZATION, null));

            assertThat(result.outcome()).isEqualTo(PaymentProviderResponse.Outcome.UNKNOWN);
        }

        @Test
        void onlyFreshPayerWaitWithoutResourcesIsEvidenceOfAbandonment() {
            for (String status : new String[] {"CREATED", "SAVED", "PAYER_ACTION_REQUIRED"}) {
                PaymentProviderResponse fresh = readOrder(status, "{}");
                assertThat(fresh.outcome()).isEqualTo(PaymentProviderResponse.Outcome.PENDING);
                assertThat(fresh.awaitingBuyerConfirmed()).isTrue();

                PaymentProviderResponse known = readOrder(status,
                        "{\"authorizations\":[{\"id\":\"AUTH-1\",\"status\":\"PENDING\"}]}");
                assertThat(known.outcome()).isEqualTo(PaymentProviderResponse.Outcome.UNKNOWN);
                assertThat(known.awaitingBuyerConfirmed()).isFalse();
            }
            assertThat(calls).doesNotContainKey("POST /v2/checkout/orders/ORDER-1/authorize");
        }

        @Test
        void observedFundsTakePrecedenceOverAnOldOrderStatusAndNeverAuthorizeAgain() {
            PaymentProviderResponse approved = readOrder("APPROVED",
                    "{\"authorizations\":[{\"id\":\"AUTH-1\",\"status\":\"CREATED\"}]}");
            assertThat(approved.outcome()).isEqualTo(PaymentProviderResponse.Outcome.AUTHORIZED);
            assertThat(approved.authorizationId()).isEqualTo("AUTH-1");
            PaymentProviderResponse captured = readOrder("PAYER_ACTION_REQUIRED",
                    "{\"captures\":[{\"id\":\"CAPTURE-1\",\"status\":\"COMPLETED\","
                            + "\"amount\":{\"currency_code\":\"USD\",\"value\":\"10.00\"}}]}");
            assertThat(captured.outcome()).isEqualTo(PaymentProviderResponse.Outcome.CAPTURED);
            assertThat(captured.awaitingBuyerConfirmed()).isFalse();
            assertThat(calls).doesNotContainKey("POST /v2/checkout/orders/ORDER-1/authorize");
        }

        @Test
        void pendingMutationIsNotProofOfPayerInaction() {
            responses.put("POST /v2/checkout/orders/ORDER-1/authorize",
                    "{\"id\":\"AUTH-1\",\"status\":\"PENDING\"}");
            PaymentProviderResponse post = readOrder("APPROVED", "{}");
            assertThat(post.outcome()).isEqualTo(PaymentProviderResponse.Outcome.PENDING);
            assertThat(post.awaitingBuyerConfirmed()).isFalse();
            assertThat(calls).containsEntry("POST /v2/checkout/orders/ORDER-1/authorize", 1);
            PaymentProviderResponse lookup = readOrder("COMPLETED",
                    "{\"authorizations\":[{\"id\":\"AUTH-1\",\"status\":\"PENDING\"}]}");
            assertThat(lookup.awaitingBuyerConfirmed()).isFalse();
        }

        @Test
        void malformedOrMismatchedEvidenceCannotBecomeAPayerWait() {
            for (String payments : new String[] {"null", "{\"captures\":{}}", "{\"authorizations\":[{}]}",
                    "{\"authorizations\":[{\"id\":\"A\"},{\"id\":\"B\"}]}"}) {
                assertThatThrownBy(() -> readOrder("PAYER_ACTION_REQUIRED", payments))
                        .isInstanceOf(PaymentException.class);
            }
            for (String amount : new String[] {ORDER_AMOUNT.replace("10.00", "10.01"),
                    ORDER_AMOUNT.replace("USD", "EUR")}) {
                responses.put("GET /v2/checkout/orders/ORDER-1",
                        "{\"id\":\"ORDER-1\",\"status\":\"APPROVED\"," + amount + "}");
                assertThatThrownBy(() -> provider.completeApproval(request(PaymentOperation.AUTHORIZATION, null),
                        "ORDER-1")).isInstanceOfSatisfying(PaymentException.class,
                                error -> assertThat(error.code()).isEqualTo(PaymentException.Code.INVALID_REQUEST));
            }
            responses.put("GET /v2/checkout/orders/ORDER-1",
                    "{\"id\":\"OTHER\",\"status\":\"CREATED\"," + ORDER_AMOUNT + "}");
            assertThat(provider.completeApproval(request(PaymentOperation.AUTHORIZATION, null), "ORDER-1")
                    .awaitingBuyerConfirmed()).isFalse();
            assertThat(calls).doesNotContainKey("POST /v2/checkout/orders/ORDER-1/authorize");
        }

        @Test
        void noMutationWhenAnOlderOrderSnapshotOmitsKnownFunds() {
            PaymentRequest auth = withExistingFunds(PaymentOperation.AUTHORIZATION, null, "CAPTURE-1");
            returnOrder("APPROVED", "{}");
            assertThat(provider.completeApproval(auth, "ORDER-1").outcome())
                    .isEqualTo(PaymentProviderResponse.Outcome.UNKNOWN);

            PaymentRequest capture = withExistingFunds(PaymentOperation.CAPTURE, null, null);
            assertThat(provider.completeApproval(capture, "ORDER-1").outcome())
                    .isEqualTo(PaymentProviderResponse.Outcome.UNKNOWN);
            assertThat(calls).doesNotContainKey("POST /v2/checkout/orders/ORDER-1/authorize");
        }

        @Test
        void aVoidedOrderOrFailedCaptureAloneDoesNotProveAnExistingApprovalIsGone() {
            PaymentRequest auth = withExistingFunds(PaymentOperation.AUTHORIZATION, "AUTH-1", null);
            returnOrder("VOIDED", "{}");
            assertThat(provider.completeApproval(auth, "ORDER-1").outcome())
                    .isEqualTo(PaymentProviderResponse.Outcome.UNKNOWN);

            returnOrder("VOIDED", "{\"authorizations\":[{\"id\":\"AUTH-1\",\"status\":\"CREATED\"}]}");
            assertThat(provider.completeApproval(auth, "ORDER-1").outcome())
                    .isEqualTo(PaymentProviderResponse.Outcome.UNKNOWN);

            PaymentProviderResponse failedCapture = readOrder("COMPLETED",
                    "{\"captures\":[{\"id\":\"CAPTURE-1\",\"status\":\"FAILED\"}]}");
            assertThat(failedCapture.outcome()).isEqualTo(PaymentProviderResponse.Outcome.UNKNOWN);
            assertThat(failedCapture.captureId()).isEqualTo("CAPTURE-1");
        }

        private static PaymentRequest withExistingFunds(PaymentOperation operation, String auth, String capture) {
            return new PaymentRequest(operation, UUID.randomUUID(), UUID.randomUUID(), 1000L, "USD", "ORDER-1",
                    auth, "create-1", "auth-1", "capture-1", "void-1", "return", "cancel", capture);
        }

        private PaymentProviderResponse readOrder(String status, String payments) {
            returnOrder(status, payments);
            return provider.completeApproval(request(PaymentOperation.AUTHORIZATION, null), "ORDER-1");
        }

        private void returnOrder(String status, String payments) {
            responses.put("GET /v2/checkout/orders/ORDER-1", """
                    {"id":"ORDER-1","status":"%s","purchase_units":[{"amount":{"currency_code":"USD","value":"10.00"},
                    "payments":%s}]}
                    """.formatted(status, payments));
        }

        private static PaymentRequest request(PaymentOperation operation, String authorizationId) {
            return new PaymentRequest(operation, UUID.randomUUID(), UUID.randomUUID(), 1000L, "USD", "ORDER-1",
                    authorizationId, "create-1", "auth-1", "capture-1", "void-1", "return", "cancel");
        }

    }
}
