package com.atlas.payment;

import static com.atlas.payment.PaymentDrainNode.check;
import static com.atlas.payment.PaymentDrainNode.fingerprint;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

/** EXP-222: 승인 대역은 부모 한 곳, 앱과 복구 작업은 공유 DB에 연결한 독립 프로세스에서 실행한다. */
@EnabledIfEnvironmentVariable(named = "DRAIN_PROTOCOL_IT", matches = "true")
class PaymentDrainProcessIntegrationTest extends PayPalIntegrationTestSupport {
    private static final List<String> CELLS = List.of("P0", "P1a", "P1b", "P2", "P3a", "P3b",
            "P4", "P5a", "P5b", "P6", "P7a", "P7b", "P8a", "P8b", "P9");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CANARY = "/api/products";
    private final ConcurrentLinkedQueue<Map<String, Object>> trace = new ConcurrentLinkedQueue<>();
    private final List<Fixture> offered = new ArrayList<>();
    private long started;
    private JdbcTemplate db;
    private DrainScenarioDispatcher dispatcher;

    private record Fixture(UUID checkout, UUID attempt, String jwt, String sku, String order, long amount) {
        String path() { return "/api/checkouts/" + checkout; }
        String callback() { return path() + "/payment/return?token=" + order; }
    }

    @Test
    void processHandoffPreservesPaymentEffectsAndAccountsForTheClientResponse() throws Exception {
        var env = System.getenv();
        check("1337".equals(env.getOrDefault("DRAIN_SEED", "1337")), "unregistered seed");
        int pairs = Integer.parseInt(env.getOrDefault("DRAIN_PAIRS", "3"));
        check(pairs >= 1 && pairs <= 10, "pairs");
        var cells = List.of(env.getOrDefault("DRAIN_CELLS", String.join(",", CELLS)).split(",", -1));
        check(CELLS.containsAll(cells) && cells.stream().distinct().count() == cells.size(), "cells");
        check("A,B1".equals(env.getOrDefault("DRAIN_ARMS", "A,B1")), "arms");
        Path root = Path.of("..", ".local", "out", "issue-1337").toAbsolutePath().normalize();
        Path out = Path.of(env.getOrDefault("DRAIN_OUT", root.resolve(UUID.randomUUID().toString()).toString()))
                .toAbsolutePath().normalize().resolve("P");
        check(out.startsWith(root), "out");
        Files.createDirectories(out);
        check(out.toRealPath().startsWith(root.toRealPath()), "escaped output");
        String tag = env.getOrDefault("DRAIN_GUARD_TAG", "");
        check(tag.matches("drain1337[a-f0-9]{12}"), "use load-tests/rolling-drain/run.sh --mode protocol");
        guard(tag);
        var original = PAYPAL.getDispatcher();
        dispatcher = new DrainScenarioDispatcher(original);
        PAYPAL.setDispatcher(dispatcher);
        try (var database = new DrainDatabase(tag)) {
            for (String cell : cells) {
                for (int pair = 1; pair <= pairs; pair++) {
                    List<String> arms = cell.equals("P3b") ? List.of("mutation", "guarded")
                            : pair % 2 == 1 ? List.of("A", "B1") : List.of("B1", "A");
                    for (String arm : arms) {
                        guard(tag);
                        runCell(out, cell, pair, arm, database.next());
                    }
                }
            }
        } finally {
            PAYPAL.setDispatcher(original);
        }
    }

    private static void guard(String tag) throws Exception {
        var guard = new ProcessBuilder(System.getenv("ATLAS_MEASURE_LOCK"), "guard", tag).inheritIO();
        for (String override : List.of("ATLAS_MEASURE_NO_DOCKER", "ATLAS_MEASURE_PREFIX",
                "ATLAS_GUARD_PATTERN", "ATLAS_GUARD_FAKE_CONTAINERS", "DOCKER_CONTEXT")) {
            guard.environment().remove(override);
        }
        check(guard.start().waitFor() == 0, "guard");
    }

