package com.atlas.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.payment.FxHandoffFixture.Fault;
import com.atlas.payment.FxHandoffFixture.Gate;
import com.atlas.payment.FxHandoffFixture.Node;
import com.atlas.payment.FxHandoffFixture.Reply;
import com.atlas.payment.exception.PaymentException;
import com.atlas.payment.model.PaymentRefundState;
import com.atlas.payment.model.PaymentState;
import com.sun.management.OperatingSystemMXBean;
import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DataAccessException;
import tools.jackson.databind.ObjectMapper;

/** 전용 DB와 두 앱을 쓰는 EXP-229. 같은 시험 파일로 기준선의 반례도 기록한다. */
@EnabledIfEnvironmentVariable(named = "FX_HANDOFF", matches = "1")
class FxQuoteHandoffIntegrationTest extends PayPalIntegrationTestSupport {
    private static final BigDecimal WON = BigDecimal.valueOf(17_200);
    private static final long Q0 = 1_291;
    private static final long Q1 = 1_284;
    private final Map<String, Integer> totals = new LinkedHashMap<>();
    private final Map<String, Integer> violations = new LinkedHashMap<>();
    private final Map<UUID, Integer> keys = new HashMap<>();
    private FxHandoffFixture run;
    private String scenario;

    @Test
    void comparesExpiryAtReturnAndAtFirstPaymentSnapshot() throws Exception {
        requireBuyerApproval();
        try (var fixture = new FxHandoffFixture()) {
            run = fixture;
            run.start();
            normalHandoff();
            backoffAndExpiry();
            delayedFailure();
            for (boolean timeout : List.of(false, true)) lockedAttempt(timeout);
            delayedFlush();
            lostCommit();
            for (int id : List.of(1, 2)) {
                lateWrite(id, Reply.Q0);
                lateWrite(id, Reply.DOWN);
            }
            blockedSharedWrite();
            for (Fault fault : List.of(Fault.READ_DENIED, Fault.WRITE_DENIED, Fault.WRITE_ACK)) sharedFault(fault);
            for (int id : List.of(1, 2)) sameOrder(id);
            for (int offset : List.of(30, -30, 0)) restartChain(offset);
            emergencyMode();
            recoveryAndRefund();
            localHits();
            invalidInput();
            var result = new LinkedHashMap<String, Object>();
            result.put("arm", run.arm);
            result.put("seed", 20261216);
            result.put("counts", totals);
            result.put("violations", violations);
            result.put("status", violations.isEmpty() ? "pass" : "violation");
            run.decision(result);
            if (!run.arm.equals("base")) assertThat(violations).isEmpty();
        }
    }

    private void begin(String id) {
        scenario = id;
        run.scenario(id);
    }

    private void check(String claim, boolean ok) {
        totals.merge(claim, 1, Integer::sum);
        if (!ok) violations.merge(claim, 1, Integer::sum);
        run.event("assert", 0, "claim", claim, "ok", ok);
    }

    private Node cold(int id) {
        return run.restart(id, 0, "verified");
    }

    private void normalHandoff() {
        begin("F01");
        Node first = run.node(1);
        run.reply(Reply.Q0);
        int before = run.requests();
        for (int i = 0; i < 3; i++) {
            UUID order = first.order();
            first.orders().submitPayment(order);
            check("normal_fixed", cents(order) == Q0);
            check("normal_commit_observed", audit(order, run.fetched()) == 1);
        }
        check("normal_coalesced", run.requests() - before == 1);
        run.stop(1);
        run.seed(55, 0);
        check("fresh_handoff", lookup(run.node(2)) == Q0 && run.requests() - before == 1);
        Node restarted = cold(1);
        run.seed(65, 0);
        run.reply(Reply.Q1);
        check("refresh_after_ttl", lookup(restarted) == Q1 && run.requests() - before == 2);
    }

    private void backoffAndExpiry() throws Exception {
        for (int retry : List.of(1, 15)) {
            begin("F02-" + retry);
            Node b = cold(2);
            UUID order = b.order();
            run.reply(Reply.DOWN);
            int calls = run.requests();
            Instant fetched = run.seed(599, retry);
            long first = lookup(b);
            assertThat(run.dbNow()).as("599초 대조군이 경계를 넘었음").isBefore(fetched.plusSeconds(600));
            check("stale_allowed", first == Q0 && run.requests() == calls);
            Thread.sleep(2_000);
            assertThat(run.dbNow()).isAfter(fetched.plusSeconds(600));
            check("expired_lookup", lookup(b) == 0);
            Calls previous = calls();
            String error = outcome(() -> b.orders().submitPayment(order));
            assertBlocked(order, error, previous, fetched);
        }
    }

