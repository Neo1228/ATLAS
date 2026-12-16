package com.atlas.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.settlement.dto.response.LedgerAuditResponse.Finding;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.json.JsonMapper;

/** 같은 SQL의 조회 결과와 정답 파일을 따로 비교한다. 합계가 같아도 항목이 다르면 실패다. */
public final class LedgerAuditOracle {
    static final String RESOURCE = "ledger-audit/ledger-audit.sql";
    static final String ROOT = "ledger-audit-contention/";
    static final String EXPECTED_RESOURCE = ROOT + "expected-vectors.json";
    private static final Map<String, List<Finding>> EXPECTED = loadExpected();
    static final List<String> QUERIES = Arrays.stream(resource(RESOURCE).lines()
            .filter(line -> !line.stripLeading().startsWith("--"))
            .collect(Collectors.joining("\n")).split(";"))
            .map(String::strip).filter(statement -> !statement.isEmpty()).toList();

    private LedgerAuditOracle() {
    }

    static String resource(String path) {
        try {
            return new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    public static List<String> names() {
        return expected("clean").stream().map(Finding::check).toList();
    }

    public static List<Finding> expected(String scenario) {
        if (!EXPECTED.containsKey(scenario)) {
            throw new IllegalArgumentException("정답이 없는 사례: " + scenario);
        }
        return List.copyOf(EXPECTED.get(scenario));
    }

    private static Map<String, List<Finding>> loadExpected() {
        Map<String, List<Finding>> rows = new LinkedHashMap<>();
        var vectors = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .build().readTree(resource(EXPECTED_RESOURCE));
        assertThat(vectors.isObject()).isTrue();
        for (var scenario : vectors.properties()) {
            var expected = scenario.getValue();
            assertThat(expected.isArray()).isTrue();
            List<Finding> findings = new ArrayList<>();
            for (var row : expected) {
                assertThat(row.isObject()).isTrue();
                assertThat(row.propertyNames()).containsExactlyInAnyOrder("check", "violations", "reason");
                var check = row.path("check");
                var count = row.path("violations");
                var reason = row.path("reason");
                assertThat(check.isString() && !check.asString().isBlank()).isTrue();
                assertThat(count.isIntegralNumber() && count.canConvertToLong()).isTrue();
                assertThat(reason.isString() && !reason.asString().isBlank()).isTrue();
                findings.add(new Finding(check.asString(), count.asLong()));
            }
            rows.put(scenario.getKey(), List.copyOf(findings));
        }
        var names = rows.get("clean").stream().map(Finding::check).toList();
        assertThat(names).hasSize(18).doesNotHaveDuplicates();
        assertThat(rows.keySet()).containsAll(names).contains("clean", "committed").hasSize(20);
        for (var entry : rows.entrySet()) {
            assertThat(entry.getValue()).extracting(Finding::check).containsExactlyElementsOf(names);
            assertThat(entry.getValue()).allMatch(finding -> finding.violations() >= 0);
        }
        return rows;
    }

    public static void assertVector(String scenario, List<Finding> observed) {
        assertThat(observed).as(scenario).hasSize(18).allMatch(row -> row.violations() >= 0)
                .extracting(Finding::check).doesNotHaveDuplicates();
        assertThat(observed).as(scenario).containsExactlyElementsOf(expected(scenario));
    }

    public static List<Finding> readRaw(Connection connection) throws SQLException {
        var findings = new ArrayList<Finding>();
        try (var statement = connection.createStatement()) {
            for (String sql : QUERIES) {
                try (var rows = statement.executeQuery(sql)) {
                    assertThat(rows.next()).isTrue();
                    String name = rows.getString("check_name");
                    long count = rows.getLong("violations");
                    assertThat(rows.wasNull()).isFalse();
                    findings.add(new Finding(name, count));
                    assertThat(rows.next()).isFalse();
                }
            }
        }
        return findings;
    }

    /** 단일 문장으로 대차 균형을 지키면서 매입 총액과 청산액만 다르게 기록한다. */
    public static void commitMismatch(JdbcTemplate jdbc) {
        assertThat(jdbc.update("""
                WITH journal AS (
                    INSERT INTO settlement_journal (source_order_id, source_attempt_id, seller_id,
                            currency, gross_amount_won, recorded_at)
                    VALUES (?, ?, ?, 'KRW', 2, now()) RETURNING journal_id
                )
                INSERT INTO settlement_entry (journal_id, account_code, entry_side, amount_won, recorded_at)
                SELECT journal_id, account, side, 1, now() FROM journal
                CROSS JOIN (VALUES ('PSP_CLEARING', 'DEBIT'), ('PLATFORM_FEE', 'CREDIT')) e(account, side)
                """, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())).isEqualTo(2);
    }
}
