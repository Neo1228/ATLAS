package com.atlas.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.payment.PayPalIntegrationTestSupport;
import com.atlas.settlement.dto.request.SettlementPostingRequest;
import com.atlas.settlement.repository.SettlementBalanceCheckpointRepository;
import com.atlas.settlement.service.SettlementBalanceCheckpointService;
import com.atlas.settlement.service.SettlementLedgerAuditService;
import com.atlas.settlement.service.SettlementPayoutService;
import com.atlas.settlement.service.SettlementService;
import com.atlas.support.SharedPostgresContainer;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 한 판매자의 원장에 capture, 환불(예약 후 기록), 지급 요청이 64개 스레드로 겹치고 잔액 마감(fold)이 그 사이에서 계속
 * 도는 동안 잔액과 원장 불변식이 깨지지 않는지 실제 PostgreSQL 로 본다.
 *
 * <p>기존 {@code SellerLedgerBoundedReadIntegrationTest}는 미커밋 항목 한 건이 커서를 넘지 못하는 경계를 증명한다.
 * 여기서는 많은 쓰기와 마감이 실제로 겹친 뒤의 합계를 본다. 끝난 뒤 (1) 마감 + 꼬리 잔액 읽기가 항목 전체 합과 같고,
 * (2) 원장 점검 질의가 전부 0이고, (3) 아직 보내지 않은 지급(REQUESTED/APPROVED)의 합이 지급 가능 잔액을 넘지 않고,
 * (4) 교착(40P01)이나 직렬화 실패(40001)가 없어야 한다.
 */
@Testcontainers
@SpringBootTest
@DirtiesContext
class SettlementConcurrentLedgerInvariantIntegrationTest extends PayPalIntegrationTestSupport {
    private static final int CAPTURES_SEEDED = 40;
    private static final int REFUND_THREADS = 24;
    private static final int CAPTURE_THREADS = 16;
    private static final int PAYOUT_THREADS = 16;
    private static final int FOLD_THREADS = 8;

