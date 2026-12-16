package com.atlas.application.health;

import com.atlas.application.config.ConnectionPoolInventory;
import com.atlas.application.config.ConnectionPoolInventory.Pool;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 배포자가 확정한 단계별 상한 계산. 풀 사용률이나 DNS에서 토폴로지를 추정하지 않는다.
 * 서로 다른 한도(예: 논리 DB와 호스트)는 각각 비교하되 합계를 재합산하지 않는다.
 */
public final class ConnectionPoolBudget {
    private static final Set<String> ROLES = Set.of("primary", "reservation-status", "catalog-query",
            "catalog-model", "settlement-projection", "location");

    private ConnectionPoolBudget() {
    }

    public enum Decision {
        WITHIN, OVER, UNKNOWN
    }

    public record Group(String id, String revision, List<Pool> pools) {
        public Group {
            pools = List.copyOf(pools);
        }
    }

    public record Phase(String id, Map<String, Long> live) {
        public Phase {
            live = live == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(live));
        }
    }

    // target은 직결 시 순허용량 키, 풀러 사용 시 풀러 id. shared는 함께 검사할 독립 한도들.
    public record Route(String id, List<String> groups, List<String> roles, String target,
                        Boolean pooled, List<String> shared) {
        public Route {
            pooled = Boolean.TRUE.equals(pooled);
            groups = List.copyOf(groups);
            roles = List.copyOf(roles);
            shared = shared == null ? List.of() : List.copyOf(shared);
        }
    }

    // 인스턴스마다 한 행. 클라이언트 제한은 독립적이며 서로의 남는 몫을 빌리지 않는다.
    public record Pooler(String id, String target, Long clientLimit, Long serverLimit, List<String> shared) {
        public Pooler {
            shared = shared == null ? List.of() : List.copyOf(shared);
        }
    }

    public record Limits(Map<String, Long> netLimits, List<Pooler> poolers) {
        public Limits {
            netLimits = netLimits == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(netLimits));
            poolers = List.copyOf(poolers);
        }
    }

    public record Line(String phase, String target, String kind, Long demand, Long limit, Long headroom,
                       Decision decision, List<String> reasons) {
        public Line {
            reasons = List.copyOf(reasons);
        }
    }

    public record Report(Decision decision, List<String> reasons, List<Line> rows, Map<String, String> inventories) {
        public Report {
            reasons = List.copyOf(reasons);
            rows = List.copyOf(rows);
            inventories = Map.copyOf(inventories);
        }
    }

    public static Report evaluate(List<Group> inventories, List<Phase> phases, List<Route> routes, Limits limits) {
        Set<String> reasons = new TreeSet<>();
        Map<String, String> fingerprints = new TreeMap<>();
        Map<String, Map<String, Pool>> unique = new LinkedHashMap<>();
        for (Group group : inventories) {
            if (unique.containsKey(group.id())) {
                reasons.add("DUPLICATE_GROUP");
                continue;
            }
            if (missing(group.id()) || missing(group.revision())) reasons.add("MISSING_IDENTITY");
            Map<String, Pool> pools = new LinkedHashMap<>();
            unique.put(group.id(), pools);
            for (Pool pool : group.pools()) {
                if (missing(pool.role()) || !ROLES.contains(pool.role()) || missing(pool.physicalPoolId()) || pool.max() <= 0
                        || pool.max() > Integer.MAX_VALUE || !validRouteRef(pool)) {
                    reasons.add("INVALID_ACTIVE_POOL");
                    continue;
                }
                Pool seen = pools.putIfAbsent(pool.physicalPoolId(), pool);
                if (seen != null && (seen.max() != pool.max() || !seen.routeRef().equals(pool.routeRef()))) {
                    reasons.add("CONFLICTING_POOL");
                }
            }
            boolean location = pools.values().stream().anyMatch(p -> "location".equals(p.role()));
            boolean primary = pools.values().stream().anyMatch(p -> "primary".equals(p.role()));
            if ((location && pools.size() != 1) || (!location && !primary)) reasons.add("INVALID_GROUP");
            fingerprints.put(group.id(), ConnectionPoolInventory.digest(List.copyOf(pools.values())));
        }
        if (unique.isEmpty()) reasons.add("NO_GROUPS");
        if (phases.isEmpty()) reasons.add("NO_PHASES");

        Map<String, Pooler> poolers = new TreeMap<>();
        for (Pooler pooler : limits.poolers()) {
            if (poolers.putIfAbsent(pooler.id(), pooler) != null) reasons.add("DUPLICATE_POOLER");
        }
        Map<Key, Route> paths = new HashMap<>();
        Set<String> routeIds = new HashSet<>();
        for (Route route : routes) {
            if (!routeIds.add(route.id())) reasons.add("DUPLICATE_ROUTE");
            if (route.pooled() && (missing(route.target()) || !poolers.containsKey(route.target()) || !route.shared().isEmpty())) {
                reasons.add("AMBIGUOUS_POOLER");
            }
            if (!route.pooled() && route.target() != null && poolers.containsKey(route.target())) {
                reasons.add("AMBIGUOUS_POOLER");
            }
            if (route.groups().isEmpty() || route.roles().isEmpty()) reasons.add("EMPTY_ROUTE");
            for (String group : route.groups()) {
                for (String role : route.roles()) {
                    if (!unique.containsKey(group) || !ROLES.contains(role)) reasons.add("UNKNOWN_ROUTE_KEY");
                    if (paths.putIfAbsent(new Key(group, role), route) != null) reasons.add("AMBIGUOUS_ROUTE");
                }
            }
        }

        Set<String> phaseIds = new HashSet<>();
        List<Line> rows = new ArrayList<>();
        for (Phase phase : phases) {
            if (!phaseIds.add(phase.id())) reasons.add("DUPLICATE_PHASE");
            if (!phase.live().keySet().equals(unique.keySet())) reasons.add("INCOMPLETE_LIVE_COUNTS");
            Totals clients = new Totals();
            Totals servers = new Totals();
            Map<String, Long> clientLimits = new HashMap<>();
            for (Pooler pooler : poolers.values()) {
                clientLimits.put(pooler.id(), pooler.clientLimit());
                clients.add(pooler.id(), 0, 1);
                // 한 풀러의 backend 상한은 앱이나 route 수와 무관하게 딱 한 번만 부과한다.
                if (pooler.serverLimit() == null || pooler.serverLimit() <= 0) {
                    reasons.add("UNKNOWN_SERVER_CAP");
                } else {
                    servers.charge(pooler.target(), pooler.shared(), pooler.serverLimit(), 1, reasons);
                }
            }
            unique.forEach((group, pools) -> {
                Long count = phase.live().get(group);
                if (count == null || count < 0) {
                    reasons.add("INVALID_LIVE_COUNT");
                    return;
                }
                for (Pool pool : pools.values()) {
                    Route route = paths.get(new Key(group, pool.role()));
                    Route source = paths.get(new Key(group, pool.routeRef()));
                    if (route == null || source == null || missing(route.target())) {
                        reasons.add("UNMAPPED_POOL");
                        continue;
                    }
                    if (!route.pooled().equals(source.pooled()) || !route.target().equals(source.target())
                            || !new HashSet<>(route.shared()).equals(new HashSet<>(source.shared()))) {
                        reasons.add("CONFLICTING_ROUTE");
                        continue;
                    }
                    if (route.pooled()) {
                        clients.add(route.target(), pool.max(), count);
                    } else {
                        servers.charge(route.target(), route.shared(), pool.max(), count, reasons);
                    }
                }
            });
            clients.emit(phase.id(), "CLIENT", clientLimits, rows, reasons);
            servers.emit(phase.id(), "SERVER", limits.netLimits(), rows, reasons);
        }
        // 잘못된 일부 입력 때문에 확인된 초과까지 지우지 않는다. 부분합 WITHIN은 전체 승인이 아니다.
        Decision outcome = reasons.isEmpty()
                ? (rows.stream().anyMatch(row -> row.decision() == Decision.OVER) ? Decision.OVER : Decision.WITHIN)
                : Decision.UNKNOWN;
        return new Report(outcome, List.copyOf(reasons), rows, fingerprints);
    }

    private static boolean validRouteRef(Pool pool) {
        return switch (pool.role()) {
            case "reservation-status" -> "primary".equals(pool.routeRef());
            case "catalog-query" -> "primary".equals(pool.routeRef()) || pool.role().equals(pool.routeRef());
            default -> pool.role().equals(pool.routeRef());
        };
    }

    private static boolean missing(String value) {
        return value == null || value.isBlank();
    }

    private record Key(String group, String role) {
    }

    private static final class Totals {
        private final Map<String, Long> amounts = new TreeMap<>();
        private final Set<String> overflow = new HashSet<>();

        void charge(String target, List<String> shared, long maximum, long live, Set<String> reasons) {
            if (missing(target)) {
                reasons.add("MISSING_TARGET");
                return;
            }
            Set<String> dimensions = new LinkedHashSet<>(shared);
            if (!dimensions.add(target) || dimensions.size() != shared.size() + 1) reasons.add("DUPLICATE_DIMENSION");
            for (String dimension : dimensions) add(dimension, maximum, live);
        }

        void add(String target, long maximum, long live) {
            amounts.putIfAbsent(target, 0L);
            try {
                amounts.merge(target, Math.multiplyExact(maximum, live), Math::addExact);
            } catch (ArithmeticException exception) {
                overflow.add(target);
            }
        }

        void emit(String phase, String kind, Map<String, Long> limits, List<Line> rows, Set<String> reasons) {
            amounts.forEach((target, total) -> {
                Long limit = limits.get(target);
                String cause = overflow.contains(target) ? "OVERFLOW"
                        : limit == null || limit < 0 ? "MISSING_LIMIT" : null;
                if (cause != null) {
                    reasons.add(cause);
                    rows.add(new Line(phase, target, kind, overflow.contains(target) ? null : total,
                            limit, null, Decision.UNKNOWN, List.of(cause)));
                } else {
                    rows.add(new Line(phase, target, kind, total, limit, limit - total,
                            total > limit ? Decision.OVER : Decision.WITHIN, List.of()));
                }
            });
        }
    }
}
