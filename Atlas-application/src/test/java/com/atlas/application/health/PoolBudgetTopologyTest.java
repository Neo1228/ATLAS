package com.atlas.application.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.application.config.ConnectionPoolInventory;
import com.atlas.application.config.ConnectionPoolInventory.Pool;
import com.atlas.application.config.ConnectionPoolPreflight;
import com.atlas.application.health.ConnectionPoolBudget.Decision;
import com.atlas.application.health.ConnectionPoolBudget.Group;
import com.atlas.application.health.ConnectionPoolBudget.Limits;
import com.atlas.application.health.ConnectionPoolBudget.Line;
import com.atlas.application.health.ConnectionPoolBudget.Phase;
import com.atlas.application.health.ConnectionPoolBudget.Pooler;
import com.atlas.application.health.ConnectionPoolBudget.Route;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.health.contributor.Status;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

class PoolBudgetTopologyTest {
    private static final String ORDER = "atlas.order-inventory-reservation.enabled";
    private static final String QUERY = "atlas.catalog.search-read-pool.enabled";
    private static final String MODEL = "atlas.catalog.search-read-model.enabled";
    private static final String SETTLEMENT = "atlas.settlement.projection.enabled";

    @Test
    void perReplicaHealthCountsSharedPoolsOnceAndLeavesSeparateSearchToPreflight() throws Exception {
        assertThat(sum(app(Map.of()))).isEqualTo(10);
        assertThat(sum(app(Map.of(ORDER, true)))).isEqualTo(15);
        assertThat(sum(app(Map.of(QUERY, true)))).isEqualTo(15);
        var both = app(Map.of(ORDER, true, QUERY, true));
        var over = new ConnectionPoolBudgetHealthIndicator(both, 10).health();
        assertThat(over.getStatus()).isEqualTo(Status.OUT_OF_SERVICE);
        assertThat(over.getDetails()).containsEntry("poolSize", 20)
                .containsEntry("sharedPools", Map.of("reservation-status-read", 5, "search-read", 5));
        assertThat(new ConnectionPoolBudgetHealthIndicator(both, 20).health().getStatus()).isEqualTo(Status.UP);
        assertThat(sum(both)).isEqualTo(20);
        assertThat(ConnectionPoolInventory.active(both)).extracting(Pool::routeRef).containsOnly("primary");

        var split = app(Map.of(QUERY, true, "atlas.catalog.search-read-pool.url", "opaque"));
        var primaryOnly = new ConnectionPoolBudgetHealthIndicator(split, 10).health();
        assertThat(primaryOnly.getStatus()).isEqualTo(Status.UP);
        assertThat(primaryOnly.getDetails()).containsEntry("poolSize", 10).doesNotContainKey("sharedPools");
        assertThat(ConnectionPoolInventory.active(split))
                .containsExactly(new Pool("primary", 10, "primary"), new Pool("catalog-query", 5, "catalog-query"));
    }

    @Test
    void startupInventoryReportingDefaultsOffAndHasExplicitEnvMapping() throws Exception {
        assertThat(app(Map.of()).getProperty("atlas.datasource.report-pool-inventory", Boolean.class)).isFalse();
        assertThat(app(Map.of("ATLAS_REPORT_POOL_INVENTORY", "true"))
                .getProperty("atlas.datasource.report-pool-inventory", Boolean.class)).isTrue();
    }

    @Test
    void auxiliaryJvmsRetainPrimaryAndOwnIndependentDbs() throws Exception {
        assertThat(sum(app(Map.of(MODEL, true, SETTLEMENT, true)))).isEqualTo(30);
        assertThat(sum(app(Map.of(MODEL, true, SETTLEMENT, true,
                "atlas.catalog.search-read-model.store", "opensearch")))).isEqualTo(20);
        var location = yaml("../Atlas-inventory-location/src/main/resources/application.yml", Map.of());
        assertThat(ConnectionPoolInventory.location(location)).containsExactly(new Pool("location", 10, "location"));
    }

