package com.atlas;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * 모듈별 table 소유권을 검사한다. Java package 경계만으로는 shared DB의 table 접근을 막을 수 없으므로,
 * migration이 만든 table과 Java SQL literal을 대조한다.
 *
 * <p>scope는 datasource다. inventory-location, 상품 검색 read model(catalog), 정산 조회 투영(settlement)은 별도 PostgreSQL을 쓰므로
 * 같은 이름의 table이 app scope와 각자의 scope(location, search, projection)에 존재할 수 있다. 앞의 하나는 모듈 전체가 별도
 * 서비스이고, 뒤의 둘은 도메인 모듈 안의 read model이라 migration 위치와 저장소 파일 이름으로 scope를 가른다.
 * application은 조립 계층이지만 domain 소유 table read는 ADR-0141에 기록한 예외만 허용하고,
 * platform·legacy table만 공유한다.
 */
class ModularDataOwnershipTest {

    private static final Pattern CREATE_TABLE = Pattern.compile(
            "CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?([a-z_][a-z0-9_]*)", Pattern.CASE_INSENSITIVE);
    private static final Pattern SQL_TEXT = Pattern.compile("(?s)\"\"\"(.*?)\"\"\"|\"((?:[^\"\\\\]|\\\\.)*)\"");
    private static final Pattern TABLE_REF = Pattern.compile(
            "(?i)\\b(INSERT\\s+INTO|FROM|JOIN|UPDATE|DELETE\\s+FROM|TRUNCATE(?:\\s+TABLE)?)\\s+"
                    + "([a-z_][a-z0-9_]*)");
    private static final Pattern SQL_STATEMENT = Pattern.compile(
            "(?i)\\b(SELECT|INSERT|UPDATE|DELETE|TRUNCATE)\\b");
    /** 도메인 모듈 안에서 별도 DB를 쓰는 read model의 migration 위치(db/ 아래 폴더)와 그 scope. */
    private static final Map<String, String> READ_MODEL_MIGRATIONS = Map.of(
            "catalog-search", "search", "settlement-projection", "projection");
    /** 별도 DB의 SQL만 담은 저장소 파일과 그 scope. 같은 모듈의 나머지 파일은 app scope다. */
    private static final Map<String, String> READ_MODEL_SOURCES = Map.of(
            "PostgresProductSearchRepository.java", "search", "SettlementProjectionRepository.java", "projection");
    /** application이 조립·유지보수 책임으로 직접 쓰는 domain table. 새 항목은 ADR-0141에 이유를 먼저 적는다. */
    private static final Map<String, String> APPLICATION_WRITE_EXCEPTIONS = Map.of(
            "admission_ticket", "ADR-0088/ADR-0141 tombstone purge");
    /** application이 직접 읽는 domain table 예외. 빈 문자열은 허용하지 않는다. */
    private static final Map<String, String> APPLICATION_READ_EXCEPTIONS = Map.of(
            "admission_ticket", "ADR-0141 tombstone purge: 만료 ticket 후보 선택",
            "purchase_order", "ADR-0141 tombstone purge: 주문 참조 확인");

    @Test
    void everyCreatedTableHasOneOwnerAndEachRuleMatchesATable() throws IOException {
        Path root = repositoryRoot();
        List<OwnerRule> rules = loadRules(root);
        Set<TableKey> tables = migrationTables(root);
        List<String> failures = new ArrayList<>();

        for (TableKey table : tables) {
            List<String> owners = ownerCandidates(table, rules);
            if (owners.size() != 1) {
                failures.add(table.scope() + ":" + table.name() + " owners=" + owners);
            }
        }
        for (OwnerRule rule : rules) {
            boolean matches = tables.stream().anyMatch(table -> matches(rule, table));
            if (!matches) failures.add("stale rule " + rule.scope() + ":" + rule.owner() + ":" + rule.token());
        }

        assertThat(failures).as("table ownership manifest").isEmpty();
    }

