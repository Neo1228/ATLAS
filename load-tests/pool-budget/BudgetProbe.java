package com.atlas.application.config;

import com.atlas.account.dto.request.AccountRequest;
import com.atlas.account.repository.AccountRepository;
import com.atlas.account.service.AccountService;
import com.atlas.order.repository.DatabaseReservationStatusRepository;
import com.atlas.order.service.CartService;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * 측정용 git archive 두 벌에서만 컴파일한다. 실제 앱 배포본과 bootJar에는 없는 관측기다.
 * 별도 테스트 DB 외에는 실행할 수 없도록 DB URL/프로필을 제한한다.
 */
@Component
public final class BudgetProbe implements ApplicationRunner {
    private final Environment env;
    private final DataSource app;
    private final MeterRegistry metrics;
    private final ObjectProvider<DatabaseReservationStatusRepository> status;
    private final AccountRepository accounts;
    private final AccountService auth;
    private final PasswordEncoder encoder;
    private final CartService carts;

    public BudgetProbe(Environment env, DataSource app, MeterRegistry metrics,
            ObjectProvider<DatabaseReservationStatusRepository> status, AccountRepository accounts,
            AccountService auth, PasswordEncoder encoder, CartService carts) {
        this.env = env;
        this.app = app;
        this.metrics = metrics;
        this.status = status;
        this.accounts = accounts;
        this.auth = auth;
        this.encoder = encoder;
        this.carts = carts;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        String mode = env.getRequiredProperty("PB_MODE");
        String url = env.getRequiredProperty("spring.datasource.url");
        if (!url.startsWith("jdbc:postgresql://db:5432/atlas?")
                && !url.startsWith("jdbc:postgresql://pooler:5432/atlas?")) {
            throw new IllegalArgumentException("isolated pool-budget network required");
        }
        if ("bootstrap".equals(mode)) return;
        if ("seed".equals(mode)) {
            seed();
            return;
        }
        if (!"traffic".equals(mode)) throw new IllegalArgumentException("unknown probe mode");
        var proxy = (LazyConnectionDataSourceProxy) app;
        var router = (AbstractRoutingDataSource) proxy.getTargetDataSource();
        var physical = router.getResolvedDataSources();
        if (physical.size() != 2) throw new IllegalStateException("unexpected search routing");
        var field = DatabaseReservationStatusRepository.class.getDeclaredField("dataSource");
        field.setAccessible(true);
        var reservation = (HikariDataSource) field.get(status.getObject());
        watch("primary", (HikariDataSource) physical.get("app"));
        watch("catalog-query", (HikariDataSource) physical.get("search"));
        watch("reservation-status", reservation);
    }

    private void watch(String role, HikariDataSource pool) throws Exception {
        // 이미 Spring이 설정한 tracker는 건드리지 않는다. 비공개 풀은 timeout counter까지 따로 붙인다.
        if (pool.getMetricRegistry() == null && pool.getMetricsTrackerFactory() == null) {
            pool.setMetricsTrackerFactory(new MicrometerMetricsTrackerFactory(metrics));
        }
        try (Connection sample = pool.getConnection(); var statement = sample.createStatement();
                var row = statement.executeQuery("""
                    SELECT current_setting('statement_timeout')::interval = interval '30 seconds',
                           current_setting('lock_timeout')::interval = interval '5 seconds',
                           current_setting('idle_in_transaction_session_timeout')::interval = interval '60 seconds'
                    """)) {
            if (!row.next() || !row.getBoolean(1) || !row.getBoolean(2) || !row.getBoolean(3)) {
                throw new IllegalStateException("effective timeout contract failed");
            }
        }
        // PgJDBC prepareThreshold(기본 5)를 지나도 같은 요청이 실패하지 않는지 앱이 쓰는 연결에서 확인한다.
        try (Connection sample = pool.getConnection();
                var prepared = sample.prepareStatement("SELECT ?::int, pg_try_advisory_xact_lock(?)")) {
            for (int i = 0; i < 8; i++) {
                prepared.setInt(1, i);
                prepared.setLong(2, 13360000L + i);
                try (var result = prepared.executeQuery()) {
                    if (!result.next() || result.getInt(1) != i || !result.getBoolean(2)) {
                        throw new IllegalStateException("prepared statement/transaction lock incompatibility");
                    }
                }
            }
        }
        Gauge.builder("atlas.budget.pool.max", pool, HikariDataSource::getMaximumPoolSize)
                .tag("role", role).register(metrics);
        Gauge.builder("atlas.budget.pool.pending", pool, p -> p.getHikariPoolMXBean().getThreadsAwaitingConnection())
                .tag("role", role).register(metrics);
        Gauge.builder("atlas.budget.pool.active", pool, p -> p.getHikariPoolMXBean().getActiveConnections())
                .tag("role", role).register(metrics);
        Gauge.builder("atlas.budget.pool.connections", pool, p -> p.getHikariPoolMXBean().getTotalConnections())
                .tag("role", role).register(metrics);
    }

    private void seed() throws Exception {
        int size = env.getRequiredProperty("PB_CHECKOUTS", Integer.class);
        if (size < 1 || size > 10_000) throw new IllegalArgumentException("fixture size");
        UUID seller = UUID.fromString(env.getRequiredProperty("PB_SELLER"));
        String secret = UUID.randomUUID().toString();
        String hash = encoder.encode(secret);
        var buyers = new ArrayList<Map<String, String>>();
        for (int index = 0; index < size; index++) {
            String email = "pb-" + index + "@example.test";
            UUID accountId = accounts.createAccount(email, hash).orElseThrow();
            accounts.createBuyer(accountId);
            accounts.verifyEmail(accountId, Instant.now());
            var login = auth.login(new AccountRequest.Login(email, secret), "127.0.0.1").tokens();
            carts.setItemQuantity(seller, login.buyerRef(), "sku-1-" + (1 + index % 998) + "-1", 1);
            buyers.add(Map.of("buyer", login.buyerRef(), "token", login.accessToken()));
        }
        // private tmp 안에만 쓰며 결과 폴더나 로그로는 내보내지 않는다.
        Files.write(Path.of("/private/buyers.json"), JsonMapper.builder().build().writeValueAsBytes(List.copyOf(buyers)),
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }
}