    private void runCell(Path out, String cell, int pair, String arm, DrainDatabase.Endpoint database)
            throws Exception {
        resetPayPalStubState();
        trace.clear();
        offered.clear();
        started = System.nanoTime();
        boolean manual = !List.of("P0", "P1a", "P1b", "P2", "P6", "P9").contains(cell);
        boolean excludeFirst = !arm.equals("A");
        boolean complete = false;
        byte[] keyBytes = new byte[32];
        new SecureRandom().nextBytes(keyBytes);
        String key = Base64.getEncoder().encodeToString(keyBytes);
        String name = cell + "-" + pair + "-" + arm;
        String paypal = PAYPAL.url("/").toString();
        String fx = ECOS.url("/").toString();
        System.out.println("EXP-222 " + name);
        event("START " + name + " " + Instant.now());
        dispatcher.arm(cell.equals("P1b") ? 12000 : cell.equals("P1a") ? 2000 : 50);
        db = database.jdbc();
        try {
            try (var router = new DrainTestRouter(this::event);
                 var a = new DrainChild("A", database, key, paypal, fx, manual, this::event);
                 var b = new DrainChild("B", database, key, paypal, fx, manual, this::event)) {
                check(a.ready(router, CANARY) && b.ready(router, CANARY), "initial readiness");
                event("PORTS " + a.http + " " + b.http);
                router.switchTo(a.http);
                var f = submit(a, router);
                switch (cell) {
                    case "P0", "P1a", "P1b", "P2" -> inFlight(a, b, router, f, cell, excludeFirst);
                    case "P3a", "P3b" -> batch(a, b, router, f, cell, arm);
                    case "P4" -> lease(a, b, f);
                    case "P5a", "P5b" -> apply(a, b, router, f, cell.endsWith("b"), excludeFirst);
                    case "P6" -> duplicate(a, b, router, f);
                    case "P7a", "P7b" -> expiry(a, b, f, cell.endsWith("b"));
                    case "P8a", "P8b" -> abandoned(a, b, router, f, cell.endsWith("b"), excludeFirst);
                    case "P9" -> {
                        check(router.ready(b.management, "/actuator/health/readiness"), "management");
                        check(!b.ready(router, "/api/missing"), "business failure not detected");
                        event("ABORT replacement");
                        check(a.ready(router, CANARY) && read(router, f, true).equals("PAYMENT_PENDING"), "old lost");
                    }
                    default -> throw new IllegalArgumentException("cell");
                }
                for (Fixture fixture : offered) snapshot(fixture);
                check(db.queryForObject("SELECT COUNT(*) FROM buyer_checkout", Integer.class) == offered.size(),
                        "unaccounted checkouts");
                check(!a.has("INVALID") && !b.has("INVALID"), "barrier invalid");
            }
            complete = true;
        } finally {
            event("CALLS get=" + calls("GET /v2/checkout/orders/", "") + " authorize=" + calls("POST ", "/authorize")
                    + " capture=" + calls("POST ", "/capture") + " void=" + calls("POST ", "/void"));
            var document = Map.of("kind", "P", "cell", cell, "pair", pair, "arm", arm, "seed", 1337,
                    "passed", complete, "offered", offered.size(), "effects", captureIdsByAuthorization().size(),
                    "events", trace);
            Files.writeString(out.resolve(name + ".json"), JSON.writeValueAsString(document),
                    StandardOpenOption.CREATE_NEW);
        }
    }

    private void event(String message) {
        trace.add(Map.of("ns", System.nanoTime() - started, "event", message));
    }

    private static int calls(String prefix, String suffix) {
        return providerCalls().entrySet().stream()
                .filter(e -> e.getKey().startsWith(prefix) && e.getKey().endsWith(suffix))
                .mapToInt(Map.Entry::getValue).sum();
    }

    private Fixture submit(DrainChild child, DrainTestRouter router) throws Exception {
        var data = child.command("fixture").split(" ");
        UUID checkout = UUID.fromString(data[0]);
        var response = router.call("/api/checkouts/" + checkout + "/payment", data[1], true, false);
        check(response.status() == 200 && JSON.readTree(response.body()).path("state").asString().equals("PAYMENT_PENDING"),
                "submit " + response.status());
        var attempt = db.queryForMap("""
                SELECT attempt_id, provider_order_id, provider_amount_minor, provider_currency FROM payment_attempt
                WHERE checkout_id = ? AND total_won = 10000 AND state = 'AUTHORIZATION_PENDING'
                """, checkout);
        var f = new Fixture(checkout, (UUID) attempt.get("attempt_id"), data[1], data[2],
                (String) attempt.get("provider_order_id"), (long) attempt.get("provider_amount_minor"));
        check(f.amount > 0 && "USD".equals(attempt.get("provider_currency")), "original FX");
        offered.add(f);
        snapshot(f);
        return f;
    }

    private String read(DrainTestRouter router, Fixture f, boolean fresh) throws IOException {
        var reply = router.call(f.path(), f.jwt, false, fresh);
        check(reply.status() == 200, "query " + reply.status());
        return JSON.readTree(reply.body()).path("state").asString();
    }

