package com.atlas.order.subscription;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.PostgresLockWaitProbe;
import com.atlas.order.exception.SubscriptionException;
import jakarta.persistence.EntityManager;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** 먼저 시작한 트랜잭션을 flush 뒤 멈추고 PostgreSQL이 두 번째 요청의 대기를 보고한 뒤에만 커밋한다. */
final class SubscriptionRaceHarness {
    private final TransactionTemplate tx;
    private final JdbcTemplate jdbc;
    private final EntityManager entityManager;
    private final PostgreSQLContainer database;

    SubscriptionRaceHarness(TransactionTemplate tx, JdbcTemplate jdbc, EntityManager entityManager,
            PostgreSQLContainer database) {
        this.tx = tx;
        this.jdbc = jdbc;
        this.entityManager = entityManager;
        this.database = database;
    }

    record Results(Object first, Object second, double queryElapsedMillis) {
    }

    Results ordered(Supplier<?> first, Supplier<?> second) throws Exception {
        return ordered(first, second, true);
    }

    Results ordered(Supplier<?> first, Supplier<?> second, boolean parentReadFirst) throws Exception {
        return ordered(first, second, parentReadFirst, () -> { });
    }

    Results ordered(Supplier<?> first, Supplier<?> second, boolean parentReadFirst, Runnable whileBlocked)
            throws Exception {
        CompletableFuture<Integer> locked = new CompletableFuture<>();
        CompletableFuture<Integer> next = new CompletableFuture<>();
        CountDownLatch commit = new CountDownLatch(1);
        try (Connection observer = DriverManager.getConnection(
                     database.getJdbcUrl(), database.getUsername(), database.getPassword());
             var executor = Executors.newFixedThreadPool(2)) {
            configureObserver(observer);
            try {
                var left = executor.submit(() -> {
                    try {
                        return tx.execute(status -> {
                            int pid = backend();
                            Object result = first.get();
                            entityManager.flush();
                            locked.complete(pid);
                            await(commit);
                            return result;
                        });
                    } catch (RuntimeException | Error failure) {
                        locked.completeExceptionally(failure);
                        throw failure;
                    }
                });
                int blocker = locked.get(5, TimeUnit.SECONDS);
                var right = executor.submit(() -> {
                    try {
                        return tx.execute(status -> {
                            next.complete(backend());
                            return second.get();
                        });
                    } catch (SubscriptionException rejection) {
                        if (rejection.code() != SubscriptionException.Code.CONFLICT) throw rejection;
                        return rejection.code();
                    }
                });
                int waiter = next.get(2, TimeUnit.SECONDS);
                assertThat(waiter).isNotEqualTo(blocker);
                var observed = PostgresLockWaitProbe.awaitWaiter(observer, blocker,
                        PostgresLockWaitProbe.backendPid(observer), Duration.ofSeconds(2), Duration.ofMillis(5));
                assertThat(observed.waiterPid()).isEqualTo(waiter);
                try (var query = observer.prepareStatement("SELECT query FROM pg_stat_activity WHERE pid = ?")) {
                    query.setInt(1, waiter);
                    try (var row = query.executeQuery()) {
                        assertThat(row.next()).isTrue();
                        String sql = row.getString(1).toLowerCase(Locale.ROOT);
                        if (parentReadFirst) assertThat(sql).contains("from subscription ");
                        else assertThat(sql).contains("subscription");
                    }
                }
                whileBlocked.run();
                assertThat(right.isDone()).isFalse();
                commit.countDown();
                return new Results(left.get(5, TimeUnit.SECONDS), right.get(5, TimeUnit.SECONDS),
                        observed.queryElapsedMillis());
            } finally {
                commit.countDown();
            }
        }
    }

    Results simultaneous(Supplier<?> first, Supplier<?> second) throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var left = executor.submit(() -> runWhenReady(ready, first));
            var right = executor.submit(() -> runWhenReady(ready, second));
            return new Results(left.get(10, TimeUnit.SECONDS), right.get(10, TimeUnit.SECONDS), Double.NaN);
        }
    }

    private Object runWhenReady(CountDownLatch ready, Supplier<?> command) {
        return tx.execute(status -> {
            backend();
            ready.countDown();
            await(ready);
            return command.get();
        });
    }

    static void configureObserver(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute("SET lock_timeout TO '5s'; SET statement_timeout TO '30s'");
            try (var timeout = statement.executeQuery("SELECT current_setting('lock_timeout'), current_setting('statement_timeout')")) {
                assertThat(timeout.next()).isTrue();
                assertThat(timeout.getString(1)).isEqualTo("5s");
                assertThat(timeout.getString(2)).isEqualTo("30s");
            }
        }
    }

    private int backend() {
        assertThat(jdbc.queryForObject("SHOW lock_timeout", String.class)).isEqualTo("5s");
        assertThat(jdbc.queryForObject("SHOW statement_timeout", String.class)).isEqualTo("30s");
        return jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
    }

    private static void await(CountDownLatch signal) {
        try {
            if (!signal.await(8, TimeUnit.SECONDS)) throw new AssertionError("Transaction did not reach the barrier");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted transaction barrier", interrupted);
        }
    }
}
