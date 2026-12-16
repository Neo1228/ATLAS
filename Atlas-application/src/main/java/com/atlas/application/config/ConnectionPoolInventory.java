package com.atlas.application.config;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 실제 풀 생성 조건과 동기화할 설정 계약. URL은 검색의 기본 경로 여부만 판별하고
 * 비밀값, URL, 호스트는 반환하거나 지문에 넣지 않는다. 라우터와 프록시는 별도 풀이 아니다.
 */
@Component
@ConditionalOnProperty(name = "atlas.datasource.report-pool-inventory", havingValue = "true")
public final class ConnectionPoolInventory {
    private static final Logger LOG = LoggerFactory.getLogger(ConnectionPoolInventory.class);
    private static final String ORDER = "atlas.order-inventory-reservation";
    private static final String QUERY = "atlas.catalog.search-read-pool";
    private static final String MODEL = "atlas.catalog.search-read-model";
    private static final String PROJECTION = "atlas.settlement.projection";

    private final Environment environment;

    public ConnectionPoolInventory(Environment environment) {
        this.environment = environment;
    }

    public record Pool(String role, String physicalPoolId, long max, String routeRef) {
        public Pool(String role, long max, String routeRef) {
            this(role, role, max, routeRef);
        }
    }

    public static int primaryMaximum(Environment env) {
        return maximum(env, "spring.datasource.hikari.maximum-pool-size", 10);
    }

    public static List<Pool> active(Environment env) {
        List<Pool> pools = new ArrayList<>();
        pools.add(new Pool("primary", primaryMaximum(env), "primary"));
        if (enabled(env, ORDER)) {
            pools.add(new Pool("reservation-status", maximum(env, ORDER + ".status-read.max-pool-size", 5), "primary"));
        }
        if (env.getProperty(QUERY + ".enabled", Boolean.class, false)) {
            String route = env.getProperty(QUERY + ".url", "").isBlank() ? "primary" : "catalog-query";
            pools.add(new Pool("catalog-query", maximum(env, QUERY + ".hikari.maximum-pool-size", 10), route));
        }
        if (enabled(env, MODEL)) {
            switch (env.getProperty(MODEL + ".store", "postgres")) {
                case "postgres" -> pools.add(new Pool("catalog-model",
                        maximum(env, MODEL + ".datasource.hikari.maximum-pool-size", 10), "catalog-model"));
                case "opensearch" -> { /* PostgreSQL 풀은 없다. */ }
                default -> throw new IllegalArgumentException("unsupported catalog store");
            }
        }
        if (enabled(env, PROJECTION)) {
            pools.add(new Pool("settlement-projection",
                    maximum(env, PROJECTION + ".datasource.hikari.maximum-pool-size", 10), "settlement-projection"));
        }
        return List.copyOf(pools);
    }

    public static List<Pool> location(Environment env) {
        return List.of(new Pool("location", primaryMaximum(env), "location"));
    }

    // @ConditionalOnProperty(havingValue = "true")와 Boolean 변환(검색 풀)을 구분한다.
    private static boolean enabled(Environment env, String prefix) {
        return "true".equalsIgnoreCase(env.getProperty(prefix + ".enabled"));
    }

    private static int maximum(Environment env, String property, int fallback) {
        return Binder.get(env).bind(property, Integer.class).orElse(fallback);
    }

    public static String digest(List<Pool> pools) {
        var rows = pools.stream().map(p -> p.role() + "/" + p.physicalPoolId() + "/" + p.max() + "/" + p.routeRef())
                .sorted(Comparator.naturalOrder()).toList();
        return sha256(String.join("\n", rows).getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is required", exception);
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void report() {
        try {
            List<Pool> pools = active(environment);
            LOG.info("pool_inventory digest={} roles={}", digest(pools), pools);
        } catch (RuntimeException invalid) {
            // 경고 전용: 실효값 확인 불가로 인벤토리를 숨기되 기존 정상 앱의 readiness는 바꾸지 않는다.
            LOG.warn("pool_inventory decision=UNKNOWN reason=invalid_configuration");
        }
    }
}
