package com.atlas.settlementprojection.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 이 서비스의 모든 요청에 서비스 토큰을 요구한다. 열어 두는 것은 actuator 경로뿐이다(application.yml 의 노출 목록과 같다).
 * 경로는 컨테이너가 디코딩·정규화한 servletPath + pathInfo 로 본다(inventory-location 의 같은 필터와 같은 이유).
 */
@Component
public class SettlementProjectionServiceTokenFilter extends OncePerRequestFilter {
    private static final String TOKEN_HEADER = "X-Atlas-Service-Token";
    private static final Set<String> PUBLIC_PATHS = Set.of(
            "/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness",
            "/actuator/info", "/actuator/prometheus");
    private final byte[] expectedToken;

    public SettlementProjectionServiceTokenFilter(
            @Value("${atlas.settlement-projection.service-token:}") String serviceToken) {
        if (serviceToken == null || serviceToken.length() < 32) {
            throw new IllegalStateException("SETTLEMENT_PROJECTION_SERVICE_TOKEN must contain at least 32 characters");
        }
        expectedToken = serviceToken.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        if (PUBLIC_PATHS.contains(applicationPath(request))) {
            filterChain.doFilter(request, response);
            return;
        }
        String suppliedToken = request.getHeader(TOKEN_HEADER);
        byte[] supplied = suppliedToken == null ? new byte[0] : suppliedToken.getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expectedToken, supplied)) {
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }
        filterChain.doFilter(request, response);
    }

    private static String applicationPath(HttpServletRequest request) {
        String pathInfo = request.getPathInfo();
        return pathInfo == null ? request.getServletPath() : request.getServletPath() + pathInfo;
    }
}
