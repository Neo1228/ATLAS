package com.atlas.application.filter;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.util.UrlPathHelper;

/** HTTP method와 실제 controller path로 요청 우선순위를 결정한다. */
@Component
public class RoutePriorityPolicy {
    private static final AntPathMatcher MATCHER = new AntPathMatcher();
    private static final UrlPathHelper PATH_HELPER = UrlPathHelper.defaultInstance;
    private static final Set<HttpMethod> WRITE = Set.of(HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH,
            HttpMethod.DELETE);
    private static final List<Rule> RULES = List.of(
            // 돈과 재고의 확정 전이
            rule(RequestPriority.CRITICAL, Set.of(HttpMethod.POST), "/api/webhooks/paypal"),
            rule(RequestPriority.CRITICAL, Set.of(HttpMethod.POST), "/api/checkouts/*/payment"),
            rule(RequestPriority.CRITICAL, Set.of(HttpMethod.GET), "/api/checkouts/*/payment/return"),
            rule(RequestPriority.CRITICAL, Set.of(HttpMethod.POST), "/api/orders/*/payment"),
            rule(RequestPriority.CRITICAL, Set.of(HttpMethod.GET), "/api/orders/*/payment/return"),
            rule(RequestPriority.CRITICAL, Set.of(HttpMethod.POST),
                    "/api/campaigns/*/tickets/*/checkout"),
            rule(RequestPriority.CRITICAL, Set.of(HttpMethod.POST), "/api/internal/order-inventory/reservations"),
            rule(RequestPriority.CRITICAL, Set.of(HttpMethod.POST),
                    "/api/internal/settlement/payouts/*/approve"),

            // 거래 시작, 취소, 운영자 복구
            rule(RequestPriority.HIGH, Set.of(HttpMethod.POST), "/api/checkouts/*/reconcile"),
            rule(RequestPriority.HIGH, Set.of(HttpMethod.POST), "/api/checkouts/*/cancel"),
            rule(RequestPriority.HIGH, Set.of(HttpMethod.GET), "/api/checkouts/*/payment/cancel"),
            rule(RequestPriority.HIGH, Set.of(HttpMethod.GET), "/api/orders/*/payment/status"),
            rule(RequestPriority.HIGH, Set.of(HttpMethod.POST), "/api/orders/*/reconcile"),
            rule(RequestPriority.HIGH, Set.of(HttpMethod.POST), "/api/orders/*/cancel"),
            rule(RequestPriority.HIGH, Set.of(HttpMethod.GET), "/api/orders/*/payment/cancel"),
            rule(RequestPriority.HIGH, WRITE, "/api/buyers/*/cart/**"),
            rule(RequestPriority.HIGH, Set.of(HttpMethod.POST), "/api/auth/**"),
            rule(RequestPriority.HIGH, Set.of(HttpMethod.POST), "/api/sellers/**"),
            rule(RequestPriority.HIGH, Set.of(HttpMethod.PUT), "/api/sellers/**"),
            rule(RequestPriority.HIGH, Set.of(HttpMethod.PATCH), "/api/sellers/**"),
            rule(RequestPriority.HIGH, Set.of(HttpMethod.DELETE), "/api/sellers/**"),
            rule(RequestPriority.HIGH, Set.of(HttpMethod.POST), "/api/campaigns"),
            rule(RequestPriority.HIGH, Set.of(HttpMethod.POST), "/api/campaigns/*/open"),
            rule(RequestPriority.HIGH, Set.of(HttpMethod.POST), "/api/campaigns/*/tickets"),
            rule(RequestPriority.HIGH, Set.of(HttpMethod.POST), "/api/skus/*/*/queue-tickets"),
            rule(RequestPriority.HIGH, Set.of(HttpMethod.POST), "/api/internal/order-inventory/**"),
            rule(RequestPriority.HIGH, Set.of(HttpMethod.POST), "/api/internal/accounts/*/suspension"),
            rule(RequestPriority.HIGH, Set.of(HttpMethod.DELETE), "/api/internal/accounts/*/suspension"),
            rule(RequestPriority.HIGH, Set.of(HttpMethod.POST),
                    "/api/internal/settlement/paypal/balance-report/reconciliation"),
            rule(RequestPriority.HIGH, Set.of(HttpMethod.POST),
                    "/api/internal/payment/paypal/webhook-retries/*/requeue"),
            rule(RequestPriority.HIGH, Set.of(HttpMethod.POST), "/api/internal/settlement/payouts/*/**"),
            rule(RequestPriority.HIGH, Set.of(HttpMethod.POST), "/api/internal/payment/recovery/**"),

            // 비용 큰 읽기
            rule(RequestPriority.LOW, Set.of(HttpMethod.GET), "/api/products/**"),
            rule(RequestPriority.LOW, Set.of(HttpMethod.GET), "/api/products/search"),
            rule(RequestPriority.LOW, Set.of(HttpMethod.GET), "/api/assistant/tools"),
            rule(RequestPriority.LOW, null, "/api/buyers/*/assistant/**"),

            // 대량 운영 조회
            rule(RequestPriority.BACKGROUND, Set.of(HttpMethod.GET),
                    "/api/internal/settlement/paypal/balance-report/operator/**"),
            rule(RequestPriority.BACKGROUND, Set.of(HttpMethod.GET),
                    "/api/internal/payment/paypal/webhook-retries/**"),

            // 일반 조회
            rule(RequestPriority.NORMAL, Set.of(HttpMethod.GET), "/api/orders/**"),
            rule(RequestPriority.NORMAL, Set.of(HttpMethod.GET), "/api/sellers/**"),
            rule(RequestPriority.NORMAL, Set.of(HttpMethod.GET), "/api/campaigns/**"),
            rule(RequestPriority.NORMAL, Set.of(HttpMethod.GET), "/api/skus/**"),
            rule(RequestPriority.NORMAL, null, "/api/buyers/**"),
            rule(RequestPriority.NORMAL, null, "/api/orders/**"),
            rule(RequestPriority.NORMAL, null, "/api/checkouts/**"));

    public RequestPriority priorityOf(HttpServletRequest request) {
        String path = PATH_HELPER.getLookupPathForRequest(request);
        if (path == null || path.isBlank()) return RequestPriority.NORMAL;
        HttpMethod method;
        try {
            method = HttpMethod.valueOf(request.getMethod());
        } catch (IllegalArgumentException | NullPointerException exception) {
            return RequestPriority.NORMAL;
        }
        for (Rule rule : RULES) {
            if (rule.matches(method, path)) return rule.priority();
        }
        return RequestPriority.NORMAL;
    }

    private static Rule rule(RequestPriority priority, Set<HttpMethod> methods, String pattern) {
        return new Rule(priority, methods, pattern);
    }

    private record Rule(RequestPriority priority, Set<HttpMethod> methods, String pattern) {
        boolean matches(HttpMethod method, String path) {
            if (methods != null && !methods.contains(method)) return false;
            return MATCHER.match(pattern, path);
        }
    }
}