    private void inFlight(DrainChild a, DrainChild b, DrainTestRouter router, Fixture f, String cell,
            boolean excludeFirst) throws Exception {
        boolean capture = cell.equals("P2");
        if (capture) disconnectNextCaptureResponse();
        if (cell.equals("P1b")) queueOrderAuthorizationStatus("CREATED");
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var callback = pool.submit(() -> router.call(f.callback(), f.jwt, false, false));
            dispatcher.awaitEffect(capture);
            event("EFFECT " + (capture ? "capture" : "authorize"));
            stop(a, b, router, excludeFirst, false);
            long restored = System.nanoTime();
            var response = callback.get(55, TimeUnit.SECONDS);
            event("CLIENT " + response.status());
            snapshot(f);
            String state = read(router, f, false);
            event("CANARY first " + state);
            Thread.sleep(3000);
            event("CANARY second " + read(router, f, true));
            check(System.nanoTime() - restored <= TimeUnit.SECONDS.toNanos(60), "canary timeout");
            while (!"PAID".equals(state(f)) && System.nanoTime() - restored < TimeUnit.SECONDS.toNanos(160)) {
                Thread.sleep(250);
            }
            paid(f);
            check(read(router, f, true).equals("PAID"), "not visible on survivor");
            check(response.status() == 200, "callback " + response.status());
            if (cell.equals("P0") || cell.equals("P1a")) {
                check(JSON.readTree(response.body()).path("state").asString().equals("PAID"), "lost paid response");
            }
        }
    }

    private void stop(DrainChild a, DrainChild b, DrainTestRouter router, boolean excludeFirst, boolean kill)
            throws InterruptedException {
        if (excludeFirst) router.switchTo(b.http);
        a.stop(kill);
        if (!excludeFirst) router.switchTo(b.http);
        event("RESTORE");
    }

    private void batch(DrainChild a, DrainChild b, DrainTestRouter router, Fixture first, String cell, String arm)
            throws Exception {
        Fixture second = submit(a, router);
        check(db.update("""
                UPDATE payment_recovery_job SET available_at = CURRENT_TIMESTAMP + INTERVAL '5 minutes'
                WHERE payment_attempt_id IN (?, ?) AND status = 'PENDING'
                """, first.attempt, second.attempt) == 2, "park");
        boolean controlled = cell.equals("P3b");
        boolean mutation = arm.equals("mutation");
        if (controlled) b.command("batch survivor");
        try {
            if (controlled) b.await("BLOCKED 0");
            due(first);
            a.command("batch " + (controlled ? arm : "baseline"));
            try {
                a.await("BLOCKED 1");
                a.await("CLAIM 0 " + fingerprint(first.attempt));
                check(job(first).equals("WAITING_FOR_BUYER"), "first job");
                due(second);
                if (!arm.equals("A")) router.switchTo(b.http);
                if (controlled) {
                    a.command("stop");
                    event("CLAIM_STOP");
                } else {
                    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                        var survivor = pool.submit(() -> b.command("poll"));
                        a.stop(false);
                        survivor.get(45, TimeUnit.SECONDS);
                    }
                }
            } finally {
                if (controlled) a.command("release");
            }
            a.await("DONE");
            if (controlled) {
                boolean postStop = a.has("CLAIM 1 " + fingerprint(second.attempt));
                check(postStop == mutation, "positive control or guard invalid");
                if (mutation) event("VIOLATION post-stop-claim");
                else a.await("SKIPPED 1");
            }
        } finally {
            if (controlled) b.command("release");
        }
        if (controlled) {
            b.await("DONE");
            if (!mutation) b.await("CLAIM 0 " + fingerprint(second.attempt));
        } else {
            if (arm.equals("A")) router.switchTo(b.http);
            event("BATCH_OWNER " + (a.has("CLAIM 1 ") ? "A" : "B"));
        }
        check(job(second).equals("WAITING_FOR_BUYER"), "second job");
        check(captureRequestCount() == 0, "automatic capture");
    }

    private void due(Fixture f) {
        check(db.update("""
                UPDATE payment_recovery_job SET available_at = CURRENT_TIMESTAMP WHERE payment_attempt_id = ?
                AND lease_token IS NULL AND status = 'PENDING'
                """, f.attempt) == 1, "make due");
        check(Boolean.TRUE.equals(db.queryForObject("""
                SELECT status = 'PENDING' AND available_at <= CURRENT_TIMESTAMP AND lease_token IS NULL
                  AND attempt_count < 202 AND retry_window_started_at > CURRENT_TIMESTAMP - INTERVAL '24 hours'
                FROM payment_recovery_job WHERE payment_attempt_id = ?
                """, Boolean.class, f.attempt)), "not due");
        snapshot(f);
    }

    private void lease(DrainChild a, DrainChild b, Fixture f) throws Exception {
        due(f);
        String first = a.command("claim");
        check(b.command("lease " + f.attempt).equals("boundary"), "lease boundary");
        event("LEASE_BOUNDARY before equal after");
        expireLease(f, 0);
        String next = b.command("claim");
        check(!first.equals(next) && fingerprint(owner(f)).equals(next), "no lease handoff");
        check(a.command("stale").equals("fenced") && fingerprint(owner(f)).equals(next), "stale update");
        event("FENCED " + first + " " + next);
        expireLease(f, 1);
        b.command("poll");
        check(job(f).equals("WAITING_FOR_BUYER"), "lost after handoff");
    }

    private UUID owner(Fixture f) {
        return db.queryForObject("SELECT lease_token FROM payment_recovery_job WHERE payment_attempt_id = ?",
                UUID.class, f.attempt);
    }

    private void expireLease(Fixture f, int abandoned) {
        check(db.update("""
                UPDATE payment_recovery_job SET lease_until = CURRENT_TIMESTAMP - INTERVAL '1 second',
                  abandoned_claim_count = ?
                WHERE payment_attempt_id = ? AND lease_token IS NOT NULL AND status = 'PENDING'
                """, abandoned, f.attempt) == 1, "active lease");
    }

    private void apply(DrainChild a, DrainChild b, DrainTestRouter router, Fixture f, boolean rollback,
            boolean excludeFirst) throws Exception {
        check(a.command("capture " + f.checkout).equals("CAPTURED"), "capture");
        if (rollback) check(a.command("rollback " + f.checkout).equals("rolled_back"), "rollback");
        snapshot(f);
        check(state(f).equals("PAYMENT_PENDING") && job(f).equals("PENDING") && journalCount(f) == 0,
                "partial application");
        check("APPLY".equals(db.queryForObject("""
                SELECT work_stage FROM payment_recovery_job WHERE payment_attempt_id = ?
                """, String.class, f.attempt)), "missing durable intent");
        inventory(f, 0, 1, 0);
        stop(a, b, router, excludeFirst, true);
        due(f);
        pollUntilDone(b, f);
        paid(f);
        check(captureRequestCount() == 1, "recapture during apply");
    }

    private void duplicate(DrainChild a, DrainChild b, DrainTestRouter router, Fixture f) throws Exception {
        try (var second = new DrainTestRouter(this::event);
             var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            router.switchTo(a.http);
            second.switchTo(b.http);
            var release = new CountDownLatch(1);
            var callbacks = List.of(router, second).stream().map(r -> pool.submit(() -> {
                release.await();
                return r.call(f.callback(), f.jwt, false, false);
            })).toList();
            release.countDown();
            for (var callback : callbacks) {
                var response = callback.get(55, TimeUnit.SECONDS);
                event("CALLBACK " + response.status());
                check(response.status() == 200 || response.status() == 409, "unexpected callback");
            }
            check(second.call(f.callback(), f.jwt, false, true).status() == 200, "late callback");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(160);
            while (!state(f).equals("PAID") && System.nanoTime() < deadline) Thread.sleep(250);
            paid(f);
            check(read(router, f, false).equals("PAID") && read(second, f, true).equals("PAID"), "paid regression");
        }
    }

    private void expiry(DrainChild a, DrainChild b, Fixture f, boolean approved) throws Exception {
        due(f);
        a.command("poll");
        check(job(f).equals("WAITING_FOR_BUYER") && authorizationOrderIds().isEmpty(), "premature approval");
        check(b.command("expire " + f.attempt).equals("checked"), "approval boundary");
        event("EXPIRY before equal after");
        db.update("UPDATE payment_attempt SET approval_expires_at = CURRENT_TIMESTAMP - INTERVAL '1 second' "
                + "WHERE attempt_id = ?", f.attempt);
        queueOrderStatus(approved ? "APPROVED" : "PAYER_ACTION_REQUIRED");
        if (approved) queueOrderAuthorizationStatus("CREATED");
        pollUntilDone(b, f);
        if (approved) {
            paid(f);
        } else {
            check(state(f).equals("FAILED") && journalCount(f) == 0 && captureRequestCount() == 0,
                    "unapproved checkout");
            check("VOIDED".equals(db.queryForObject("SELECT state FROM payment_attempt WHERE attempt_id = ?",
                    String.class, f.attempt)), "authorization");
            inventory(f, 1, 0, 0);
        }
    }

    private void abandoned(DrainChild a, DrainChild b, DrainTestRouter router, Fixture f, boolean exhausted,
            boolean excludeFirst) throws Exception {
        due(f);
        String previous = a.command("claim");
        check(a.command("rollback-result").equals("rolled_back") && fingerprint(owner(f)).equals(previous),
                "result rollback");
        stop(a, b, router, excludeFirst, true);
        expireLease(f, exhausted ? 7 : 0);
        b.command("poll");
        if (exhausted) {
            check(job(f).equals("NEEDS_REVIEW") && "ABANDONED_CLAIMS".equals(db.queryForObject("""
                    SELECT last_error_code FROM payment_recovery_job WHERE payment_attempt_id = ?
                    """, String.class, f.attempt)), "review");
        } else {
            check(job(f).equals("WAITING_FOR_BUYER"), "abandoned claim not recovered");
        }
        check(owner(f) == null && captureRequestCount() == 0, "orphan");
    }

    private void pollUntilDone(DrainChild b, Fixture f) throws Exception {
        for (int i = 0; i < 8 && !job(f).equals("COMPLETED"); i++) b.command("poll");
        check("COMPLETED".equals(job(f)), "not completed");
    }

    private String job(Fixture f) {
        return db.queryForObject("SELECT status FROM payment_recovery_job WHERE payment_attempt_id = ?",
                String.class, f.attempt);
    }

    private String state(Fixture f) {
        return db.queryForObject("SELECT state FROM buyer_checkout WHERE checkout_id = ?", String.class, f.checkout);
    }

    private int journalCount(Fixture f) {
        return db.queryForObject("""
                SELECT COUNT(*) FROM settlement_journal WHERE checkout_id = ?
                AND source_order_id IS NULL AND source_refund_id IS NULL
                """, Integer.class, f.checkout);
    }

    private void snapshot(Fixture f) {
        var snapshot = db.queryForMap("""
                SELECT clock_timestamp() AS observed, c.state AS checkout, p.state AS payment, p.provider_call_claim_until, j.status,
                       j.work_stage, j.available_at, j.lease_until, j.attempt_count,
                       j.abandoned_claim_count, j.last_error_code
                FROM buyer_checkout c JOIN payment_attempt p USING (checkout_id)
                JOIN payment_recovery_job j ON j.payment_attempt_id = p.attempt_id
                WHERE c.checkout_id = ? AND p.attempt_id = ?
                """, f.checkout, f.attempt);
        event("SNAPSHOT " + fingerprint(f.checkout) + " " + fingerprint(f.attempt) + " " + snapshot);
    }

    private void inventory(Fixture f, int available, int reserved, int claimed) {
        check(Boolean.TRUE.equals(db.queryForObject("""
                SELECT initial_capacity = 1 AND available + reserved + claimed = 1
                  AND available = ? AND reserved = ? AND claimed = ?
                FROM inventory_pool WHERE sku_id = ?
                """, Boolean.class, available, reserved, claimed, f.sku)), "stock");
    }

    private void paid(Fixture f) {
        check(state(f).equals("PAID") && "PAID".equals(db.queryForObject(
                "SELECT state FROM purchase_order WHERE checkout_id = ?", String.class, f.checkout)), "owner");
        String capture = db.queryForObject("""
                SELECT provider_capture_id FROM payment_attempt WHERE checkout_id = ? AND state = 'CAPTURED'
                AND provider_amount_minor = ? AND provider_currency = 'USD' AND total_won = 10000
                """, String.class, f.checkout, f.amount);
        var effects = captureIdsByAuthorization();
        check(effects.size() == 1 && effects.containsValue(capture)
                && f.order.equals(authorizationOrderIds().get(effects.keySet().iterator().next())), "capture effect");
        check(journalCount(f) == 1 && Boolean.TRUE.equals(db.queryForObject("""
                SELECT j.gross_amount_won = 10000 AND SUM(e.amount_won) FILTER (WHERE e.entry_side='DEBIT') = 10000
                   AND SUM(e.amount_won) FILTER (WHERE e.entry_side='CREDIT') = 10000
                FROM settlement_journal j JOIN settlement_entry e USING (journal_id)
                WHERE j.checkout_id = ? AND j.source_order_id IS NULL AND j.source_refund_id IS NULL
                GROUP BY j.journal_id, j.gross_amount_won
                """, Boolean.class, f.checkout)), "unbalanced journal");
        inventory(f, 0, 0, 1);
        event("PAID " + fingerprint(f.checkout) + " " + f.amount + " USD 10000 KRW");
    }
}