    @Test
    void casesDistinguishScopeAndKeepKnownOveragesWhenAnotherLimitIsUnknown() throws Exception {
        var same = inspect("same");
        assertThat(same.decision()).isEqualTo(Decision.OVER);
        assertThat(same.rows()).extracting(Line::demand).containsExactly(40L, 60L, 40L);
        assertThat(same.rows().get(1).headroom()).isEqualTo(-1);
        var split = inspect("split");
        assertThat(split.decision()).isEqualTo(Decision.WITHIN);
        assertThat(split.rows()).filteredOn(line -> line.phase().equals("overlap"))
                .extracting(Line::demand).containsExactly(45L, 15L);
        var pooled = inspect("pooled");
        assertThat(pooled.decision()).isEqualTo(Decision.WITHIN);
        assertThat(pooled.rows()).filteredOn(line -> line.kind().equals("SERVER"))
                .extracting(Line::demand).containsOnly(32L);
        var unknown = inspect("unknown");
        assertThat(unknown.decision()).isEqualTo(Decision.UNKNOWN);
        assertThat(unknown.rows()).extracting(Line::decision).contains(Decision.OVER, Decision.UNKNOWN);
    }

    @Test
    void sharedServerIsCheckedIndependentlyFromLogicalDbLimits() {
        var old = new Group("old", "A", List.of(new Pool("primary", 15, "primary")));
        var next = new Group("new", "B", List.of(new Pool("primary", 15, "primary"),
                new Pool("catalog-query", 5, "catalog-query")));
        var phases = List.of(new Phase("surge", Map.of("old", 2L, "new", 1L)),
                new Phase("after", Map.of("old", 1L, "new", 1L)));
        var routes = List.of(new Route("app", List.of("old", "new"), List.of("primary"), "a", false, List.of("host")),
                new Route("read", List.of("new"), List.of("catalog-query"), "b", false, List.of("host")));
        var limit = new Limits(Map.of("a", 45L, "b", 5L, "host", 49L), List.of());
        var report = ConnectionPoolBudget.evaluate(List.of(old, next), phases, routes, limit);
        assertThat(report.rows()).filteredOn(line -> line.target().equals("host"))
                .extracting(Line::demand).containsExactly(50L, 35L);
        assertThat(report.rows()).filteredOn(line -> line.decision() == Decision.OVER)
                .extracting(Line::target).containsExactly("host");
    }

    @Test
    void isolatedClientAndBackendCapsAreNotMultipliedByTheAppCount() {
        var groups = List.of(new Group("pg", "A", List.of(new Pool("primary", 20, "primary"))),
                new Group("job", "B", List.of(new Pool("primary", 9, "primary"))));
        var phases = List.of(new Phase("peak", Map.of("pg", 3L, "job", 1L)));
        var routes = List.of(new Route("r", List.of("pg"), List.of("primary"), "txn", true, List.of()),
                new Route("d", List.of("job"), List.of("primary"), "db", false, List.of()));
        var limits = new Limits(Map.of("db", 32L), List.of(new Pooler("txn", "db", 59L, 24L, List.of())));
        var report = ConnectionPoolBudget.evaluate(groups, phases, routes, limits);
        assertThat(report.rows()).extracting(Line::demand).containsExactly(60L, 33L);
        assertThat(report.rows()).extracting(Line::decision).containsOnly(Decision.OVER);
    }

