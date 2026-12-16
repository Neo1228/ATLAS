package com.atlas.application.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Base64;
import org.junit.jupiter.api.Test;
import com.atlas.account.exception.AccountException;
import com.atlas.account.service.AccountService;
import com.atlas.admission.service.AdmissionService;
import com.atlas.admission.service.CampaignService;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.order.service.OrderService;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.servlet.HandlerMapping;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PayoutRecipientCipherTest {
    private static final String KEY = Base64.getEncoder().encodeToString(new byte[32]);

    @Test
    void encryptsRecipientWithFreshIvAndRoundTrips() {
        PayoutRecipientCipher cipher = new PayoutRecipientCipher(KEY);

        String first = cipher.encrypt("seller@example.test");
        String second = cipher.encrypt("seller@example.test");

        assertThat(first).startsWith("v2:active:").doesNotContain("seller@example.test").isNotEqualTo(second);
        assertThat(cipher.decrypt(first)).isEqualTo("seller@example.test");
    }


    @Test
    void fingerprintsAreStableKeyedAndNeverExposeTheRecipient() {
        PayoutRecipientCipher cipher = new PayoutRecipientCipher(KEY);
        String email = "seller@example.test";

        String first = cipher.fingerprint(email);
        String second = cipher.fingerprint(email);
        byte[] otherKeyBytes = new byte[32];
        otherKeyBytes[0] = 1;
        String otherKey = new PayoutRecipientCipher(Base64.getEncoder().encodeToString(otherKeyBytes))
                .fingerprint(email);

        assertThat(first).hasSize(64).isEqualTo(second).doesNotContain(email);
        assertThat(otherKey).isNotEqualTo(first);
    }


    @Test
    void decryptsPriorKeyIdDuringControlledRotation() {
        PayoutRecipientCipher oldCipher = new PayoutRecipientCipher(KEY, "key-old", "");
        String encrypted = oldCipher.encrypt("seller@example.test");
        byte[] newKeyBytes = new byte[32];
        newKeyBytes[0] = 2;
        String newKey = Base64.getEncoder().encodeToString(newKeyBytes);
        PayoutRecipientCipher rotated = new PayoutRecipientCipher(newKey, "key-new", "key-old=" + KEY);

        assertThat(rotated.decrypt(encrypted)).isEqualTo("seller@example.test");
        assertThat(rotated.encrypt("seller@example.test")).startsWith("v2:key-new:");
    }
    @Test
    void rejectsTamperedCiphertextAndInvalidEncryptionKey() {
        PayoutRecipientCipher cipher = new PayoutRecipientCipher(KEY);
        String encrypted = cipher.encrypt("seller@example.test");
        // 암호문 바이트 하나를 뒤집어 확실히 변조한다. base64url 문자열의 끝 글자는 쓰이지 않는 비트를 가질 수 있어
        // 그 글자만 바꾸면 디코딩 결과가 같아 변조가 되지 않는다(이 봉투 길이에서 약 6%).
        int envelopeStart = encrypted.lastIndexOf(':') + 1;
        byte[] envelope = Base64.getUrlDecoder().decode(encrypted.substring(envelopeStart));
        envelope[envelope.length - 1] ^= 0x01;
        String tampered = encrypted.substring(0, envelopeStart)
                + Base64.getUrlEncoder().withoutPadding().encodeToString(envelope);

        assertThatThrownBy(() -> cipher.decrypt(tampered)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PayoutRecipientCipher("not-base64"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new PayoutRecipientCipher(Base64.getEncoder().encodeToString(new byte[16])))
                .isInstanceOf(IllegalStateException.class);
    }

    @Nested
    static class PaymentRecoveryStatusOwnershipTest {

        @AfterEach
        void clearSecurityContext() {
            SecurityContextHolder.clearContext();
        }

        @Test
        void paymentStatusRouteRequiresOrderOwnership() {
            UUID accountId = UUID.randomUUID();
            UUID orderId = UUID.randomUUID();
            String buyerRef = "buyer-123";
            AccountService accounts = mock(AccountService.class);
            OrderService orders = mock(OrderService.class);
            AccountOwnershipInterceptor interceptor = new AccountOwnershipInterceptor(accounts, orders,
                    mock(CheckoutPaymentService.class), mock(CampaignService.class), mock(AdmissionService.class));
            Jwt token = Jwt.withTokenValue("test-token").header("alg", "none")
                    .subject(accountId.toString()).build();
            SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(token));
            when(accounts.buyerRef(accountId)).thenReturn(buyerRef);
            when(orders.isOwnedByBuyer(orderId, buyerRef)).thenReturn(false);

            MockHttpServletRequest request = new MockHttpServletRequest("GET",
                    "/api/orders/" + orderId + "/payment/status");
            request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,
                    "/api/orders/{orderId}/payment/status");
            request.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE,
                    Map.of("orderId", orderId.toString()));

            assertThrows(AccountException.class,
                    () -> interceptor.preHandle(request, new MockHttpServletResponse(), new Object()));
            verify(orders).isOwnedByBuyer(orderId, buyerRef);
        }

    }

    @Nested
    static class InternalReservationBulkheadFilterTest {


        @Test
        void rejectsReservationRequestWhenPermitIsHeld() throws Exception {
            InternalReservationBulkheadFilter filter =
                    new InternalReservationBulkheadFilter(1, Duration.ZERO);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                Future<Integer> first = executor.submit(() -> {
                    MockHttpServletResponse response = new MockHttpServletResponse();
                    filter.doFilter(request(), response, (ignoredRequest, ignoredResponse) -> {
                        entered.countDown();
                        try {
                            release.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException exception) {
                            Thread.currentThread().interrupt();
                            throw new IOException(exception);
                        }
                    });
                    return response.getStatus();
                });
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

                MockHttpServletResponse rejected = new MockHttpServletResponse();
                filter.doFilter(request(), rejected, (ignoredRequest, ignoredResponse) -> { });

                assertThat(rejected.getStatus()).isEqualTo(429);
                assertThat(rejected.getHeader("Retry-After")).isEqualTo("1");
                release.countDown();
                assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(200);
            }
        }

        @Test
        void encodedInternalPathStillUsesNormalizedServletPath() throws Exception {
            InternalReservationBulkheadFilter filter =
                    new InternalReservationBulkheadFilter(1, Duration.ZERO);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                Future<Integer> first = executor.submit(() -> {
                    filter.doFilter(request(), new MockHttpServletResponse(), (ignoredRequest, ignoredResponse) -> {
                        entered.countDown();
                        try {
                            release.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException exception) {
                            Thread.currentThread().interrupt();
                            throw new IOException(exception);
                        }
                    });
                    return 200;
                });
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

                MockHttpServletRequest encoded = new MockHttpServletRequest("POST",
                        "/api/internal/order-inventory/reservations");
                encoded.setServletPath("/api/internal/order-inventory/reservations");
                MockHttpServletResponse response = new MockHttpServletResponse();
                filter.doFilter(encoded, response, (ignoredRequest, ignoredResponse) -> { });

                assertThat(response.getStatus()).isEqualTo(429);
                release.countDown();
                assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(200);
            }
        }

        @Test
        void ignoresNonReservationPathsWhenPermitIsHeld() throws Exception {
            InternalReservationBulkheadFilter filter =
                    new InternalReservationBulkheadFilter(1, Duration.ZERO);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                Future<Integer> first = executor.submit(() -> {
                    filter.doFilter(request(), new MockHttpServletResponse(), (ignoredRequest, ignoredResponse) -> {
                        entered.countDown();
                        try {
                            release.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException exception) {
                            Thread.currentThread().interrupt();
                            throw new IOException(exception);
                        }
                    });
                    return 200;
                });
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

                MockHttpServletResponse other = new MockHttpServletResponse();
                filter.doFilter(new MockHttpServletRequest("GET", "/api/products"), other,
                        (ignoredRequest, ignoredResponse) -> { });

                assertThat(other.getStatus()).isEqualTo(200);
                release.countDown();
                assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(200);
            }
        }

        private static MockHttpServletRequest request() {
            MockHttpServletRequest request = new MockHttpServletRequest("POST",
                    "/api/internal/order-inventory/reservations");
            request.setServletPath("/api/internal/order-inventory/reservations");
            return request;
        }

    }
}
