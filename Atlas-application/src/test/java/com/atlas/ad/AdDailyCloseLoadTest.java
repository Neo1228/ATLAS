package com.atlas.ad;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.ad.dto.response.AdResponse.CloseReport;
import com.atlas.support.SharedPostgresContainer;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** EXP-225 전용 합성 입력. 해당 클래스의 Testcontainers DB 이외에는 접속하지 않는다. */
@EnabledIfEnvironmentVariable(named = "ATLAS_1340_LOAD", matches = "1")
class AdDailyCloseLoadTest extends AdCloseFixture {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        bind(registry, POSTGRES);
    }

    private final boolean full = "full".equals(System.getenv("ATLAS_1340_SIZE"));
    private final boolean realtime = "1".equals(System.getenv("ATLAS_1340_REALTIME"));
    private final int days = full ? 30 : 3;
    private final int campaignsPerRun = full ? 100 : 4;
    private final int sales = full ? 100_000 : 36;
    private Path output;

    @Test
    void compareYesterdayOnlyAndRecoveryWithUniformAndConcentratedInput() throws Exception {
        Path local = Path.of("..", ".local", "out", "issue-1340").toAbsolutePath().normalize();
        Files.createDirectories(local);
        Path requested = Path.of(System.getenv().getOrDefault("ATLAS_OUT", local.toString())).toAbsolutePath().normalize();
        if (!requested.startsWith(local)) throw new IllegalArgumentException("Use the issue-1340 output directory");
        Files.createDirectories(requested);
        if (!requested.toRealPath().startsWith(local.toRealPath())) throw new IllegalArgumentException("Output symlink");
        output = Files.createTempDirectory(requested, "close-");
        System.out.println("EXP-225 " + output);
        csv("input", "run,day,campaign,bid,order_id,event,source,amount_micros,visible_at_barrier");
        csv("barriers", "run,stage,observed_at,snapshot");
        csv("snapshots", "run,variant,day,campaign,net,count");
        csv("late-diff", "run,kind,rows");
        csv("timeline", "run,profile,sequence,warmup,variant,poll,inserted,missing,elapsed_ms,oldest_seconds");
        int run = 0;
        for (String profile : List.of("uniform", "skew")) {
            for (String sequence : List.of("warmup", "AB", "BA", "BA", "AB")) {
                // 각 실행의 날짜를 역순으로 배치한다. 앞선 실행의 DB를 지우지 않고 현재 상한에서 제외한다.
                LocalDate start = START.plusDays((9L - run) * 45);
                LocalDate end = start.plusDays(days - 1);
                clock.set(midnight(end.plusDays(1)));
                Input input = seed(run, profile, start);
                csv("barriers", run + ",committed," + Instant.now() + "," + snapshot());
                boolean warmup = "warmup".equals(sequence);
                for (char variant : (warmup ? "AB" : sequence).toCharArray()) {
                    if (variant == 'A') baseline(run, profile, sequence, warmup, end, input);
                    else candidate(run, profile, sequence, warmup, start, end, input);
                }
                run++;
            }
        }
        String resources = """
                {"size":"%s","realtime":%s,"salesPerRun":%d,"seed":1340,"java":"%s","postgres":"%s",
                 "maxHeapBytes":%d,"gcMillis":%d,"factBytes":%d,"dayBytes":%d,"differenceBytes":%d,
                 "commits":%d,"rollbacks":%d,"deadlocks":%d,"cpuLimit":null,"containerMemoryLimit":null}
                """.formatted(full ? "full" : "smoke", realtime, sales, System.getProperty("java.version"),
                jdbc.queryForObject("SHOW server_version", String.class), Runtime.getRuntime().maxMemory(),
                ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(gc -> gc.getCollectionTime()).sum(),
                bytes("ad_close_fact"), bytes("ad_close_day"), bytes("ad_close_difference"),
                stat("xact_commit"), stat("xact_rollback"), stat("deadlocks"));
        Files.writeString(output.resolve("resources.json"), resources, StandardOpenOption.CREATE_NEW);
    }

    private Input seed(int run, String profile, LocalDate start) throws IOException {
        List<Campaign> owners = new ArrayList<>();
        Map<Key, Totals> expected = new HashMap<>();
        Map<UUID, Sale> input = new HashMap<>();
        for (int index = 0; index < campaignsPerRun; index++) {
            Campaign owner = campaign(start, days);
            owners.add(owner);
            for (int offset = 0; offset < days; offset++) {
                expected.put(new Key(owner.campaign(), start.plusDays(offset)), new Totals(0, 0));
            }
        }
        SplittableRandom random = new SplittableRandom(1340);
        StringBuilder rows = new StringBuilder();
        for (int index = 0; index < sales; index++) {
            // 마지막 캠페인은 무전환 대조군이다.
            int ownerIndex = random.nextInt(campaignsPerRun - 1);
            if ("skew".equals(profile)) ownerIndex = index % 5 == 0 ? 1 + index % (campaignsPerRun - 2) : 0;
            Campaign owner = owners.get(ownerIndex);
            LocalDate day = start.plusDays(random.nextInt(days));
            long sequence = ((long) run * sales + index) * 4;
            Sale sale = new Sale(owner, new UUID(1340, sequence), new UUID(1340, sequence + 1),
                    new UUID(1340, sequence + 2), midnight(day).plusSeconds(10 + index % 86_000),
                    500 + random.nextInt(20_000), 1);
            input.put(sale.bid(), sale);
            expected.merge(new Key(owner.campaign(), day), new Totals(sale.gross(), 1),
                    (left, right) -> new Totals(left.net() + right.net(), left.count() + 1));
            rows.append(run).append(',').append(day).append(',').append(owner.campaign()).append(',')
                    .append(sale.bid()).append(',').append(sale.order()).append(',').append(sale.event()).append(',')
                    .append(sale.item()).append(',').append(sale.gross()).append(",true\n");
            if (rows.length() > 256_000) {
                csv("input", rows.toString().stripTrailing());
                rows.setLength(0);
            }
        }
        if (!rows.isEmpty()) csv("input", rows.toString().stripTrailing());
        new TransactionTemplate(transactions).executeWithoutResult(status -> insertSales(input.values().stream().toList()));
        return new Input(expected, input);
    }

    private void insertSales(List<Sale> rows) {
        jdbc.execute("""
                CREATE TEMP TABLE close_input (seller uuid, product uuid, campaign uuid, creative uuid, bid uuid,
                    order_id uuid, item uuid, checkout uuid, paid_at timestamptz, won bigint) ON COMMIT DROP
                """);
        jdbc.batchUpdate("INSERT INTO close_input VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", rows, 500, (stmt, sale) -> {
            stmt.setObject(1, sale.owner().seller());
            stmt.setObject(2, sale.owner().product());
            stmt.setObject(3, sale.owner().campaign());
            stmt.setObject(4, sale.owner().creative());
            stmt.setObject(5, sale.bid());
            stmt.setObject(6, sale.order());
            stmt.setObject(7, sale.item());
            stmt.setObject(8, new UUID(1340, sale.bid().getLeastSignificantBits() + 3));
            stmt.setTimestamp(9, Timestamp.from(sale.at()));
            stmt.setLong(10, sale.unitWon());
        });
        jdbc.update("""
                INSERT INTO buyer_checkout(checkout_id, buyer_ref, idempotency_key, state, total_won, created_at, updated_at)
                SELECT checkout, 'buyer', checkout::text, 'PAID', won, paid_at, paid_at FROM close_input
                """);
        jdbc.update("""
                INSERT INTO purchase_order(order_id, seller_id, buyer_ref, state, checkout_expires_at,
                    created_at, updated_at, order_source, checkout_id)
                SELECT order_id, seller, 'buyer', 'PAID', paid_at + interval '1 hour', paid_at, paid_at, 'CART', checkout
                FROM close_input
                """);
        jdbc.update("""
                INSERT INTO order_item(order_item_id, order_id, product_id, seller_id, sku_id, product_name,
                    quantity, unit_price_won, attribution_token)
                SELECT item, order_id, product, seller, 'sku', 'Ad', 1, won, 'token-' || bid FROM close_input
                """);
        jdbc.update("""
                INSERT INTO ad_bid_reservation(bid_id, request_id, imp_id, campaign_id, creative_id, budget_date,
                    amount_micros, status, expires_at, created_at, attribution_token)
                SELECT bid, bid::text, 'imp', campaign, creative, (paid_at AT TIME ZONE 'UTC')::date, 100, 'CHARGED',
                    paid_at, paid_at, 'token-' || bid FROM close_input
                """);
        jdbc.update("""
                INSERT INTO ad_event(event_id, event_type, bid_id, occurred_at, received_at, payload_hash)
                SELECT 'click-' || bid, 'CLICK', bid, paid_at - interval '1 second', paid_at, repeat('0', 64)
                FROM close_input
                """);
        jdbc.update("""
                INSERT INTO ad_event(event_id, event_type, bid_id, occurred_at, received_at, payload_hash,
                    order_id, value_micros)
                SELECT 'conversion-' || bid, 'CONVERSION', bid, paid_at, paid_at, repeat('1', 64),
                    order_id, won * 1000000 FROM close_input
                """);
        jdbc.update("""
                INSERT INTO ad_conversion_item(conversion_event_id, order_item_id, value_micros)
                SELECT 'conversion-' || bid, item, won * 1000000 FROM close_input
                """);
    }

    private void baseline(int run, String profile, String sequence, boolean warmup, LocalDate end, Input input)
            throws IOException {
        long begin = System.nanoTime();
        Map<Key, Totals> actual = new HashMap<>();
        // 기존 전날 일괄 캡처의 집계 범위. 격리된 임시 표만 사용하므로 B의 최초 행을 선점하지 않는다.
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            jdbc.execute("CREATE TEMP TABLE close_baseline (LIKE ad_conversion_daily_snapshot INCLUDING ALL) ON COMMIT DROP");
            jdbc.update("""
                    INSERT INTO close_baseline
                    SELECT r.campaign_id, ?, sum(e.value_micros), sum(COALESCE(a.delta,0)),
                           sum(e.value_micros + COALESCE(a.delta,0)),
                           count(*) FILTER (WHERE e.value_micros + COALESCE(a.delta,0) > 0), now()
                    FROM ad_event e JOIN ad_bid_reservation r ON r.bid_id = e.bid_id
                    LEFT JOIN (SELECT bid_id, sum(delta_value_micros) AS delta FROM ad_conversion_adjustment
                        GROUP BY bid_id) a ON a.bid_id = e.bid_id
                    WHERE e.event_type = 'CONVERSION' AND e.occurred_at >= ? AND e.occurred_at < ?
                    GROUP BY r.campaign_id ON CONFLICT DO NOTHING
                    """, end, Timestamp.from(midnight(end)), Timestamp.from(midnight(end.plusDays(1))));
            jdbc.query("SELECT campaign_id, net_value_micros, conversion_count FROM close_baseline", row -> {
                actual.put(new Key(row.getObject(1, UUID.class), end), new Totals(row.getLong(2), row.getLong(3)));
            });
        });
        csv("timeline", run + "," + profile + "," + sequence + "," + warmup + ",A,1," + actual.size()
                + "," + (input.totals().size() - actual.size()) + "," + elapsed(begin) + "," + (days - 1) * 86_400);
        writeSnapshots(run, "A", actual);
        assertThat(input.totals()).containsAllEntriesOf(actual);
        assertThat(actual.size()).isLessThan(input.totals().size());
    }

    private void candidate(int run, String profile, String sequence, boolean warmup, LocalDate start, LocalDate end,
            Input input) throws Exception {
        int missing = input.totals().size();
        int limit = (missing + 19) / 20 + 2;
        long begin = System.nanoTime();
        for (int poll = 1; poll <= limit && missing > 0; poll++) {
            if (poll > 1 && realtime) TimeUnit.SECONDS.sleep(30);
            int added = dailyClose.closeDueThrough(end, new CloseReport(List.of()));
            assertThat(added).isBetween(0, 20);
            missing -= added;
            long oldest = jdbc.queryForObject("""
                    SELECT COALESCE(extract(epoch FROM (?::timestamptz - min(first_due_at))),0)::bigint
                    FROM ad_close_day WHERE state <> 'SEALED' AND snapshot_date BETWEEN ? AND ?
                    """, Long.class, Timestamp.from(clock.instant()), start, end);
            csv("timeline", run + "," + profile + "," + sequence + "," + warmup + ",B," + poll + ","
                    + added + "," + missing + "," + elapsed(begin) + "," + oldest);
        }
        csv("barriers", run + ",closed," + Instant.now() + "," + snapshot());
        Map<Key, Totals> actual = new HashMap<>();
        jdbc.query("""
                SELECT campaign_id, snapshot_date, net_value_micros, conversion_count FROM ad_conversion_daily_snapshot
                WHERE snapshot_date BETWEEN ? AND ?
                """, row -> {
                    actual.put(new Key(row.getObject(1, UUID.class), row.getObject(2, LocalDate.class)),
                            new Totals(row.getLong(3), row.getLong(4)));
                }, start, end);
        writeSnapshots(run, "B", actual);
        int differences = jdbc.queryForObject("""
                SELECT count(*) FROM ad_close_difference WHERE snapshot_date BETWEEN ? AND ?
                """, Integer.class, start, end);
        csv("late-diff", run + ",all," + differences);
        assertThat(differences).isZero();
        assertThat(missing).as("미확정 캠페인·날짜").isZero();
        assertThat(actual).containsExactlyInAnyOrderEntriesOf(input.totals());
        Set<String> remaining = new HashSet<>();
        for (Sale sale : input.sales().values()) {
            remaining.add(sale.event() + ":ORIGINAL:" + sale.event());
            remaining.add(sale.event() + ":ITEM:" + sale.item());
        }
        jdbc.query("""
                SELECT campaign_id, snapshot_date, event_id, kind, source_key, amount_micros FROM ad_close_fact
                WHERE snapshot_date BETWEEN ? AND ?
                """, row -> {
                    String event = row.getString(3);
                    Sale sale = input.sales().get(UUID.fromString(event.substring("conversion-".length())));
                    assertThat(row.getObject(1, UUID.class)).isEqualTo(sale.owner().campaign());
                    assertThat(row.getObject(2, LocalDate.class)).isEqualTo(LocalDate.ofInstant(sale.at(), clock.getZone()));
                    assertThat(row.getLong(6)).isEqualTo(sale.gross());
                    assertThat(remaining.remove(event + ":" + row.getString(4) + ":" + row.getString(5))).isTrue();
                }, start, end);
        assertThat(remaining).isEmpty();
    }

    private void writeSnapshots(int run, String variant, Map<Key, Totals> values) throws IOException {
        StringBuilder rows = new StringBuilder();
        values.forEach((key, totals) -> rows.append(run).append(',').append(variant).append(',').append(key.day())
                .append(',').append(key.campaign()).append(',').append(totals.net()).append(',')
                .append(totals.count()).append('\n'));
        if (!rows.isEmpty()) csv("snapshots", rows.toString().stripTrailing());
    }

    private long stat(String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM pg_stat_database WHERE datname = current_database()",
                Long.class);
    }

    private long bytes(String table) {
        return jdbc.queryForObject("SELECT pg_total_relation_size(?::regclass)", Long.class, table);
    }

    private String snapshot() {
        return jdbc.queryForObject("SELECT pg_current_snapshot()::text", String.class);
    }

    private static long elapsed(long begin) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
    }

    private void csv(String name, String row) throws IOException {
        Files.writeString(output.resolve(name + ".csv"), row + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private record Key(UUID campaign, LocalDate day) {
    }

    private record Totals(long net, long count) {
    }

    private record Input(Map<Key, Totals> totals, Map<UUID, Sale> sales) {
    }
}