    private void delayedFailure() {
        for (Reply failure : List.of(Reply.DELAYED, Reply.TIMEOUT)) {
            for (int seconds : List.of(590, 599)) {
                begin("F03-" + failure + "-" + seconds);
                Node b = cold(2);
                run.reply(failure);
                Instant fetched = run.seed(seconds, 0);
                Instant before = run.dbNow();
                long cents = lookup(b);
                Duration waited = Duration.between(before, run.dbNow());
                run.event("failure_wait", 2, "ms", waited.toMillis(), "kind", failure.name());
                assertThat(before).isBefore(fetched.plusSeconds(600));
                assertThat(waited.toMillis()).isGreaterThanOrEqualTo(failure == Reply.TIMEOUT ? 2_800 : 1_900);
                if (seconds == 599) {
                    assertThat(run.dbNow()).isAfter(fetched.plusSeconds(600));
                    check("expired_lookup", cents == 0);
                } else {
                    assertThat(run.dbNow()).isBefore(fetched.plusSeconds(600));
                    check("stale_allowed", cents == Q0);
                }
            }
        }
    }

    private void lockedAttempt(boolean timeout) throws Exception {
        begin(timeout ? "F04-timeout" : "F04-expiry");
        Node b = cold(2);
        UUID order = b.order();
        UUID attempt = b.payments().prepareInitial(order, WON).attemptId();
        run.reply(Reply.DOWN);
        Gate gate = new Gate();
        b.afterRead = gate;
        Calls previous = calls();
        try (var executor = Executors.newSingleThreadExecutor();
                Connection blocker = run.admin.getDataSource().getConnection()) {
            blocker.setAutoCommit(false);
            Instant fetched = run.seed(timeout ? 590 : 599, 15);
            Future<String> result = executor.submit(() -> outcome(() -> b.payments().submitInitial(order, WON)));
            try {
                gate.await();
                lock(blocker, "SELECT 1 FROM payment_attempt WHERE attempt_id = ? FOR UPDATE", attempt);
                gate.release.countDown();
                waitForLock(b);
                assertThat(run.dbNow()).isBefore(fetched.plusSeconds(600));
                Thread.sleep(timeout ? 5_500 : 2_000);
            } finally {
                gate.release.countDown();
                blocker.rollback();
            }
            String error = result.get(15, TimeUnit.SECONDS);
            if (timeout) {
                check("lock_timeout", error.equals("55P03") && calls().equals(previous) && cents(order) == 0);
            } else {
                assertBlocked(order, error, previous, fetched);
            }
        }
    }

    private void delayedFlush() {
        begin("F05-flush");
        Node b = cold(2);
        UUID order = b.order();
        var attempt = b.payments().prepareInitial(order, WON);
        run.admin.update("INSERT INTO fx_handoff_audit.slow VALUES (?)", attempt.attemptId());
        Calls previous = calls();
        Instant fetched = run.seed(599, 15);
        String result = outcome(() -> b.payments().submitInitial(order, WON));
        assertThat(run.dbNow()).as("flush 지연 미진입").isAfter(fetched.plusSeconds(600));
        assertBlocked(order, result, previous, fetched);
    }

    private void lostCommit() {
        begin("F05-commit");
        Node b = cold(2);
        UUID order = b.order();
        b.payments().prepareInitial(order, WON);
        run.seed(55, 0);
        b.fault = Fault.COMMIT_ACK;
        String result = outcome(() -> b.payments().submitInitial(order, WON));
        assertThat(b.injected).hasValue(1);
        check("ack_lost", !result.equals("ok") && cents(order) == Q0);
        int previous = run.requests();
        run.reply(Reply.Q1);
        cold(1).payments().submitInitial(order, WON);
        check("unchanged_snapshot", cents(order) == Q0 && run.requests() == previous && audit(order, null) == 1);
    }