    @Test
    void domainModulesDoNotWriteOrReadAnotherModulesTables() throws IOException {
        Path root = repositoryRoot();
        List<OwnerRule> rules = loadRules(root);
        Set<TableKey> tables = migrationTables(root);
        List<String> failures = new ArrayList<>();

        for (String module : List.of("account", "ad", "admission", "catalog", "inventory", "inventory-location",
                "order", "payment", "settlement", "ai")) {
            for (Path source : javaSources(root, module)) {
                String scope = READ_MODEL_SOURCES.getOrDefault(source.getFileName().toString(), scopeOf(module));
                for (String sql : sqlLiterals(Files.readString(source))) {
                    if (!SQL_STATEMENT.matcher(sql).find()) continue;
                    for (TableReference reference : references(sql)) {
                        TableKey key = new TableKey(scope, reference.table());
                        if (!tables.contains(key)) continue;
                        List<String> owners = ownerCandidates(key, rules);
                        if (owners.size() != 1) {
                            failures.add(source.getFileName() + " " + module + " -> " + reference.table()
                                    + " owners=" + owners);
                            continue;
                        }
                        String owner = owners.getFirst();
                        if (owner.equals(module) || owner.equals("platform") || owner.equals("legacy")) continue;
                        failures.add(source.getFileName() + " " + module + " -> " + reference.table()
                                + " owner=" + owner + " write=" + reference.write());
                    }
                }
            }
        }

        assertThat(failures).as("cross-module table access").isEmpty();
    }

    @Test
    void applicationWritesOnlyDeclaredDomainMaintenanceTables() throws IOException {
        Path root = repositoryRoot();
        List<OwnerRule> rules = loadRules(root);
        Set<TableKey> tables = migrationTables(root);
        List<String> failures = new ArrayList<>();

        for (Path source : javaSources(root, "application")) {
            for (String sql : sqlLiterals(Files.readString(source))) {
                if (!SQL_STATEMENT.matcher(sql).find()) continue;
                for (TableReference reference : references(sql)) {
                    if (!reference.write()) continue;
                    TableKey key = new TableKey("app", reference.table());
                    if (!tables.contains(key)) continue;
                    List<String> owners = ownerCandidates(key, rules);
                    if (owners.size() != 1) {
                        failures.add(source.getFileName() + " application -> " + reference.table()
                                + " owners=" + owners);
                        continue;
                    }
                    String owner = owners.getFirst();
                    if (owner.equals("platform") || owner.equals("legacy")
                            || APPLICATION_WRITE_EXCEPTIONS.containsKey(reference.table())) {
                        continue;
                    }
                    failures.add(source.getFileName() + " application write -> " + reference.table()
                            + " owner=" + owner);
                }
            }
        }

        assertThat(failures).as("application domain-table writes").isEmpty();
    }

    @Test
    void applicationReadsOnlyDeclaredDomainTables() throws IOException {
        Path root = repositoryRoot();
        List<OwnerRule> rules = loadRules(root);
        Set<TableKey> tables = migrationTables(root);
        List<String> failures = new ArrayList<>();
        Set<String> referencedExceptions = new HashSet<>();

        for (Path source : javaSources(root, "application")) {
            for (String sql : sqlLiterals(Files.readString(source))) {
                if (!SQL_STATEMENT.matcher(sql).find()) continue;
                for (TableReference reference : references(sql)) {
                    if (reference.write()) continue;
                    TableKey key = new TableKey("app", reference.table());
                    if (!tables.contains(key)) continue;
                    List<String> owners = ownerCandidates(key, rules);
                    if (owners.size() != 1) {
                        failures.add(source.getFileName() + " application -> " + reference.table()
                                + " owners=" + owners);
                        continue;
                    }
                    String owner = owners.getFirst();
                    if (owner.equals("platform") || owner.equals("legacy")) continue;
                    String reason = APPLICATION_READ_EXCEPTIONS.get(reference.table());
                    if (reason != null && !reason.isBlank()) {
                        referencedExceptions.add(reference.table());
                        continue;
                    }
                    failures.add(source.getFileName() + " application read -> " + reference.table()
                            + " owner=" + owner);
                }
            }
        }
        for (String table : APPLICATION_READ_EXCEPTIONS.keySet()) {
            if (!referencedExceptions.contains(table)) {
                failures.add("stale application read exception " + table);
            }
        }

        assertThat(failures).as("application domain-table reads").isEmpty();
    }

    private static Path repositoryRoot() {
        Path current = Path.of("").toAbsolutePath();
        while (current != null && !Files.exists(current.resolve("settings.gradle"))) {
            current = current.getParent();
        }
        assertThat(current).as("repository root").isNotNull();
        return current;
    }

