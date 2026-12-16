package com.atlas.application.config;

import com.atlas.application.config.ConnectionPoolInventory.Pool;
import com.atlas.application.health.ConnectionPoolBudget;
import com.atlas.application.health.ConnectionPoolBudget.Decision;
import com.atlas.application.health.ConnectionPoolBudget.Group;
import com.atlas.application.health.ConnectionPoolBudget.Limits;
import com.atlas.application.health.ConnectionPoolBudget.Line;
import com.atlas.application.health.ConnectionPoolBudget.Phase;
import com.atlas.application.health.ConnectionPoolBudget.Pooler;
import com.atlas.application.health.ConnectionPoolBudget.Report;
import com.atlas.application.health.ConnectionPoolBudget.Route;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

/** DB, Flyway, SpringApplication을 기동하지 않는 독립 CLI. stdout은 단일 JSON 문서다. */
public final class ConnectionPoolPreflight {
    private static final int MAX_BYTES = 1_048_576;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .build();

    private ConnectionPoolPreflight() {
    }

    public record InputGroup(String id, String revision, Map<String, Long> roleOverrides, Boolean separateSearch) {
        Group inventory() {
            idToken(id);
            idToken(revision);
            List<Pool> pools = new ArrayList<>();
            new TreeMap<>(roleOverrides).forEach((role, max) -> {
                idToken(role);
                String ref = "reservation-status".equals(role)
                        || ("catalog-query".equals(role) && !Boolean.TRUE.equals(separateSearch)) ? "primary" : role;
                pools.add(new Pool(role, max == null ? 0 : max, ref));
            });
            return new Group(id, revision, pools);
        }
    }

    public record Input(Integer schemaVersion, List<InputGroup> groups, List<Phase> phases, List<Route> routes,
                        Map<String, Long> netLimits, List<Pooler> poolers) {
    }

    public record Output(String inputDigest, Decision decision, List<String> reasons, List<Line> rows,
                         Map<String, String> inventories) {
    }

    public static Output inspect(byte[] bytes, String expectedDigest, Map<String, String> observed, boolean enforce) {
        if (bytes.length > MAX_BYTES) throw new IllegalArgumentException("plan_too_large");
        Input input = JSON.readValue(bytes, Input.class);
        if (!Integer.valueOf(1).equals(input.schemaVersion())) throw new IllegalArgumentException("unsupported_version");
        List<Group> groups = input.groups().stream().map(InputGroup::inventory).toList();
        List<Pooler> poolers = input.poolers() == null ? List.of() : input.poolers();
        for (Route route : input.routes()) {
            idToken(route.id());
            route.groups().forEach(ConnectionPoolPreflight::idToken);
            route.roles().forEach(ConnectionPoolPreflight::idToken);
            if (route.target() != null) idToken(route.target());
            route.shared().forEach(ConnectionPoolPreflight::idToken);
        }
        for (Pooler pooler : poolers) {
            idToken(pooler.id());
            if (pooler.target() != null) idToken(pooler.target());
            pooler.shared().forEach(ConnectionPoolPreflight::idToken);
        }
        for (Phase phase : input.phases()) {
            idToken(phase.id());
            phase.live().keySet().forEach(ConnectionPoolPreflight::idToken);
        }
        input.netLimits().keySet().forEach(ConnectionPoolPreflight::idToken);

        Report report = ConnectionPoolBudget.evaluate(groups, input.phases(), input.routes(),
                new Limits(input.netLimits(), poolers));
        String digest = ConnectionPoolInventory.sha256(bytes);
        Set<String> reasons = new TreeSet<>(report.reasons());
        if ((enforce || expectedDigest != null) && !digest.equals(expectedDigest)) reasons.add("STALE_PLAN");
        if ((enforce || !observed.isEmpty()) && !report.inventories().equals(observed)) {
            reasons.add("INVENTORY_MISMATCH");
        }
        return new Output(digest, reasons.isEmpty() ? report.decision() : Decision.UNKNOWN,
                List.copyOf(reasons), report.rows(), new TreeMap<>(report.inventories()));
    }

    private static void idToken(String id) {
        if (id == null || !id.matches("[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}")) {
            throw new IllegalArgumentException("invalid_logical_id");
        }
    }

    public static void main(String[] args) {
        try {
            int code = run(args);
            if (code != 0) System.exit(code);
        } catch (Exception ignored) {
            // 예외 문자열에도 잘못 들어온 password, JDBC 경로 등이 포함될 수 있다.
            System.err.println("pool_budget: invalid arguments, input or output; no approval");
            System.exit(2);
        }
    }

    private static int run(String[] args) throws IOException {
        if (args.length == 2 && "--snapshot".equals(args[0])) {
            boolean location = switch (args[1]) {
                case "location" -> true;
                case "app" -> false;
                default -> throw new IllegalArgumentException();
            };
            String module = location ? "Atlas-inventory-location" : "Atlas-application";
            StandardEnvironment environment = new StandardEnvironment();
            var yaml = new FileSystemResource(module + "/src/main/resources/application.yml");
            for (var source : new YamlPropertySourceLoader().load("pool-budget", yaml)) {
                environment.getPropertySources().addLast(source);
            }
            var pools = location ? ConnectionPoolInventory.location(environment) : ConnectionPoolInventory.active(environment);
            print(Map.of("pools", pools, "inventoryDigest", ConnectionPoolInventory.digest(pools)));
            return 0;
        }
        Map<String, String> options = new HashMap<>();
        Map<String, String> observed = new TreeMap<>();
        for (int index = 0; index < args.length; index += 2) {
            String option = args[index];
            String value = args[index + 1];
            if ("--observed".equals(option)) {
                String[] parts = value.split("=", 2);
                idToken(parts[0]);
                if (!parts[1].matches("[0-9a-f]{64}") || observed.putIfAbsent(parts[0], parts[1]) != null) {
                    throw new IllegalArgumentException();
                }
            } else if (!Set.of("--plan", "--mode", "--expected").contains(option)
                    || options.putIfAbsent(option, value) != null) {
                throw new IllegalArgumentException();
            }
        }
        String mode = options.getOrDefault("--mode", "warn");
        if (!Set.of("warn", "enforce").contains(mode)) throw new IllegalArgumentException();
        byte[] bytes;
        try (var stream = Files.newInputStream(Path.of(Objects.requireNonNull(options.get("--plan"))))) {
            bytes = stream.readNBytes(MAX_BYTES + 1);
        }
        boolean enforce = "enforce".equals(mode);
        Output output = inspect(bytes, options.get("--expected"), observed, enforce);
        print(output);
        return enforce && output.decision() != Decision.WITHIN ? 3 : 0;
    }

    private static void print(Object value) throws IOException {
        System.out.println(JSON.writeValueAsString(value));
        if (System.out.checkError()) throw new IOException("report_not_written");
    }
}
