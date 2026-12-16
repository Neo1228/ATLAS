package com.atlas.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.payment.ApprovalScenarioDispatcher.Effects;
import com.atlas.payment.ApprovalScenarioDispatcher.Fault;
import com.atlas.payment.ApprovalScenarioDispatcher.Trial;
import com.atlas.support.SharedPostgresContainer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import tools.jackson.databind.json.JsonMapper;

/** 로컬 계약 시험이다. 측정 단위는 요청 개수가 아니라 독립된 승인 대상이다. */
class ApprovalReentryProcessIntegrationTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String FINAL_STATE = """
            SELECT a.state AS payment, c.state AS checkout, o.state AS ordered, r.status AS stock,
                   j.status AS job, j.work_stage AS stage, a.provider_call_claim_token IS NOT NULL AS claimed,
                   a.provider_authorization_id AS authorization, a.provider_capture_id AS capture,
                   a.provider_amount_minor AS minor, a.provider_currency AS currency,
                   a.total_won AS won, o.coupon_discount_won AS coupon,
                   (SELECT count(*) FROM settlement_journal WHERE source_attempt_id = a.attempt_id) AS entries,
                   (SELECT coalesce(sum(gross_amount_won),0) FROM settlement_journal
                     WHERE source_attempt_id = a.attempt_id) AS posted
            FROM payment_attempt a
            JOIN buyer_checkout c ON c.checkout_id = a.checkout_id
            JOIN purchase_order o ON o.checkout_id = c.checkout_id
            LEFT JOIN inventory_reservation r ON r.order_id = o.order_id
            JOIN payment_recovery_job j ON j.payment_attempt_id = a.attempt_id
            WHERE a.attempt_id = ?
            """;
    private final ApprovalScenarioDispatcher fixture = new ApprovalScenarioDispatcher();
    private final Map<String, Object> manifest = new LinkedHashMap<>();
    private final List<Long> pids = new ArrayList<>();
    private final List<String> effects = new ArrayList<>(List.of(
            "sample,group,lookup,authorizeCalls,authorizeEffects,captureCalls,captureEffects,voidCalls,violations"));
    private final List<String> states = new ArrayList<>(List.of(
            "sample,group,requests,reached,overlap,firstUs,bothUs,settledUs,payment,checkout,ordered,stock,job,entries,posted"));
    private final List<String> recovery = new ArrayList<>(List.of(
            "sample,fault,clock,phase,elapsedUs,job,stage,claimed,payment"));
    private final List<String> metrics = new ArrayList<>(List.of(
            "sample,node,threads,gcMs,poolAcquisitions,poolTotalWaitUs"));
    private final List<Integer> expected = new ArrayList<>();
    private final String variant = System.getenv().getOrDefault("ATLAS_AUTH_1342_VARIANT", "B");
    private final String mode = System.getenv().getOrDefault("ATLAS_AUTH_1342_MODE", "normal");
    private final boolean observe = "1".equals(System.getenv("ATLAS_AUTH_1342_OBSERVE"));
    private JdbcTemplate jdbc;
    private HttpClient http;

    @Test
    void fixtureKeepsUnaggregatedCallsAndRejectsMissingChangedAndDifferentKeys() {
        Effects ledger = new Effects();
        assertThat(ledger.calls("authorize")).isZero();
        for (String key : new String[] {"k", "k", "other", null}) {
            ledger.received("authorize");
            assertThat(ledger.apply("authorize", "k", key, "{}")).isEqualTo("k".equals(key));
        }
        ledger.received("authorize");
        assertThat(ledger.apply("authorize", "k", "k", "changed")).isFalse();
        assertThat(ledger.calls("authorize")).isEqualTo(5);
        assertThat(ledger.count("authorize")).isEqualTo(1);
        assertThat(ledger.requestKeys("authorize")).isEqualTo(2);
        assertThat(ledger.violations()).isEqualTo(3);
        assertThat(ledger.count("capture")).isZero();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "ATLAS_AUTH_1342_OUT", matches = ".+")
    void independentNodesObserveExactlyOneBusinessEffectPerExpectedAttempt() throws Exception {
        assertThat(Runtime.version().feature()).isEqualTo(25);
        assertThat(variant).isIn("A", "B");
        assertThat(mode).isIn("normal", "supplement", "fault", "contract", "fault-smoke");
        boolean fault = mode.startsWith("fault");
        if (fault || mode.equals("contract")) assertThat(variant).isEqualTo("B");
        if (observe) assertThat(mode).isEqualTo("contract");
        Path root = Path.of(ApprovalNodeProcess.property("root")).toRealPath();
        Path output = Path.of(System.getenv("ATLAS_AUTH_1342_OUT")).toRealPath();
        if (!output.startsWith(root.resolve(".local/out/issue-1342"))) throw new IOException("Unsafe trial output");
        try (var contents = Files.list(output)) {
            if (contents.findAny().isPresent()) throw new IOException("Use a fresh evidence directory");
        }
        initializeManifest(root);
        try (var server = new MockWebServer(); var db = SharedPostgresContainer.create().withDatabaseName("auth1342");
                var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
                        .proxy(HttpClient.Builder.NO_PROXY).build()) {
            server.setDispatcher(fixture);
            server.start(InetAddress.getByName("127.0.0.1"), 0);
            db.start();
            http = client;
            try (var connection = DriverManager.getConnection(db.getJdbcUrl(), db.getUsername(), db.getPassword())) {
                jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
                jdbc.setQueryTimeout(5);
                if (fault) disruptions(db, server.getPort());
                else comparison(db, server.getPort(), output);
                assertThat(fixture.violations()).isZero();
                int expectedSize = switch (mode) {
                    case "contract" -> 22;
                    case "fault-smoke" -> 5;
                    case "fault" -> 51;
                    default -> 117;
                };
                assertThat(expected).doesNotHaveDuplicates().hasSize(expectedSize);
                assertThat(effects).hasSize(expected.size() + 1);
                assertThat(states).hasSize(expected.size() + 1);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_attempt", Integer.class))
                        .isEqualTo(expected.size());
                assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_journal WHERE source_attempt_id IS NOT NULL",
                        Integer.class)).isEqualTo(expected.size());
                manifest.put("complete", true);
            }
        } catch (Exception | AssertionError failure) {
            manifest.put("complete", false);
            throw failure;
        } finally {
            manifest.put("unexpected", fixture.violations());
            manifest.put("ended", Instant.now().toString());
            save(output, "requests.ndjson", fixture.events().stream().map(JSON::writeValueAsString).toList());
            save(output, "effects.csv", effects);
            save(output, "states.csv", states);
            save(output, "recovery.csv", recovery);
            save(output, "resources.csv", metrics);
            save(output, "manifest.json", List.of(JSON.writeValueAsString(manifest)));
        }
    }

    private void comparison(SharedPostgresContainer db, int port, Path output) throws Exception {
        int offset = mode.equals("supplement") ? 100 : 0;
        boolean contract = mode.equals("contract");
        try (var a = node("left", db, port, false); var b = node("right", db, port, false)) {
            assertThat(a.pid()).isNotEqualTo(b.pid());
            if (observe) {
                save(output, "targets.json", List.of(JSON.writeValueAsString(List.of(
                        Map.of("targets", List.of(a.scrapeTarget()), "labels", Map.of("node", "left")),
                        Map.of("targets", List.of(b.scrapeTarget()), "labels", Map.of("node", "right"))))));
            }
            for (int i = 0; i < (contract ? 3 : 10); i++) race(500 + i, "warmup", a, b, 2);
            if (observe) awaitScrape(output.resolve("first-scrape.ok"));
            for (int i = 1; i <= (contract ? 12 : 100); i++) {
                boolean reverse = ((1342 + i) & 1) == 1;
                race(offset + i, "pair", reverse ? b : a, reverse ? a : b, 2);
            }
            race(600, "single", a, a, 1);
            int sequence = 601;
            for (int requests : List.of(2, 8, 20)) {
                race(sequence++, "same", a, a, requests);
                race(sequence++, "split", a, b, requests);
            }
            if (observe) {
                save(output, "last-count.txt", List.of(Integer.toString(expected.size())));
                awaitScrape(output.resolve("last-scrape.ok"));
            }
        }
    }

    private static void awaitScrape(Path signal) throws IOException, InterruptedException {
        long began = System.nanoTime();
        while (!Files.isRegularFile(signal)) {
            if (System.nanoTime() - began >= TimeUnit.SECONDS.toNanos(30)) {
                throw new IOException("Local observer did not confirm samples");
            }
            Thread.sleep(200);
        }
    }

    private void race(int sequence, String group, ApprovalNodeProcess a, ApprovalNodeProcess b, int count)
            throws Exception {
        Trial trial = seed(a, sequence, Fault.NONE);
        CountDownLatch ready = new CountDownLatch(count);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Reply>> calls = new ArrayList<>();
        long began;
        long first = Long.MAX_VALUE;
        long last = Long.MIN_VALUE;
        long settled;
        int reached = 0;
        boolean overlap = a.pid() != b.pid();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < count; i++) {
                ApprovalNodeProcess target = i % 2 == 0 ? a : b;
                int index = i;
                calls.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Missing start gate");
                    return callback(target, trial, index);
                }));
            }
            try {
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            } finally {
                began = System.nanoTime();
                start.countDown();
            }
            settled = awaitSettlement(trial, began, Duration.ofSeconds(5), null);
            for (int i = 0; i < count; i++) {
                ApprovalNodeProcess target = i % 2 == 0 ? a : b;
                Reply reply = calls.get(i).get(15, TimeUnit.SECONDS);
                assertThat(reply.status()).isEqualTo(200);
                assertThat(reply.payment()).isIn("AUTHORIZATION_PENDING", "AUTHORIZED", "CAPTURE_PENDING", "CAPTURED");
                first = Math.min(first, reply.finished());
                last = Math.max(last, reply.finished());
                long entry = target.entry(sequence + ":" + i);
                if (entry != Long.MAX_VALUE) reached++;
                overlap &= entry < trial.firstAuthorizeEnd.get();
            }
        }
        record(trial, group, count, reached, overlap, first - began, last - began, settled);
        assertThat(reached).isEqualTo(count);
        if (variant.equals("B")) assertThat(trial.book.calls("authorize")).isEqualTo(1);
        if (sequence % 10 == 0 || count > 2) {
            sampleResources(a, sequence);
            if (a != b) sampleResources(b, sequence);
        }
        if (group.equals("single")) replay(trial, b);
    }

    private void disruptions(SharedPostgresContainer db, int port) throws Exception {
        int sequence = 1000;
        try (var b = node("recovery", db, port, true)) {
            for (Fault fault : List.of(Fault.BEFORE_AUTHORIZE, Fault.AFTER_AUTHORIZE, Fault.AFTER_CAPTURE,
                    Fault.DISCONNECT, Fault.HIDE_ONCE)) {
                for (int repeat = 0; repeat < (mode.equals("fault-smoke") ? 1 : 10); repeat++) {
                    disruption(db, port, b, sequence++, fault, false);
                }
            }
            if (mode.equals("fault")) disruption(db, port, b, sequence, Fault.AFTER_AUTHORIZE, true);
        }
    }

    private void disruption(SharedPostgresContainer db, int port, ApprovalNodeProcess b, int sequence,
            Fault fault, boolean realTime) throws Exception {
        Trial trial;
        long began;
        try (var a = node("victim", db, port, false)) {
            assertThat(a.pid()).isNotEqualTo(b.pid());
            trial = seed(a, sequence, fault);
            began = System.nanoTime();
            if (fault == Fault.AFTER_CAPTURE) {
                assertThat(a.command("CAPTURE " + trial.owner)).isEqualTo("CAPTURE CAPTURED");
                assertThat(state(trial)).containsEntry("stage", "APPLY").containsEntry("job", "PENDING");
                a.interruptTrial();
            } else if (fault == Fault.DISCONNECT || fault == Fault.HIDE_ONCE) {
                assertThat(callback(a, trial, 0).payment()).isEqualTo("UNKNOWN");
                assertThat(state(trial)).containsEntry("stock", "RESERVED").containsEntry("entries", 0L);
            } else {
                try (var executor = Executors.newSingleThreadExecutor()) {
                    Future<Reply> inFlight = executor.submit(() -> callback(a, trial, 0));
                    try {
                        assertThat(trial.stopped.await(10, TimeUnit.SECONDS)).isTrue();
                        assertThat(state(trial)).containsEntry("claimed", true).containsEntry("stock", "RESERVED");
                        assertThat(trial.book.count("authorize")).isEqualTo(fault == Fault.AFTER_AUTHORIZE ? 1 : 0);
                        a.interruptTrial();
                    } finally {
                        trial.resume.countDown();
                    }
                    assertThat(inFlight.get(15, TimeUnit.SECONDS).status()).isZero();
                }
            }
        }
        long recoveryStart = System.nanoTime();
        snapshot(trial, realTime, "before", began);
        if (realTime) {
            // 60초짜리 실제 DB 시계 작업 임차를 흉내 낸다. 호출 점유와 작업 임차 둘 다 앞당기지 않는다.
            assertThat(jdbc.update("""
                    UPDATE payment_recovery_job SET lease_token = ?, lease_until = clock_timestamp() + INTERVAL '60 seconds'
                    WHERE payment_attempt_id = ? AND status = 'PENDING'
                    """, UUID.randomUUID(), trial.attempt)).isEqualTo(1);
        } else {
            jdbc.update("""
                    UPDATE payment_attempt SET provider_call_claim_until = clock_timestamp() - INTERVAL '1 microsecond'
                    WHERE attempt_id = ? AND provider_call_claim_token IS NOT NULL
                    """, trial.attempt);
            jdbc.update("UPDATE payment_recovery_job SET available_at = clock_timestamp() WHERE payment_attempt_id = ?",
                    trial.attempt);
        }
        int lookups = trial.book.calls("lookup");
        long settled = awaitSettlement(trial, recoveryStart, Duration.ofSeconds(120), b);
        snapshot(trial, realTime, "settled", began);
        if (fault == Fault.AFTER_CAPTURE) assertThat(trial.book.calls("lookup")).isEqualTo(lookups);
        else assertThat(trial.book.calls("lookup")).isGreaterThan(lookups);
        if (realTime) assertThat(settled).isGreaterThanOrEqualTo(Duration.ofSeconds(60).toNanos());
        assertThat(trial.book.calls("authorize")).isEqualTo(fault == Fault.HIDE_ONCE ? 2 : 1);
        try (var restarted = node("restart", db, port, false)) {
            replay(trial, restarted);
            assertThat(b.command("POLL")).isEqualTo("POLLED");
            snapshot(trial, realTime, "replayed", began);
        }
        record(trial, fault.name(), 0, 0, false, -1, -1, settled);
    }

    private long awaitSettlement(Trial trial, long start, Duration timeout, ApprovalNodeProcess poller)
            throws Exception {
        long budget = timeout.toNanos();
        long nextPoll = start;
        while (System.nanoTime() - start < budget) {
            if (poller != null && System.nanoTime() >= nextPoll) {
                assertThat(poller.command("POLL")).isEqualTo("POLLED");
                nextPoll = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            }
            var values = state(trial);
            if (settled(trial, values)) {
                long elapsed = System.nanoTime() - start;
                assertThat(elapsed).isLessThanOrEqualTo(budget);
                return elapsed;
            }
            assertThat(values.get("stock")).isNotEqualTo("RELEASED");
            Thread.sleep(100);
        }
        // 미수렴은 하한과 마지막 상태를 보존하고 전체 실행을 실패시킨다.
        snapshot(trial, false, "timeout", start);
        throw new AssertionError("Unsettled approval sample " + trial.sequence);
    }

    private Map<String, Object> state(Trial trial) {
        return jdbc.queryForMap(FINAL_STATE, trial.attempt);
    }

    private static boolean settled(Trial trial, Map<String, Object> row) {
        return "CAPTURED".equals(row.get("payment")) && "PAID".equals(row.get("checkout"))
                && "PAID".equals(row.get("ordered")) && "CLAIMED".equals(row.get("stock"))
                && "COMPLETED".equals(row.get("job")) && Boolean.FALSE.equals(row.get("claimed"))
                && trial.authorization().equals(row.get("authorization")) && trial.capture().equals(row.get("capture"))
                && "USD".equals(row.get("currency")) && number(row, "minor") == 1291
                && number(row, "won") == 17_200 && number(row, "posted") == 17_200
                && number(row, "entries") == 1 && number(row, "coupon") == 0;
    }

    private static long number(Map<String, Object> row, String field) {
        return ((Number) row.get(field)).longValue();
    }

    private Trial seed(ApprovalNodeProcess node, int sequence, Fault fault) throws Exception {
        expected.add(sequence);
        Trial trial = fixture.begin(sequence, fault);
        String[] seed = node.command("SEED " + sequence).split(" ");
        if (seed.length != 4 || !"SEEDED".equals(seed[0])) throw new IllegalStateException("No approval fixture");
        trial.approve(UUID.fromString(seed[1]), UUID.fromString(seed[2]), seed[3]);
        return trial;
    }

    private ApprovalNodeProcess node(String role, SharedPostgresContainer db, int port, boolean poller)
            throws Exception {
        ApprovalNodeProcess node = new ApprovalNodeProcess(role, db, port, poller, fixture);
        pids.add(node.pid());
        return node;
    }

    private record Reply(int status, long finished, String payment) { }

    private Reply callback(ApprovalNodeProcess node, Trial trial, int index) throws InterruptedException {
        long start = System.nanoTime();
        int code = 0;
        String payment = "DISCONNECTED";
        try {
            var request = HttpRequest.newBuilder(node.endpoint(trial)).timeout(Duration.ofSeconds(15))
                    .header("X-Atlas-Trial", trial.sequence + ":" + index).GET().build();
            var response = http.send(request, BodyHandlers.ofString());
            code = response.statusCode();
            payment = code == 200 ? JSON.readTree(response.body()).path("paymentState").asString() : "HTTP_REJECTED";
        } catch (IOException unavailable) {
            code = 0;
        }
        long end = System.nanoTime();
        String safeState = Set.of("AUTHORIZATION_PENDING", "AUTHORIZED", "CAPTURE_PENDING", "CAPTURED",
                "UNKNOWN", "DISCONNECTED", "HTTP_REJECTED").contains(payment) ? payment : "OTHER";
        fixture.trace(trial.sequence, node.role(), "return:" + safeState, start, end, code);
        return new Reply(code, end, safeState);
    }

    private void replay(Trial trial, ApprovalNodeProcess node) throws Exception {
        int calls = trial.book.calls("lookup") + trial.book.calls("authorize") + trial.book.calls("capture");
        assertThat(callback(node, trial, 100).payment()).isEqualTo("CAPTURED");
        assertThat(trial.book.calls("lookup") + trial.book.calls("authorize") + trial.book.calls("capture"))
                .isEqualTo(calls);
        assertThat(settled(trial, state(trial))).isTrue();
    }

    private void record(Trial trial, String group, int count, int reached, boolean overlap, long first, long both,
            long elapsed) {
        var row = state(trial);
        var book = trial.book;
        effects.add(csv(trial.sequence, group, book.calls("lookup"), book.calls("authorize"), book.count("authorize"),
                book.calls("capture"), book.count("capture"), book.calls("void"), book.violations()));
        states.add(csv(trial.sequence, group, count, reached, overlap, micros(first), micros(both), micros(elapsed),
                row.get("payment"), row.get("checkout"), row.get("ordered"), row.get("stock"), row.get("job"),
                row.get("entries"), row.get("posted")));
        assertThat(settled(trial, row)).isTrue();
        assertThat(book.violations()).isZero();
        assertThat(book.count("create-order")).isEqualTo(1);
        assertThat(book.calls("lookup")).isPositive();
        assertThat(book.count("authorize")).isEqualTo(1);
        assertThat(book.calls("capture")).isEqualTo(1);
        assertThat(book.count("capture")).isEqualTo(1);
        assertThat(book.calls("void")).isZero();
    }

    private void snapshot(Trial trial, boolean real, String phase, long start) {
        var row = state(trial);
        recovery.add(csv(trial.sequence, trial.fault, real ? "actual" : "shifted", phase,
                micros(System.nanoTime() - start), row.get("job"), row.get("stage"), row.get("claimed"), row.get("payment")));
    }

    private void sampleResources(ApprovalNodeProcess node, int sequence) throws Exception {
        String[] row = node.command("METRICS").split(" ");
        assertThat(row).hasSize(5);
        metrics.add(csv(sequence, node.role(), row[1], row[2], row[3], row[4]));
    }

    private static long micros(long nanos) {
        return nanos < 0 ? -1 : TimeUnit.NANOSECONDS.toMicros(nanos);
    }

    private static String csv(Object... values) {
        StringBuilder row = new StringBuilder();
        for (Object value : values) {
            if (!row.isEmpty()) row.append(',');
            row.append(value);
        }
        return row.toString();
    }

    private void initializeManifest(Path root) throws Exception {
        manifest.put("complete", false);
        manifest.put("started", Instant.now().toString());
        manifest.put("variant", variant);
        manifest.put("mode", mode);
        manifest.put("seed", 1342);
        manifest.put("pids", pids);
        manifest.put("expected", expected);
        manifest.put("buildSha256", ApprovalReentryNode.fingerprint());
        manifest.put("runtime", Runtime.version().toString());
        manifest.put("host", System.getProperty("os.name") + "/" + System.getProperty("os.arch"));
        manifest.put("limits", Map.of("cpus", 2, "heapMiB", 768, "pool", 10, "authorizeMs",
                ApprovalScenarioDispatcher.AUTHORIZE_MS, "captureMs", ApprovalScenarioDispatcher.CAPTURE_MS,
                "warmup", mode.equals("contract") ? 3 : 10, "pollMs", 100,
                "manualRecovery", mode.startsWith("fault"), "loadShedding", "dry-run"));
        var process = new ProcessBuilder("git", "-C", root.toString(), "rev-parse", "HEAD").start();
        String head = process.inputReader(StandardCharsets.UTF_8).readLine();
        if (!process.waitFor(10, TimeUnit.SECONDS) || process.exitValue() != 0 || head == null
                || !head.matches("[0-9a-f]{40}")) throw new IOException("Missing trial revision");
        manifest.put("commit", head);
        var files = new LinkedHashMap<String, String>();
        for (String file : List.of("Atlas-application/build.gradle",
                "Atlas-payment/src/main/java/com/atlas/payment/service/impl/PaymentServiceImpl.java",
                "Atlas-payment/src/main/java/com/atlas/payment/provider/paypal/PayPalPaymentProvider.java",
                "Atlas-payment/src/main/java/com/atlas/payment/provider/paypal/PayPalRestClient.java",
                "Atlas-payment/src/main/java/com/atlas/payment/repository/PaymentRecoveryRepository.java",
                "Atlas-application/src/main/java/com/atlas/application/service/PaymentRecoveryScheduler.java",
                "Atlas-application/src/test/java/com/atlas/payment/ApprovalReentryNode.java",
                "Atlas-application/src/test/java/com/atlas/payment/ApprovalNodeProcess.java",
                "Atlas-application/src/test/java/com/atlas/payment/ApprovalScenarioDispatcher.java",
                "Atlas-application/src/test/java/com/atlas/payment/ApprovalReentryProcessIntegrationTest.java")) {
            byte[] source = Files.readAllBytes(root.resolve(file));
            files.put(file, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source)));
        }
        manifest.put("sources", files);
    }

    private static void save(Path directory, String name, List<String> lines) throws IOException {
        Files.write(directory.resolve(name), lines, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
    }
}