    private static List<OwnerRule> loadRules(Path root) throws IOException {
        List<String> lines = Files.readAllLines(root.resolve("config/module-table-ownership.txt"));
        List<OwnerRule> rules = new ArrayList<>();
        for (String line : lines) {
            String value = line.strip();
            if (value.isEmpty() || value.startsWith("#")) continue;
            String[] parts = value.split("\\s+");
            assertThat(parts).as("manifest line: " + value).hasSize(3);
            rules.add(new OwnerRule(parts[0], parts[1], parts[2]));
        }
        return rules;
    }

    private static Set<TableKey> migrationTables(Path root) throws IOException {
        Set<TableKey> tables = new HashSet<>();
        try (Stream<Path> modules = Files.list(root)) {
            for (Path module : modules.filter(Files::isDirectory)
                    .filter(path -> path.getFileName().toString().regionMatches(true, 0, "Atlas-", 0, 6))
                    .toList()) {
                String name = module.getFileName().toString().substring("Atlas-".length());
                String scope = scopeOf(name);
                Path resources = module.resolve("src/main/resources/db");
                addMigrationTables(tables, resources.resolve("migration"), scope);
                READ_MODEL_MIGRATIONS.forEach((folder, readModelScope) ->
                        addMigrationTables(tables, resources.resolve(folder), readModelScope));
            }
        }
        return tables;
    }

    private static void addMigrationTables(Set<TableKey> tables, Path migration, String scope) {
        if (!Files.isDirectory(migration)) return;
        try (Stream<Path> files = Files.list(migration)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".sql")).toList()) {
                Matcher matcher = CREATE_TABLE.matcher(Files.readString(file));
                while (matcher.find()) {
                    tables.add(new TableKey(scope, matcher.group(1).toLowerCase()));
                }
            }
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private static List<Path> javaSources(Path root, String module) throws IOException {
        Path source = root.resolve("Atlas-" + module).resolve("src/main/java");
        if (!Files.isDirectory(source)) return List.of();
        try (Stream<Path> files = Files.walk(source)) {
            return files.filter(path -> path.toString().endsWith(".java")).toList();
        }
    }

    private static List<String> sqlLiterals(String source) {
        List<String> values = new ArrayList<>();
        Matcher matcher = SQL_TEXT.matcher(source);
        while (matcher.find()) {
            String value = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
            if (value != null) values.add(value);
        }
        return values;
    }

    private static List<TableReference> references(String sql) {
        List<TableReference> references = new ArrayList<>();
        Matcher matcher = TABLE_REF.matcher(sql);
        while (matcher.find()) {
            String keyword = matcher.group(1).toUpperCase();
            boolean write = keyword.startsWith("INSERT") || keyword.startsWith("UPDATE")
                    || keyword.startsWith("DELETE") || keyword.startsWith("TRUNCATE");
            references.add(new TableReference(matcher.group(2).toLowerCase(), write));
        }
        return references;
    }

    private static List<String> ownerCandidates(TableKey table, List<OwnerRule> rules) {
        List<String> exact = new ArrayList<>();
        List<String> prefix = new ArrayList<>();
        for (OwnerRule rule : rules) {
            if (!rule.scope().equals(table.scope())) continue;
            if (rule.token().endsWith("*")) {
                if (table.name().startsWith(rule.token().substring(0, rule.token().length() - 1))) {
                    prefix.add(rule.owner());
                }
            } else if (rule.token().equals(table.name())) {
                exact.add(rule.owner());
            }
        }
        return exact.isEmpty() ? prefix : exact;
    }

    private static boolean matches(OwnerRule rule, TableKey table) {
        if (!rule.scope().equals(table.scope())) return false;
        if (rule.token().endsWith("*")) {
            return table.name().startsWith(rule.token().substring(0, rule.token().length() - 1));
        }
        return rule.token().equals(table.name());
    }

    private static String scopeOf(String module) {
        return switch (module) {
            case "inventory-location" -> "location";
            default -> "app";
        };
    }

    private record OwnerRule(String scope, String owner, String token) {
    }

    private record TableKey(String scope, String name) {
    }

    private record TableReference(String table, boolean write) {
    }
}