    @Container
    private static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create()
            .withDatabaseName("atlas");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "64");
        paypalTestProperties(registry);
        registry.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        registry.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
        registry.add("atlas.settlement.fee-rate-bps", () -> "300");
        registry.add("atlas.settlement.reserve-rate-bps", () -> "500");
        // 마감은 시험이 직접 돌린다(worker 가 같은 커서를 잡으면 시험의 마감 순서가 흔들린다).
        registry.add("atlas.settlement.balance-checkpoint.enabled", () -> "false");
    }

    @Autowired private SettlementService settlement;
    @Autowired private SettlementPayoutService payouts;
    @Autowired private SettlementBalanceCheckpointService checkpoints;
    @Autowired private SettlementLedgerAuditService audits;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void capturesRefundsPayoutsAndFoldsRacingOnOneSellerLeaveTheLedgerBalancedAndConsistent() throws Exception {
        UUID seller = UUID.randomUUID();
        jdbc.update("INSERT INTO seller(seller_id) VALUES (?)", seller);
        List<UUID> seededOrders = new ArrayList<>();
        for (int index = 0; index < CAPTURES_SEEDED; index++) {
            UUID orderId = UUID.randomUUID();
            seededOrders.add(orderId);
            settlement.recordCapture(new SettlementPostingRequest.Capture(
                    orderId, UUID.randomUUID(), seller, 20_000));
        }

        AtomicBoolean stop = new AtomicBoolean();
        AtomicInteger folds = new AtomicInteger();
        List<String> failures = Collections.synchronizedList(new ArrayList<>());
        List<Long> refundedWon = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch ready = new CountDownLatch(REFUND_THREADS + CAPTURE_THREADS + PAYOUT_THREADS + FOLD_THREADS);
        CountDownLatch start = new CountDownLatch(1);
        int workers = REFUND_THREADS + CAPTURE_THREADS + PAYOUT_THREADS + FOLD_THREADS;
        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        try (var executor = Executors.newFixedThreadPool(workers)) {
            List<Future<?>> writes = new ArrayList<>();
            List<Future<?>> folders = new ArrayList<>();
            for (int index = 0; index < REFUND_THREADS; index++) {
                int slot = index;
                writes.add(executor.submit(() -> {
                    await(ready, start);
                    long amount = 700 + slot * 97L;
                    var refund = new SettlementPostingRequest.Refund(
                            seededOrders.get(slot), UUID.randomUUID(), seller, amount);
                    try {
                        settlement.reserveRefund(refund);
                        settlement.recordRefund(refund);
                        refundedWon.add(amount);
                    } catch (RuntimeException failure) {
                        failures.add("refund " + describe(failure));
                    }
                }));
            }
            for (int index = 0; index < CAPTURE_THREADS; index++) {
                writes.add(executor.submit(() -> {
                    await(ready, start);
                    try {
                        settlement.recordCapture(new SettlementPostingRequest.Capture(
                                UUID.randomUUID(), UUID.randomUUID(), seller, 15_000));
                    } catch (RuntimeException failure) {
                        failures.add("capture " + describe(failure));
                    }
                }));
            }
            for (int index = 0; index < PAYOUT_THREADS; index++) {
                int slot = index;
                writes.add(executor.submit(() -> {
                    await(ready, start);
                    try {
                        payouts.request(seller, base.plus(slot, ChronoUnit.DAYS),
                                base.plus(slot + 1, ChronoUnit.DAYS), "payout-" + slot);
                    } catch (RuntimeException failure) {
                        // 잔액이 이미 다른 지급에 예약됐으면 "no payable balance" CONFLICT 가 정상이다.
                        if (!String.valueOf(failure.getMessage()).contains("no payable balance")) {
                            failures.add("payout " + describe(failure));
                        }
                    }
                }));
            }
            for (int index = 0; index < FOLD_THREADS; index++) {
                folders.add(executor.submit(() -> {
                    await(ready, start);
                    while (!stop.get()) {
                        try {
                            checkpoints.foldOnce(50, Duration.ZERO);
                            folds.incrementAndGet();
                        } catch (RuntimeException failure) {
                            failures.add("fold " + describe(failure));
                        }
                    }
                }));
            }
            assertThat(ready.await(60, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<?> write : writes) {
                get(write);
            }
            stop.set(true);
            for (Future<?> folder : folders) {
                get(folder);
            }
        }

        assertThat(failures).as("deadlock, serialization failure or unexpected error").isEmpty();
        assertThat(refundedWon).as("every refund is reserved and recorded exactly once").hasSize(REFUND_THREADS);
        assertThat(folds.get()).as("folds ran while the writers were racing").isPositive();

        foldAll();
        List<Long> fromCheckpoint = balance(seller);
        List<Long> fromEntries = ledgerSum(seller);
        assertThat(fromCheckpoint).as("checkpoint + tail read equals the sum of all entries").isEqualTo(fromEntries);
        assertThat(audits.audit().totalViolations()).as("ledger audit after the race").isZero();

        long refunded = refundedWon.stream().mapToLong(Long::longValue).sum();
        long gross = (CAPTURES_SEEDED * 20_000L) + (CAPTURE_THREADS * 15_000L);
        long fee = gross * 300 / 10_000;
        assertThat(fromEntries.get(2)).as("platform fee is untouched by refunds").isEqualTo(fee);
        // 환불은 보류금(SELLER_RESERVE)을 먼저 차감한다(V7 균형). 둘을 합친 몫은 capture - 수수료 - 환불이다.
        assertThat(fromEntries.get(0) + fromEntries.get(1)).as("payable + reserve = captures - fee - refunds")
                .isEqualTo(gross - fee - refunded);
        long unsent = jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount_won), 0) FROM settlement_payout
                WHERE seller_id = ? AND state IN ('REQUESTED', 'APPROVED')
                """, Long.class, seller);
        assertThat(unsent).as("unsent payouts never exceed the payable balance").isLessThanOrEqualTo(fromEntries.get(0));
    }

    private static void await(CountDownLatch ready, CountDownLatch start) {
        ready.countDown();
        try {
            if (!start.await(60, TimeUnit.SECONDS)) throw new IllegalStateException("start timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private static void get(Future<?> future) throws Exception {
        try {
            future.get(180, TimeUnit.SECONDS);
        } catch (ExecutionException failure) {
            throw new AssertionError("worker failed unexpectedly", failure.getCause());
        }
    }

    private static String describe(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getSQLState() != null) {
                return "SQLSTATE " + sql.getSQLState() + " " + sql.getMessage();
            }
        }
        return failure.toString();
    }

    private void foldAll() {
        UUID target = SettlementBalanceCheckpointRepository.uuidV7Floor(
                jdbc.queryForObject("SELECT clock_timestamp()", Timestamp.class).toInstant());
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (!jdbc.queryForObject("SELECT entry_id >= ?::uuid FROM settlement_balance_checkpoint_cursor",
                Boolean.class, target)) {
            assertThat(System.nanoTime()).as("balance checkpoint caught up").isLessThan(deadline);
            checkpoints.foldOnce(100_000, Duration.ZERO);
        }
    }

    private List<Long> balance(UUID seller) {
        var value = payouts.balance(seller);
        return List.of(value.payableAmountWon().longValueExact(), value.reserveAmountWon().longValueExact(),
                value.feeAmountWon().longValueExact());
    }

    private List<Long> ledgerSum(UUID seller) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(CASE WHEN account_code = 'SELLER_PAYABLE'
                           THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
                       COALESCE(SUM(CASE WHEN account_code = 'SELLER_RESERVE'
                           THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
                       COALESCE(SUM(CASE WHEN account_code = 'PLATFORM_FEE'
                           THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0)
                FROM settlement_entry WHERE seller_id = ?
                """, (rs, n) -> List.of(rs.getLong(1), rs.getLong(2), rs.getLong(3)), seller);
    }
}