    @Test
    void aliasIsCountedOnceButConflictsMissingInputsAndOverflowAreNotApprovals() {
        var primary = new Pool("primary", 10, "primary");
        var alias = new Group("a", "A", List.of(primary, primary));
        var conflict = new Group("a", "A", List.of(primary, new Pool("primary", 20, "primary")));
        var route = new Route("r", List.of("a"), List.of("primary"), "db", false, List.of());
        var limits = new Limits(Map.of("db", 60L), List.of());
        var phase = new Phase("ok", Map.of("a", 6L));
        var report = ConnectionPoolBudget.evaluate(List.of(alias), List.of(phase), List.of(route), limits);
        assertThat(report.decision()).isEqualTo(Decision.WITHIN);
        assertThat(report.rows().getFirst().demand()).isEqualTo(60L);
        for (Group bad : List.of(conflict, new Group("a", "A", List.of(new Pool("primary", 0, "primary"))),
                new Group("a", "A", List.of(new Pool("unlisted", 1, "primary"))))) {
            assertThat(ConnectionPoolBudget.evaluate(List.of(bad), List.of(phase), List.of(route), limits).decision())
                    .isEqualTo(Decision.UNKNOWN);
        }
        for (Phase bad : List.of(new Phase("missing", Map.of()), new Phase("big", Map.of("a", Long.MAX_VALUE)))) {
            assertThat(ConnectionPoolBudget.evaluate(List.of(alias), List.of(bad), List.of(route), limits).decision())
                    .isEqualTo(Decision.UNKNOWN);
        }
        assertThat(ConnectionPoolBudget.evaluate(List.of(alias, alias), List.of(phase), List.of(route), limits).decision())
                .isEqualTo(Decision.UNKNOWN);
        assertThat(ConnectionPoolBudget.evaluate(List.of(alias), List.of(phase), List.of(), limits).decision())
                .isEqualTo(Decision.UNKNOWN);
    }

    @Test
    void approvalBindsExactPlanAndEffectiveGroupSettingsAndRejectsSecretOrMalformedInput() throws Exception {
        byte[] plan = fixture("split");
        var current = inspect("split");
        assertThat(ConnectionPoolPreflight.inspect(plan, current.inputDigest(), current.inventories(), true))
                .isEqualTo(current);
        assertThat(ConnectionPoolPreflight.inspect(plan, "old", current.inventories(), true).decision())
                .isEqualTo(Decision.UNKNOWN);
        assertThat(ConnectionPoolPreflight.inspect(plan, current.inputDigest(), Map.of(), true).decision())
                .isEqualTo(Decision.UNKNOWN);
        String raw = new String(plan, StandardCharsets.UTF_8);
        for (String bad : List.of(raw.replace("\"app\"", "\"jdbc:invalid\""),
                raw.replace("\"schemaVersion\": 1", "\"schemaVersion\": 1, \"secret\": 1"),
                raw.replace("\"schemaVersion\": 1", "\"schemaVersion\": 1, \"schemaVersion\": 1"),
                raw.replace("\"primary\": 10", "\"primary\": 1.5"), raw + "{}")) {
            assertThatThrownBy(() -> ConnectionPoolPreflight.inspect(
                    bad.getBytes(StandardCharsets.UTF_8), null, Map.of(), false)).isInstanceOf(RuntimeException.class);
        }
    }

    @Test
    void separateReadOutageIsNotPermissionToChargeThePrimaryWithoutReplanning() throws Exception {
        String split = new String(fixture("split"), StandardCharsets.UTF_8);
        String noReplica = split.replace("\"separateSearch\": true", "\"separateSearch\": false");
        var wrongRoute = ConnectionPoolPreflight.inspect(noReplica.getBytes(StandardCharsets.UTF_8), null, Map.of(), false);
        assertThat(wrongRoute.decision()).isEqualTo(Decision.UNKNOWN);
        assertThat(wrongRoute.reasons()).contains("CONFLICTING_ROUTE");

        String merged = noReplica.replace("\"target\": \"read\"", "\"target\": \"app\"");
        var fallback = ConnectionPoolPreflight.inspect(merged.getBytes(StandardCharsets.UTF_8), null, Map.of(), false);
        assertThat(fallback.decision()).isEqualTo(Decision.OVER);
        assertThat(fallback.rows()).extracting(Line::demand).containsExactly(40L, 60L, 40L);
        var previous = inspect("split");
        var stale = ConnectionPoolPreflight.inspect(merged.getBytes(StandardCharsets.UTF_8),
                previous.inputDigest(), previous.inventories(), true);
        assertThat(stale.decision()).isEqualTo(Decision.UNKNOWN);
        assertThat(stale.reasons()).contains("STALE_PLAN", "INVENTORY_MISMATCH");
        assertThat(stale.rows()).extracting(Line::decision).contains(Decision.OVER);
    }

