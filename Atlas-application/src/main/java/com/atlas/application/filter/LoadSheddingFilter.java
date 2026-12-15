package com.atlas.application.filter;

import com.atlas.application.config.LoadSheddingConfiguration.LoadSheddingProperties;
import tools.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.LockSupport;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 과부하에서 낮은 priority 요청을 즉시 503으로 거절한다.
 *
 * <p>우선순위가 높은 요청도 자기 상한을 넘으면 거절한다. 어느 경우에도 대기열에 넣지 않는다.
 * dry-run에서는 판정과 metric만 남기고 요청을 통과시킨다.
 */
public class LoadSheddingFilter extends OncePerRequestFilter {
    private static final int RETRY_AFTER_MIN_SECONDS = 1;
    private static final int RETRY_AFTER_MAX_SECONDS = 3;
    private final LoadSheddingProperties properties;
    private final RoutePriorityPolicy policy;
    private final AdaptiveConcurrencyLimiter limiter;
    private final LoadSheddingMetrics metrics;
    private final Optional<GlobalConcurrencyGate> globalGate;
    private final ObjectMapper objectMapper;

    public LoadSheddingFilter(LoadSheddingProperties properties, RoutePriorityPolicy policy,
            AdaptiveConcurrencyLimiter limiter, LoadSheddingMetrics metrics,
            Optional<GlobalConcurrencyGate> globalGate, ObjectMapper objectMapper) {
        this.properties = Objects.requireNonNull(properties);
        this.policy = Objects.requireNonNull(policy);
        this.limiter = Objects.requireNonNull(limiter);
        this.metrics = Objects.requireNonNull(metrics);
        this.globalGate = Objects.requireNonNull(globalGate);
        this.objectMapper = Objects.requireNonNull(objectMapper);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path == null || path.startsWith("/actuator") || path.equals("/error")
                || path.equals("/favicon.ico");
    }

    @Override
    protected boolean shouldNotFilterErrorDispatch() {
        return true;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        RequestPriority priority = policy.priorityOf(request);
        long started = System.nanoTime();
        boolean acquired = acquire(priority);
        if (!acquired) {
            metrics.recordShed(priority, properties.dryRun());
            if (!properties.dryRun()) {
                reject(request, response, priority);
                return;
            }
        }
        GlobalConcurrencyGate.Permit permit = GlobalConcurrencyGate.Permit.notApplicable();
        if (acquired && globalGate.isPresent()
                && (priority == RequestPriority.CRITICAL || priority == RequestPriority.HIGH)) {
            permit = globalGate.get().tryAcquire(priority);
            if (permit.status() == GlobalConcurrencyGate.Status.REJECTED
                    || permit.status() == GlobalConcurrencyGate.Status.UNAVAILABLE) {
                limiter.release(priority, System.nanoTime() - started);
                acquired = false;
                metrics.recordShed(priority, properties.dryRun());
                if (!properties.dryRun()) {
                    reject(request, response, priority);
                    return;
                }
            }
        }
        final String globalToken = permit.token();
        final GlobalConcurrencyGate gate = globalGate.orElse(null);
        try {
            chain.doFilter(request, response);
        } finally {
            if (acquired) {
                limiter.release(priority, System.nanoTime() - started);
                metrics.recordAdmitted(priority, Duration.ofNanos(System.nanoTime() - started));
            }
            if (globalToken != null && gate != null) gate.release(priority, globalToken);
        }
    }

    private boolean acquire(RequestPriority priority) {
        if (limiter.tryAcquire(priority)) return true;
        if (priority != RequestPriority.CRITICAL || properties.criticalWait().isZero()) return false;
        long deadline = System.nanoTime() + properties.criticalWait().toNanos();
        do {
            LockSupport.parkNanos(1_000_000L);
            if (limiter.tryAcquire(priority)) return true;
        } while (System.nanoTime() < deadline);
        return false;
    }

    private void reject(HttpServletRequest request, HttpServletResponse response, RequestPriority priority)
            throws IOException {
        response.setStatus(HttpStatus.SERVICE_UNAVAILABLE.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(ThreadLocalRandom.current()
                .nextInt(RETRY_AFTER_MIN_SECONDS, RETRY_AFTER_MAX_SECONDS + 1)));
        if (properties.compactResponse()) {
            response.getWriter().write(compactBody(request, priority));
            return;
        }
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
                "Server is shedding lower-priority load");
        problem.setTitle("Service Unavailable");
        problem.setProperty("code", "LOAD_SHED");
        problem.setProperty("priority", priority.name());
        problem.setInstance(URI.create(request.getRequestURI()));
        objectMapper.writeValue(response.getOutputStream(), problem);
    }

    private static String compactBody(HttpServletRequest request, RequestPriority priority) {
        String instance = request.getRequestURI().replace("\\", "\\\\").replace("\"", "\\\"");
        return "{\"type\":\"about:blank\",\"title\":\"Service Unavailable\",\"status\":503,"
                + "\"detail\":\"Server is shedding lower-priority load\",\"instance\":\"" + instance + "\","
                + "\"code\":\"LOAD_SHED\",\"priority\":\"" + priority.name() + "\"}";
    }
}