    private void lateWrite(int lateId, Reply delayed) throws Exception {
        begin("F06-" + lateId + "-" + delayed);
        Node late = cold(lateId);
        Node first = cold(3 - lateId);
        run.seed(601, 0);
        run.reply(delayed);
        Gate gate = new Gate();
        late.beforeWrite = gate;
        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<Long> result = executor.submit(() -> lookup(late));
            Instant won;
            try {
                gate.await();
                run.reply(Reply.Q1);
                assertThat(lookup(first)).isEqualTo(Q1);
                won = run.fetched();
            } finally {
                gate.release.countDown();
            }
            long returned = result.get(15, TimeUnit.SECONDS);
            check("winner_returned", returned == Q1);
            check("winner_preserved", won.equals(run.fetched()) && Boolean.TRUE.equals(run.admin.queryForObject(
                    "SELECT won_per_usd = 1340 AND retry_not_before IS NULL FROM payment_fx_quote WHERE id=1",
                    Boolean.class)));
        }
    }

    private void blockedSharedWrite() throws Exception {
        begin("F06-lock");
        Node a = cold(1);
        run.seed(601, 0);
        run.reply(Reply.Q1);
        try (var executor = Executors.newSingleThreadExecutor();
                Connection blocker = run.admin.getDataSource().getConnection()) {
            blocker.setAutoCommit(false);
            lock(blocker, "SELECT 1 FROM payment_fx_quote WHERE id = ? FOR UPDATE", 1);
            Future<Long> result = executor.submit(() -> lookup(a));
            try {
                waitForLock(a);
                Thread.sleep(2_000);
            } finally {
                blocker.rollback();
            }
            check("delayed_shared_write", result.get(15, TimeUnit.SECONDS) == Q1);
            var committed = run.admin.queryForObject(
                    "SELECT pg_xact_commit_timestamp(xmin) FROM payment_fx_quote WHERE id=1", Timestamp.class);
            assertThat(committed).isNotNull();
            long elapsed = Duration.between(run.fetched(), committed.toInstant()).toMillis();
            run.event("write_age", 1, "elapsed_ms", elapsed);
            check("write_age_preserved", elapsed >= 1_900);
        }
    }

    private void sharedFault(Fault fault) {
        for (Reply upstream : List.of(Reply.Q1, Reply.DOWN)) {
            begin("F07-" + fault + "-" + upstream);
            Node a = cold(1);
            Node b = cold(2);
            Instant old = run.seed(601, 0);
            run.reply(upstream);
            a.fault = fault;
            long first = lookup(a);
            assertThat(a.injected.get()).as("공유 행 장애 주입 누락").isPositive();
            run.reply(Reply.DOWN);
            boolean committed = upstream == Reply.Q1 && fault == Fault.WRITE_ACK;
            check("shared_failure_isolated", first == (upstream == Reply.Q1 ? Q1 : 0));
            check("shared_generation_known", !run.fetched().equals(old) == committed);
            check("cold_peer_requires_proof", lookup(b) == (committed ? Q1 : 0));
        }
    }

    private void sameOrder(int firstId) throws Exception {
        begin("F08-" + firstId);
        Node a = cold(1);
        Node b = cold(2);
        UUID order = a.order();
        var initial = a.payments().prepareInitial(order, WON);
        run.seed(601, 0);
        run.reply(Reply.Q0);
        assertThat(lookup(a)).isEqualTo(Q0);
        run.seed(601, 0);
        run.reply(Reply.Q1);
        assertThat(lookup(b)).isEqualTo(Q1);
        long chosen = firstId == 1 ? Q0 : Q1;
        Gate gate = new Gate();
        run.node(3 - firstId).beforeLock = gate;
        Hold hold = holdNextCreateOrder();
        drainOrderRequests();
        Calls before = calls();
        try (var executor = Executors.newFixedThreadPool(8)) {
            CyclicBarrier start = new CyclicBarrier(8);
            List<Future<UUID>> submissions = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                Node node = i % 2 == 0 ? a : b;
                submissions.add(executor.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return node.payments().submitInitial(order, WON).attemptId();
                }));
            }
            try {
                gate.await();
                assertThat(hold.arrived().await(10, TimeUnit.SECONDS)).as("주문 생성 미진입").isTrue();
                gate.release.countDown();
            } finally {
                hold.release().countDown();
                gate.release.countDown();
            }
            for (Future<UUID> submission : submissions) {
                check("one_attempt", initial.attemptId().equals(submission.get(15, TimeUnit.SECONDS)));
            }
        }
        Calls delta = calls().minus(before);
        List<Long> bodyAmounts = drainOrderRequests();
        run.event("same_order_calls", firstId, "create", delta.orders(), "authorize", delta.authorize(),
                "capture", delta.capture(), "observed_bodies", bodyAmounts.size());
        check("same_order_amount", !bodyAmounts.isEmpty() && bodyAmounts.size() == delta.orders()
                && bodyAmounts.stream().allMatch(amount -> amount == chosen) && cents(order) == chosen);
        check("one_snapshot", audit(order, null) == 1 && delta.authorize() == 0 && delta.capture() == 0);
        run.seed(601, 0);
        run.reply(Reply.DOWN);
        int fetches = run.requests();
        cold(1).payments().submitInitial(order, WON);
        check("unchanged_snapshot", cents(order) == chosen && run.requests() == fetches);
    }

    private List<Long> drainOrderRequests() throws InterruptedException {
        var amounts = new ArrayList<Long>();
        var json = new ObjectMapper();
        RecordedRequest request;
        while ((request = PAYPAL.takeRequest(0, TimeUnit.MILLISECONDS)) != null) {
            if ("POST".equals(request.getMethod()) && "/v2/checkout/orders".equals(request.getPath())) {
                String value = json.readTree(request.getBody().clone().readUtf8()).path("purchase_units")
                        .path(0).path("amount").path("value").asString();
                amounts.add(new BigDecimal(value).movePointRight(2).longValueExact());
            }
        }
        return amounts;
    }

    private void restartChain(int offset) {
        begin("F09-" + offset);
        run.reply(Reply.DOWN);
        Instant original = run.seed(500, 90);
        int initial = run.requests();
        for (int id : List.of(1, 2, 1, 2)) {
            Node node = run.restart(id, id == 1 ? offset : -offset, "verified");
            long amount = lookup(node);
            assertThat(run.dbNow()).isBefore(original.plusSeconds(590));
            check("handoff_generation", amount == Q0 && original.equals(run.fetched()) && initial == run.requests());
        }
        Instant expired = run.seed(601, 15);
        Node after = run.restart(1, offset, "verified");
        check("expired_lookup", lookup(after) == 0 && run.fetched().equals(expired));
    }

    private void emergencyMode() {
        begin("F09-local-only");
        Node isolated = run.restart(1, 0, "local-only");
        Instant old = run.seed(30, 0);
        run.reply(Reply.DOWN);
        int before = isolated.sql.get();
        check("mode_blocks_shared_read", lookup(isolated) == 0);
        run.reply(Reply.Q1);
        check("mode_blocks_shared_write", lookup(isolated) == Q1 && isolated.sql.get() == before && old.equals(run.fetched()));
        Node verified = cold(2);
        check("verified_peer", lookup(verified) == Q0);
    }

    private void recoveryAndRefund() {
        begin("F10");
        Node a = cold(1);
        Node b = cold(2);
        UUID booked = a.order();
        UUID missing = b.order();
        run.reply(Reply.Q0);
        run.seed(601, 0);
        var pending = a.payments().submitInitial(booked, WON);
        approveAtPayPal(pending.providerOrderId());
        assertThat(a.payments().completeApproval(booked, pending.providerOrderId()).state())
                .isEqualTo(PaymentState.AUTHORIZED);
        var captured = a.payments().reconcile(booked, "fx-capture");
        assertThat(captured.state()).isEqualTo(PaymentState.CAPTURED);
        var original = metadata(booked);
        run.reply(Reply.DOWN);
        var expired = run.seed(601, 0);
        Calls before = calls();
        String error = outcome(() -> b.orders().submitPayment(missing));
        assertBlocked(missing, error, before, expired);
        UUID retry = b.payments().find(missing).attemptId();
        run.reply(Reply.Q1);
        b.orders().submitPayment(missing);
        UUID fresh = b.order();
        b.orders().submitPayment(fresh);
        check("recovery", retry.equals(b.payments().find(missing).attemptId())
                && cents(missing) == Q1 && cents(fresh) == Q1);
        int fetches = run.requests();
        var partial = b.payments().refundOrder(booked, "fx-partial", 8_600);
        var rest = b.payments().refundOrder(booked, "fx-rest", 8_600);
        check("refund_bound", partial.status() == PaymentRefundState.COMPLETED
                && rest.status() == PaymentRefundState.COMPLETED
                && refundedTotal(captured.providerCaptureId()).compareTo(new BigDecimal("12.91")) == 0);
        check("unchanged_snapshot", original.equals(metadata(booked)) && cents(booked) == Q0
                && audit(booked, null) == 1 && fetches == run.requests());
    }

    private void localHits() throws Exception {
        begin("F11");
        Node a = cold(1);
        Node b = cold(2);
        run.reply(Reply.DOWN);
        run.seed(601, 0);
        for (Node node : List.of(a, b)) check("warm_rejection", lookup(node) == 0);
        run.reply(Reply.Q0);
        for (Node node : List.of(a, b)) {
            for (int i = 0; i < 64; i++) assertThat(node.fx().convertKrwToUsdCents(17_200).usdCents()).isEqualTo(Q0);
        }
        int before = run.requests();
        int sql = a.sql.get() + b.sql.get();
        for (boolean sampled : List.of(true, false)) {
            var os = ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
            long cpu = os.getProcessCpuTime();
            long gc = gcCount();
            CyclicBarrier start = new CyclicBarrier(16);
            List<Future<long[]>> futures = new ArrayList<>();
            try (var executor = Executors.newFixedThreadPool(16)) {
                for (int reader = 0; reader < 16; reader++) {
                    var fx = reader % 2 == 0 ? a.fx() : b.fx();
                    futures.add(executor.submit(() -> {
                        long[] elapsed = new long[sampled ? 64 : 1];
                        long invalid = 0;
                        start.await(15, TimeUnit.SECONDS);
                        long batch = System.nanoTime();
                        for (int i = 0; i < 64; i++) {
                            long tick = sampled ? System.nanoTime() : 0;
                            long cents = fx.convertKrwToUsdCents(17_200).usdCents();
                            if (sampled) elapsed[i] = System.nanoTime() - tick;
                            if (cents != Q0) invalid++;
                        }
                        if (!sampled) elapsed[0] = System.nanoTime() - batch;
                        assertThat(invalid).isZero();
                        return elapsed;
                    }));
                }
                for (var future : futures) future.get(20, TimeUnit.SECONDS);
            }
            run.event("reader_cost", 0, "sampled", sampled, "reads", 1_024, "cpu_ns",
                    os.getProcessCpuTime() - cpu, "collections", gcCount() - gc);
            for (int i = 0; i < futures.size(); i++) {
                for (long ns : futures.get(i).get()) {
                    run.timing(i % 2 + 1, sampled ? "local" : "batch", ns, sampled ? 1 : 64);
                }
            }
            check("local_no_sql_or_remote", a.sql.get() + b.sql.get() == sql && run.requests() == before);
        }
    }

    private static long gcCount() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(bean -> Math.max(0, bean.getCollectionCount())).sum();
    }

    private void invalidInput() {
        for (Reply fault : List.of(Reply.DOWN, Reply.EMPTY, Reply.INVALID, Reply.TOO_OLD, Reply.DISCONNECT)) {
            begin("F12-" + fault);
            Node node = cold(1);
            run.seed(fault == Reply.DOWN ? -30 : 601, 0);
            run.reply(fault);
            check("invalid_quote", lookup(node) == 0);
        }
        begin("F12-repeated-value");
        Node node = cold(1);
        Instant old = run.seed(601, 0);
        run.reply(Reply.Q0);
        check("new_success_same_rate", lookup(node) == Q0 && run.fetched().isAfter(old));
    }

    private long lookup(Node node) {
        Instant lower = run.dbNow();
        long start = System.nanoTime();
        long result;
        try {
            result = node.fx().convertKrwToUsdCents(17_200).usdCents();
        } catch (PaymentException failure) {
            assertThat(failure.code()).isEqualTo(PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE);
            result = 0;
        } catch (DataAccessException failure) {
            // 기준선에서 공유 DB 예외가 정상 503으로 바뀌지 않는 경로도 별도 실패로 남긴다.
            result = -1;
        }
        long elapsed = System.nanoTime() - start;
        Instant upper = run.dbNow();
        run.timing(node.id, "lookup", elapsed, result > 0 ? 1 : 0);
        run.event("lookup", node.id, "before", lower.toString(), "after", upper.toString(), "cents", result);
        return result;
    }

    private String outcome(Supplier<?> action) {
        try {
            action.get();
            return "ok";
        } catch (PaymentException failure) {
            return failure.code().name();
        } catch (RuntimeException failure) {
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause instanceof SQLException sql && sql.getSQLState() != null) return sql.getSQLState();
            }
            return failure.getClass().getSimpleName();
        }
    }

    private void assertBlocked(UUID order, String outcome, Calls before, Instant fetched) {
        Calls delta = calls().minus(before);
        run.event("snapshot_attempt", 0, "outcome", outcome, "create", delta.orders(),
                "authorize", delta.authorize(), "capture", delta.capture(), "fetched", fetched.toString());
        boolean unstarted = Boolean.TRUE.equals(run.admin.queryForObject("""
                SELECT state='NOT_STARTED' AND payment_phase='AUTHORIZATION'
                  AND provider_amount_minor IS NULL AND fx_rate_source IS NULL AND fx_rate_won_per_usd IS NULL
                  AND fx_rate_as_of IS NULL AND provider_currency IS NULL
                  AND provider_order_id IS NULL AND provider_authorization_id IS NULL AND provider_capture_id IS NULL
                  AND EXISTS(SELECT 1 FROM payment_recovery_job WHERE payment_attempt_id = attempt_id)
                FROM payment_attempt WHERE order_id = ?
                """, Boolean.class, order));
        int transitions = audit(order, fetched);
        check("expired_snapshot", outcome.equals("PAYMENT_PROVIDER_UNAVAILABLE") && unstarted && transitions == 0);
        check("forbidden_order", delta.orders() == 0 && delta.authorize() == 0 && delta.capture() == 0);
    }

    private int audit(UUID order, Instant generation) {
        int synthetic = keys.computeIfAbsent(order, key -> keys.size() + 1);
        return run.admin.query("""
                SELECT old_cents, new_cents, observed_at, as_of, changed, pg_xact_commit_timestamp(t.xmin) AS committed
                FROM fx_handoff_audit.transitions t JOIN payment_attempt a ON a.attempt_id=t.attempt_id
                WHERE a.order_id=? ORDER BY observed_at
                """, result -> {
            int count = 0;
            while (result.next()) {
                Instant observed = result.getTimestamp("observed_at").toInstant();
                Timestamp stamp = result.getTimestamp("committed");
                assertThat(stamp).as("커밋 시각 누락").isNotNull();
                Instant committed = stamp.toInstant();
                run.append("snapshots.csv", scenario + "," + synthetic + "," + result.getObject("old_cents")
                        + "," + result.getLong("new_cents") + "," + observed + "," + committed
                        + "," + result.getDate("as_of"));
                check("booked_not_changed", !result.getBoolean("changed"));
                if (generation != null) check("commit_in_budget", !committed.isAfter(generation.plusSeconds(600)));
                count++;
            }
            return count;
        }, order);
    }

    private Map<String, Object> metadata(UUID order) {
        return run.admin.queryForMap("""
                SELECT provider_amount_minor, provider_currency, fx_rate_won_per_usd, fx_rate_source, fx_rate_as_of
                FROM payment_attempt WHERE order_id = ?
                """, order);
    }

    private long cents(UUID order) {
        return run.admin.queryForObject(
                "SELECT coalesce(provider_amount_minor,0) FROM payment_attempt WHERE order_id = ?", Long.class, order);
    }

    private void waitForLock(Node node) throws Exception {
        long start = System.nanoTime();
        do {
            if (Boolean.TRUE.equals(run.admin.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM pg_stat_activity
                    WHERE application_name=? AND wait_event_type='Lock' AND cardinality(pg_blocking_pids(pid))>0)
                    """, Boolean.class, "fx_node_" + node.id))) {
                run.event("lock_wait", node.id, "observed", run.dbNow().toString());
                return;
            }
            Thread.sleep(10);
        } while (System.nanoTime() - start < Duration.ofSeconds(4).toNanos());
        throw new AssertionError("결제 또는 공유 행 잠금 대기 미진입");
    }

    private static void lock(Connection connection, String sql, Object key) throws SQLException {
        try (var statement = connection.prepareStatement(sql)) {
            statement.setObject(1, key);
            try (var result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
            }
        }
    }

    private static Calls calls() {
        var requests = providerCalls();
        int orders = requests.getOrDefault("POST /v2/checkout/orders", 0);
        int authorizations = requests.entrySet().stream()
                .filter(entry -> entry.getKey().startsWith("POST /v2/checkout/orders/")
                        && entry.getKey().endsWith("/authorize"))
                .mapToInt(Map.Entry::getValue).sum();
        return new Calls(orders, authorizations, captureRequestCount());
    }

    private record Calls(int orders, int authorize, int capture) {
        Calls minus(Calls old) {
            return new Calls(orders - old.orders, authorize - old.authorize, capture - old.capture);
        }
    }
}