    @Test
    void drainingAndRollbackKeepBothRevisionsUntilTheLastSessionIsGone() {
        var primary = new Pool("primary", 10, "primary");
        var old = new Group("old", "A", List.of(primary));
        var next = new Group("new", "B", List.of(primary, new Pool("reservation-status", 5, "primary")));
        var groups = List.of(old, next);
        var plan = List.of(new Phase("starting", Map.of("old", 2L, "new", 1L)),
                new Phase("retryBeforeDrained", Map.of("old", 2L, "new", 2L)),
                new Phase("rollbackDrain", Map.of("old", 2L, "new", 1L)),
                new Phase("rolledBack", Map.of("old", 2L, "new", 0L)));
        var routes = List.of(new Route("primary", List.of("old", "new"), List.of("primary"), "db", false, List.of()),
                new Route("status", List.of("new"), List.of("reservation-status"), "db", false, List.of()));
        var limits = new Limits(Map.of("db", 35L), List.of());
        var result = ConnectionPoolBudget.evaluate(groups, plan, routes, limits);
        assertThat(result.rows()).extracting(Line::demand).containsExactly(35L, 50L, 35L, 20L);
        assertThat(result.rows()).filteredOn(r -> r.decision() == Decision.OVER)
                .extracting(Line::phase).containsExactly("retryBeforeDrained");
        assertThat(ConnectionPoolBudget.evaluate(groups, plan, routes, limits)).isEqualTo(result);
    }

    @Test
    void multiplePoolersEachOwnTheirCapAndOnePhysicalHostBudget() {
        var primary = new Pool("primary", 10, "primary");
        var groups = List.of(new Group("red", "A", List.of(primary)), new Group("blue", "B", List.of(primary)));
        var routes = List.of(new Route("a", List.of("red"), List.of("primary"), "left", true, List.of()),
                new Route("b", List.of("blue"), List.of("primary"), "right", true, List.of()));
        var limits = new Limits(Map.of("db", 16L, "host", 15L), List.of(
                new Pooler("left", "db", 15L, 8L, List.of("host")),
                new Pooler("right", "db", 15L, 8L, List.of("host"))));
        var report = ConnectionPoolBudget.evaluate(groups, List.of(new Phase("peak", Map.of("red", 2L, "blue", 1L))),
                routes, limits);
        assertThat(report.rows()).filteredOn(r -> r.decision() == Decision.OVER)
                .extracting(Line::target).containsExactly("left", "host");
        assertThat(report.rows()).extracting(Line::demand).containsExactly(20L, 10L, 16L, 16L);
    }

    private static long sum(StandardEnvironment env) {
        return ConnectionPoolInventory.active(env).stream().mapToLong(Pool::max).sum();
    }

    private static StandardEnvironment app(Map<String, Object> overrides) throws Exception {
        return yaml("src/main/resources/application.yml", overrides);
    }

    private static StandardEnvironment yaml(String path, Map<String, Object> overrides) throws Exception {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addFirst(new MapPropertySource("fixture", overrides));
        for (var source : new YamlPropertySourceLoader().load("main", new FileSystemResource(path))) {
            env.getPropertySources().addLast(source);
        }
        return env;
    }

    private static byte[] fixture(String name) throws Exception {
        return Files.readAllBytes(Path.of("../load-tests/pool-budget/cases", name + ".json"));
    }

    private static ConnectionPoolPreflight.Output inspect(String name) throws Exception {
        return ConnectionPoolPreflight.inspect(fixture(name), null, Map.of(), false);
    }
}
