package com.atlas.application.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 내부 주문-재고 예약 경로의 동시 요청 수를 DB pool 앞에서 제한한다.
 *
 * <p>virtual threads를 켜면 Tomcat platform thread 수가 더 이상 동시성 상한이 아니다. 제한 없이
 * 2,000/s를 받으면 모든 요청이 Hikari connection을 기다리며 pool과 breaker를 포화시킨다. 이 필터는
 * 예약 경로에만 permits를 적용하고, 대기 시간을 넘긴 요청은 429로 빠르게 돌려보낸다.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class InternalReservationBulkheadFilter extends OncePerRequestFilter {
    private static final String PATH_PREFIX = "/api/internal/order-inventory/";
    private final Semaphore permits;
    private final long waitMillis;

    public InternalReservationBulkheadFilter(
            @Value("${atlas.order-inventory-reservation.bulkhead.max-concurrent:0}") int maxConcurrent,
            @Value("${atlas.order-inventory-reservation.bulkhead.wait:PT0.5S}") Duration wait) {
        this.permits = maxConcurrent > 0 ? new Semaphore(maxConcurrent) : null;
        this.waitMillis = Math.max(0, wait.toMillis());
    }

    private static String applicationPath(HttpServletRequest request) {
        String pathInfo = request.getPathInfo();
        return pathInfo == null ? request.getServletPath() : request.getServletPath() + pathInfo;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (permits == null || !applicationPath(request).startsWith(PATH_PREFIX)) {
            chain.doFilter(request, response);
            return;
        }
        boolean acquired = false;
        try {
            acquired = permits.tryAcquire(waitMillis, TimeUnit.MILLISECONDS);
            if (!acquired) {
                response.setStatus(429);
                response.setHeader("Retry-After", "1");
                response.setContentType("application/json");
                response.getWriter().write("{\"code\":\"TOO_MANY_REQUESTS\",\"message\":\"Reservation concurrency limit exceeded\"}");
                return;
            }
            chain.doFilter(request, response);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        } finally {
            if (acquired) permits.release();
        }
    }
}
