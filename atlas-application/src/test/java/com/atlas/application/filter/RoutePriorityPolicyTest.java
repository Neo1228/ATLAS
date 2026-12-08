package com.atlas.application.filter;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class RoutePriorityPolicyTest {
    private final RoutePriorityPolicy policy = new RoutePriorityPolicy();

    @Test
    void realPaymentCompletionPathsAreCritical() {
        assertThat(priority("POST", "/api/webhooks/paypal")).isEqualTo(RequestPriority.CRITICAL);
        assertThat(priority("POST", "/api/checkouts/abc/payment")).isEqualTo(RequestPriority.CRITICAL);
        assertThat(priority("GET", "/api/checkouts/abc/payment/return")).isEqualTo(RequestPriority.CRITICAL);
        assertThat(priority("POST", "/api/orders/abc/payment")).isEqualTo(RequestPriority.CRITICAL);
        assertThat(priority("GET", "/api/orders/abc/payment/return")).isEqualTo(RequestPriority.CRITICAL);
        assertThat(priority("POST", "/api/campaigns/c/tickets/t/checkout"))
                .isEqualTo(RequestPriority.CRITICAL);
        assertThat(priority("POST", "/api/internal/order-inventory/reservations"))
                .isEqualTo(RequestPriority.CRITICAL);
        assertThat(priority("POST", "/api/internal/settlement/payouts/p/approve"))
                .isEqualTo(RequestPriority.CRITICAL);
    }

    @Test
    void realTransactionStartAndCancelPathsAreHigh() {
        assertThat(priority("POST", "/api/checkouts/abc/reconcile")).isEqualTo(RequestPriority.HIGH);
        assertThat(priority("POST", "/api/checkouts/abc/cancel")).isEqualTo(RequestPriority.HIGH);
        assertThat(priority("POST", "/api/orders/abc/cancel")).isEqualTo(RequestPriority.HIGH);
        assertThat(priority("GET", "/api/orders/abc/payment/cancel")).isEqualTo(RequestPriority.HIGH);
        assertThat(priority("PUT", "/api/buyers/b/cart/items/s/sku")).isEqualTo(RequestPriority.HIGH);
        assertThat(priority("POST", "/api/buyers/b/cart/checkout")).isEqualTo(RequestPriority.HIGH);
        assertThat(priority("POST", "/api/auth/login")).isEqualTo(RequestPriority.HIGH);
        assertThat(priority("POST", "/api/campaigns/c/tickets")).isEqualTo(RequestPriority.HIGH);
        assertThat(priority("POST", "/api/skus/s/sku/queue-tickets")).isEqualTo(RequestPriority.HIGH);
        assertThat(priority("DELETE", "/api/internal/accounts/a/suspension")).isEqualTo(RequestPriority.HIGH);
        assertThat(priority("POST", "/api/internal/order-inventory/reservations/w/release"))
                .isEqualTo(RequestPriority.HIGH);
    }

    @Test
    void realReadPathsAreNormalLowOrBackground() {
        assertThat(priority("GET", "/api/orders/abc")).isEqualTo(RequestPriority.NORMAL);
        assertThat(priority("GET", "/api/campaigns/c")).isEqualTo(RequestPriority.NORMAL);
        assertThat(priority("GET", "/api/products/search")).isEqualTo(RequestPriority.LOW);
        assertThat(priority("POST", "/api/buyers/b/assistant/turns")).isEqualTo(RequestPriority.LOW);
        assertThat(priority("GET", "/api/internal/payment/paypal/webhook-retries/pending"))
                .isEqualTo(RequestPriority.BACKGROUND);
        assertThat(priority("GET", "/api/internal/settlement/paypal/balance-report/operator/runs"))
                .isEqualTo(RequestPriority.BACKGROUND);
    }

    @Test
    void encodedAndSemicolonPathsUseTheDecodedRoute() {
        assertThat(priority("GET", "/api/%70roducts/1")).isEqualTo(RequestPriority.LOW);
        assertThat(priority("POST", "/api/orders/a/payment;x=1")).isEqualTo(RequestPriority.CRITICAL);
    }

    @Test
    void nonStandardMethodFallsBackToNormalInsteadOfThrowing() {
        assertThat(priority("PROPFIND", "/api/products/1")).isEqualTo(RequestPriority.NORMAL);
    }

    @Test
    void unknownPathFallsBackToNormal() {
        assertThat(priority("GET", "/unmapped/path")).isEqualTo(RequestPriority.NORMAL);
    }

    private RequestPriority priority(String method, String path) {
        return policy.priorityOf(new MockHttpServletRequest(method, path));
    }
}
