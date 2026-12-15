package com.atlas.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.atlas.catalog.repository.ProductRepository;
import java.sql.Array;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.jpa.repository.Query;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 출시한 검색 SQL({@link ProductRepository#searchPublic})을 라벨 질의 64건으로 재생한다(EXP-120, EXP-123).
 *
 * <p>같은 컨테이너에 LC_CTYPE이 {@code en_US.utf8}인 기본 데이터베이스와 {@code C}인 데이터베이스를 두고 V1~V14를 각각 적용한다.
 * pg_trgm처럼 ctype에 따라 한글을 버리는 방식으로 바뀌면 C 쪽의 한국어 recall이 0으로 떨어져 이 시험이 실패한다.
 *
 * <p>EXP-123의 희귀 n-gram 후보 탐색({@code probe})과 EXP-126의 단계 탐색은 결과를 바꾸면 안 된다. 그래서 {@code ANALYZE}
 * 뒤(통계로 probe를 고른 상태) 관련도를 EXP-120 값에 고정하고, 질의마다 limit 1·2·3·5·1,000의 결과 목록을 모든 n-gram으로
 * 후보를 찾는 원래 식({@link #REFERENCE})과 대조한다. 고정 입력은 120개라 단계 1(모든 n-gram을 가진 상품)이 끝나는 것은
 * 작은 limit뿐이어서 작은 limit을 함께 본다. 판매 채널·상태·가격 조건은 정렬 뒤에 보므로, 일부 상품을 걸러 낸 상태와
 * 가격 범위에서도 대조한다. probe가 정해진 크기이고 가장 드문 n-gram으로 고르는지, 단계 1에서 끝나는 질의가 있는지도
 * 본다(둘 다 어기면 결과는 같아도 느려진다).
 */
@Testcontainers(disabledWithoutDocker = true)
class ProductSearchRelevanceIntegrationTest {
    private static final Set<String> KOREAN_KINDS = Set.of("ko", "ko-particle", "ko-attr", "ko-typo");
    private static final List<Integer> LIMITS = List.of(1, 2, 3, 5, 1000);
    private static final Pattern LEVEL_SCAN = Pattern.compile("CTE Scan on level l \\(actual rows=([0-9.]+)");
    private static final RowMapper<String> KEY = (rs, row) -> key(rs.getObject(1, UUID.class));
    /** 후보를 모든 n-gram으로 찾고 문턱·정렬을 그대로 적용한 원래 식(#760 이전 {@code searchPublic}). 결과의 정의다. */
    private static final String REFERENCE = """
            WITH q AS MATERIALIZED (
                SELECT catalog_search_grams(catalog_search_terms(CAST(:query AS text))) AS grams
            ),
            candidate AS (
                SELECT p.product_id, cardinality(p.search_name_grams) AS name_size,
                       (SELECT count(*) FROM unnest(q.grams) g WHERE g = ANY (p.search_grams)) AS hits,
                       (SELECT count(*) FROM unnest(q.grams) g WHERE g = ANY (p.search_name_grams)) AS name_hits,
                       cardinality(q.grams) AS query_size
                FROM product p CROSS JOIN q
                WHERE p.search_grams && q.grams
                    AND p.status = 'ACTIVE'
                    AND EXISTS (SELECT 1 FROM product_channel_availability c
                        WHERE c.product_id = p.product_id AND c.sales_channel = 'ONLINE_STORE' AND c.available = TRUE)
                    AND (CAST(:minPriceWon AS bigint) IS NULL AND CAST(:maxPriceWon AS bigint) IS NULL
                        OR EXISTS (
                            SELECT 1 FROM seller_sku sku
                            WHERE sku.product_id = p.product_id
                              AND (CASE WHEN sku.sale_price_won IS NOT NULL
                                             AND sku.sale_starts_at <= CAST(:asOf AS timestamptz)
                                             AND CAST(:asOf AS timestamptz) < sku.sale_ends_at
                                        THEN sku.sale_price_won ELSE sku.price_won END)
                                  BETWEEN COALESCE(CAST(:minPriceWon AS bigint), 0)
                                      AND COALESCE(CAST(:maxPriceWon AS bigint), 9223372036854775807)))
            )
            SELECT product_id
            FROM candidate
            WHERE hits * 5 >= query_size * 2
            ORDER BY 2 * name_hits + hits DESC, name_size, product_id
            LIMIT :limit
            """;

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.6")
            .withDatabaseName("atlas").withUsername("atlas").withPassword("atlas");

    private record Label(int queryId, String kind, String query, Set<String> relevant, Set<String> partial) {
    }

    private record Run(String ctype, List<Label> labels, Map<Integer, List<String>> topFive) {
    }

    @Test
    void koreanAndEnglishRecallHoldsAndRankingIsIdenticalUnderUtf8AndCCtype() throws Exception {
        try (Connection admin = connect(POSTGRES.getJdbcUrl())) {
            admin.createStatement().execute(
                    "CREATE DATABASE search_c TEMPLATE template0 LC_CTYPE 'C' LC_COLLATE 'C' ENCODING 'UTF8'");
        }
        Run utf8 = run(POSTGRES.getJdbcUrl());
        Run cType = run(POSTGRES.getJdbcUrl().replace("/atlas", "/search_c"));

        assertThat(utf8.ctype()).isEqualTo("en_US.utf8");
        assertThat(cType.ctype()).isEqualTo("C");
        assertThat(utf8.labels()).hasSize(64);
        assertThat(cType.topFive()).isEqualTo(utf8.topFive());
        for (Run run : List.of(utf8, cType)) {
            Map<String, double[]> metrics = metrics(run);
            System.out.printf("search relevance ctype=%s n=%d recall@5=%.3f nDCG@5=%.3f korean recall@5=%.3f%n",
                    run.ctype(), run.labels().size(), metrics.get("all")[0], metrics.get("all")[1],
                    metrics.get("korean")[0]);
            // EXP-120 측정값(0.956 / 0.771)에 고정한다. 후보 탐색을 바꿔 상위 5건이 하나라도 달라지면 값이 움직인다.
            assertThat(metrics.get("all")[0]).as("recall@5 under %s", run.ctype()).isCloseTo(0.956, within(0.0005));
            assertThat(metrics.get("all")[1]).as("nDCG@5 under %s", run.ctype()).isCloseTo(0.771, within(0.0005));
            assertThat(metrics.get("korean")[0]).as("Korean recall@5 under %s", run.ctype())
                    .isGreaterThanOrEqualTo(0.85);
            assertThat(metrics.get("ko-particle")[0]).as("particle recall@5 under %s", run.ctype())
                    .isGreaterThanOrEqualTo(0.85);
        }
    }

    private static Run run(String jdbcUrl) throws Exception {
        Flyway.configure().dataSource(jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration").configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
                .load().migrate();
        SingleConnectionDataSource dataSource = new SingleConnectionDataSource(connect(jdbcUrl), true);
        try {
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            String ctype = jdbc.queryForObject(
                    "SELECT datctype FROM pg_database WHERE datname = current_database()", String.class);
            try (Connection connection = dataSource.getConnection()) {
                ScriptUtils.executeSqlScript(connection, new ClassPathResource("search/product-search-relevance.sql"));
            }
            UUID sellerId = UUID.randomUUID();
            UUID categoryId = UUID.randomUUID();
            jdbc.update("INSERT INTO seller (seller_id) VALUES (?)", sellerId);
            jdbc.update("INSERT INTO product_category (category_id, seller_id, code, name) VALUES (?, ?, 'all', 'all')",
                    categoryId, sellerId);
            // 키 순서와 UUID 순서를 맞춰 동점 정렬이 실험 표와 같게 한다.
            jdbc.update("""
                    INSERT INTO product (product_id, seller_id, name, description, primary_category_id)
                    SELECT CAST('00000000-0000-0000-0000-' || lpad(substr(product_key, 2), 12, '0') AS uuid),
                           ?, name, description, ?
                    FROM search_fixture_product
                    """, sellerId, categoryId);
            jdbc.update("""
                    INSERT INTO product_channel_availability (product_id, sales_channel, available)
                    SELECT product_id, 'ONLINE_STORE', TRUE FROM product
                    """);
            // probe가 pg_stats 원소 빈도로 n-gram을 고르게 한다(통계가 없으면 이름순으로 골라 빈도 검사가 무의미하다).
            jdbc.execute("ANALYZE product");
            List<Label> labels = jdbc.query("""
                    SELECT query_id, kind, query, relevant, partial FROM search_fixture_query ORDER BY query_id
                    """, (rs, row) -> new Label(rs.getInt(1), rs.getString(2), rs.getString(3),
                    Set.of((String[]) rs.getArray(4).getArray()), Set.of((String[]) rs.getArray(5).getArray())));
            NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(dataSource);
            String sql = ProductRepository.class.getMethod("searchPublic", String.class, Long.class, Long.class,
                    Instant.class, int.class).getAnnotation(Query.class).value();
            assertThat(sql).contains("level AS MATERIALIZED");
            // EXP-190(#1259): 단계 1의 겹침 수 재계산을 생략한 변형도 같은 원래 식과 대조한다.
            String knownHitsSql = ProductRepository.class.getMethod("searchPublicKnownStageOneHits", String.class,
                    Long.class, Long.class, Instant.class, int.class).getAnnotation(Query.class).value();
            assertThat(knownHitsSql).contains("l.step = 1 OR g = ANY (p.search_grams)");
            String probeOnly = sql.substring(0, sql.indexOf("SELECT page.product_id")) + """
                    SELECT q.n, q.min_hits, l.probe, ARRAY(
                           SELECT g FROM unnest(q.grams) g WHERE g <> ALL (l.probe)) AS rest
                    FROM q LEFT JOIN level l ON l.step = 2
                    """;
            Map<String, Double> frequency = new HashMap<>();
            jdbc.query("""
                    SELECT e.elem, e.freq FROM pg_stats s
                    CROSS JOIN unnest(CAST(CAST(s.most_common_elems AS text) AS text[]), s.most_common_elem_freqs)
                        AS e(elem, freq)
                    WHERE s.tablename = 'product' AND s.attname = 'search_grams' AND e.elem IS NOT NULL
                    """, rs -> {
                frequency.put(rs.getString(1), rs.getDouble(2));
            });
            assertThat(frequency).as("ANALYZE must leave element frequencies for the probe").isNotEmpty();
            Map<Integer, List<String>> topFive = new LinkedHashMap<>();
            int probed = 0;
            int total = 0;
            int settled = 0;
            for (Label label : labels) {
                MapSqlParameterSource parameters = parameters(label.query(), 5, null, null);
                topFive.put(label.queryId(), named.query(sql, parameters, KEY));
                assertSameAsReference(named, sql, label.query(), null, null);
                assertSameAsReference(named, knownHitsSql, label.query(), null, null);
                assertThat(named.query(knownHitsSql, parameters, KEY)).as("known-hits variant of %s", label.query())
                        .isEqualTo(topFive.get(label.queryId()));
                Map<String, Object> probe = named.queryForMap(probeOnly, parameters);
                int n = (Integer) probe.get("n");
                List<String> chosen = strings(probe.get("probe"));
                List<String> rest = strings(probe.get("rest"));
                assertThat(chosen).as("probe size of %s", label.query())
                        .hasSize(n == 0 ? 0 : n - (Integer) probe.get("min_hits") + 1);
                double rarestSkipped = rest.stream().mapToDouble(g -> frequency.getOrDefault(g, 0.0)).min()
                        .orElse(Double.MAX_VALUE);
                assertThat(chosen).as("probe of %s picks the rarest grams", label.query())
                        .allSatisfy(g -> assertThat(frequency.getOrDefault(g, 0.0)).isLessThanOrEqualTo(rarestSkipped));
                probed += chosen.size();
                total += n;
                settled += stopsAtFirstStep(named, sql, label.query()) ? 1 : 0;
            }
            System.out.printf("search probe ctype=%s probe grams=%d of %d, settled at step 1 (limit 1) %d of %d%n",
                    ctype, probed, total, settled, labels.size());
            // EXP-126: limit 1에서 단계 1(모든 n-gram을 가진 상품)로 끝나는 질의 수. 단계 탐색을 빼면 결과는 같아도 0이 된다.
            assertThat(settled).as("queries settled by the all-grams step at limit 1").isEqualTo(41);
            // 채널·상태·가격 조건은 점수로 정렬한 뒤 본다. 일부 상품을 걸러 낸 상태에서도 원래 식과 같아야 한다.
            jdbc.update("""
                    UPDATE product_channel_availability SET available = FALSE
                    WHERE CAST(right(CAST(product_id AS text), 2) AS int) % 3 = 0
                    """);
            jdbc.update("UPDATE product SET status = 'INACTIVE' WHERE CAST(right(CAST(product_id AS text), 2) AS int) % 7 = 0");
            jdbc.update("""
                    INSERT INTO seller_sku (seller_id, sku_id, created_at, product_id, price_won)
                    SELECT seller_id, 'S-' || product_id, now(), product_id,
                           1000 * (1 + CAST(right(CAST(product_id AS text), 3) AS int) % 50)
                    FROM product
                    """);
            for (Label label : labels) {
                assertSameAsReference(named, sql, label.query(), null, null);
                assertSameAsReference(named, sql, label.query(), 10_000L, 30_000L);
                assertSameAsReference(named, knownHitsSql, label.query(), null, null);
                assertSameAsReference(named, knownHitsSql, label.query(), 10_000L, 30_000L);
            }
            return new Run(ctype, labels, topFive);
        } finally {
            dataSource.destroy();
        }
    }

    /** recall@5 = 상위 5건 중 등급 2 개수 / min(등급 2 수, 5). nDCG@5는 등급 2·1, 이득 2^g - 1. */
    private static Map<String, double[]> metrics(Run run) {
        Map<String, List<double[]>> groups = new HashMap<>();
        for (Label label : run.labels()) {
            List<String> top = run.topFive().getOrDefault(label.queryId(), List.of());
            double hits = top.stream().filter(label.relevant()::contains).count();
            double recall = hits / Math.min(label.relevant().size(), 5);
            double dcg = 0;
            for (int i = 0; i < top.size(); i++) {
                int grade = label.relevant().contains(top.get(i)) ? 2 : label.partial().contains(top.get(i)) ? 1 : 0;
                dcg += (Math.pow(2, grade) - 1) / (Math.log(i + 2) / Math.log(2));
            }
            List<Integer> ideal = new ArrayList<>();
            label.relevant().forEach(ignored -> ideal.add(2));
            label.partial().forEach(ignored -> ideal.add(1));
            double idcg = 0;
            for (int i = 0; i < Math.min(5, ideal.size()); i++) {
                idcg += (Math.pow(2, ideal.get(i)) - 1) / (Math.log(i + 2) / Math.log(2));
            }
            double[] value = {recall, dcg / idcg};
            groups.computeIfAbsent("all", ignored -> new ArrayList<>()).add(value);
            groups.computeIfAbsent(label.kind(), ignored -> new ArrayList<>()).add(value);
            if (KOREAN_KINDS.contains(label.kind())) {
                groups.computeIfAbsent("korean", ignored -> new ArrayList<>()).add(value);
            }
        }
        Map<String, double[]> means = new HashMap<>();
        groups.forEach((group, values) -> means.put(group, new double[] {
                values.stream().mapToDouble(value -> value[0]).average().orElse(0),
                values.stream().mapToDouble(value -> value[1]).average().orElse(0)}));
        return means;
    }

    private static void assertSameAsReference(NamedParameterJdbcTemplate named, String sql, String query,
            Long minPriceWon, Long maxPriceWon) {
        for (int limit : LIMITS) {
            MapSqlParameterSource parameters = parameters(query, limit, minPriceWon, maxPriceWon);
            assertThat(named.query(sql, parameters, KEY))
                    .as("%s limit %d price %s..%s vs all-gram reference", query, limit, minPriceWon, maxPriceWon)
                    .isEqualTo(named.query(REFERENCE, parameters, KEY));
        }
    }

    /** limit 1 실행 계획에서 {@code level}을 한 행만 읽었으면(단계 2를 건너뛰었으면) 참이다. */
    private static boolean stopsAtFirstStep(NamedParameterJdbcTemplate named, String sql, String query) {
        String plan = String.join("\n", named.queryForList("EXPLAIN (ANALYZE, COSTS OFF, TIMING OFF, SUMMARY OFF) " + sql,
                parameters(query, 1, null, null), String.class));
        Matcher scan = LEVEL_SCAN.matcher(plan);
        if (!scan.find()) {
            return false;
        }
        return Double.parseDouble(scan.group(1)) == 1.0;
    }

    private static MapSqlParameterSource parameters(String query, int limit, Long minPriceWon, Long maxPriceWon) {
        return new MapSqlParameterSource().addValue("query", query).addValue("minPriceWon", minPriceWon)
                .addValue("maxPriceWon", maxPriceWon).addValue("asOf", Timestamp.from(Instant.now()))
                .addValue("limit", limit);
    }

    private static List<String> strings(Object array) throws SQLException {
        return array == null ? List.of() : List.of((String[]) ((Array) array).getArray());
    }

    private static String key(UUID productId) {
        return "p" + productId.toString().substring(33);
    }

    private static Connection connect(String url) throws SQLException {
        return DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
