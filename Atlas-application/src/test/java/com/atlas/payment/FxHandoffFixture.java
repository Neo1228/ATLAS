package com.atlas.payment;

import static com.atlas.payment.PayPalIntegrationTestSupport.paypalTestProperties;
import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.AtlasApplication;
import com.atlas.admission.dto.request.AdmissionRequest;
import com.atlas.admission.service.AdmissionService;
import com.atlas.admission.service.CampaignService;
import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.order.service.OrderService;
import com.atlas.payment.provider.exchange.BokEcosExchangeRateProvider;
import com.atlas.payment.provider.exchange.CachingExchangeRateProvider;
import com.atlas.payment.service.PaymentService;
import com.atlas.payment.service.impl.FxConversionService;
import com.atlas.payment.service.impl.PaymentServiceImpl;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

/** 기준선과 후보에서 같은 입력을 쓰는 전용 노드와 관찰기. 기존 공개 계약에만 의존한다. */
final class FxHandoffFixture implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> LOOPBACK = Set.of("127.0.0.1", "localhost", "::1", "[::1]");
    static final String SOURCE = "BOK_ECOS_731Y001_0000001";
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    final Path out;
    final String arm = System.getenv().getOrDefault("FX_ARM", "candidate");
    private final PostgreSQLContainer database = new PostgreSQLContainer("postgres:18.6")
            .withDatabaseName("fx_handoff")
            .withCommand("postgres", "-c", "track_commit_timestamp=on", "-c", "lock_timeout=5s",
                    "-c", "statement_timeout=30s");
    private final MockWebServer ecos = new MockWebServer();
    private final AtomicInteger successes = new AtomicInteger();
    private volatile Reply reply = Reply.DOWN;
    private volatile String scenario = "boot";
    private final Node[] nodes = new Node[2];
    private final boolean scrapeMetrics;
    JdbcTemplate admin;

    FxHandoffFixture() throws IOException {
        this(false);
    }

    FxHandoffFixture(boolean scrapeMetrics) throws IOException {
        this.scrapeMetrics = scrapeMetrics;
        String tag = System.getenv("FX_LOCK_TAG");
        assertThat(tag).as("전용 측정 잠금").matches("issue-1344[a-zA-Z0-9-]*");
        assertThat(Files.readString(Path.of("/tmp/atlas-measure.lockdir/owner")).strip()).isEqualTo(tag);
        assertThat(System.getenv("FX_SEED")).isEqualTo("20261216");
        assertThat(System.getenv("ATLAS_TEST_SHARD")).isNullOrEmpty();
        assertThat(System.getenv("FX_STUB_LATENCY_MS")).isNullOrEmpty();
        assertThat(arm).isIn("base", "candidate");
        out = Path.of(System.getenv("FX_OUT")).toAbsolutePath().normalize();
        assertThat(out.toString()).contains("/.local/out/issue-1344/");
        Files.createDirectories(out);
        assertThat(out.toRealPath().toString()).contains("/.local/out/issue-1344/");
        checkGuard(tag);
        Files.createFile(out.resolve("events.jsonl"));
        create("calls.csv", "case,node,operation,elapsed_ns,rows");
        create("snapshots.csv", "case,synthetic_key,old_cents,new_cents,observed_at,committed_at,as_of");
    }

    private void checkGuard(String tag) throws IOException {
        Path root = out.toRealPath();
        while (root != null && !Files.isRegularFile(root.resolve(".omp/scripts/measure-lock.sh"))) {
            root = root.getParent();
        }
        assertThat(root).as("저장소의 측정 잠금 스크립트 누락").isNotNull();
        var builder = new ProcessBuilder("bash", root.resolve(".omp/scripts/measure-lock.sh").toString(), "guard", tag);
        for (String key : Set.copyOf(builder.environment().keySet())) {
            if (key.startsWith("ATLAS_GUARD_") || key.startsWith("ATLAS_MEASURE_")) {
                throw new IllegalStateException("실험 잠금 경로 또는 판정 조건 재정의 금지");
            }
        }
        try {
            assertThat(builder.inheritIO().start().waitFor()).as("측정 잠금 확인").isZero();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    void start() throws Exception {
        database.withLabel("atlasexp", System.getenv("FX_LOCK_TAG"));
        database.start();
        assertThat(database.getHost()).isIn(LOOPBACK);
        admin = new JdbcTemplate(new DriverManagerDataSource(database.getJdbcUrl(),
                database.getUsername(), database.getPassword()));
        assertThat(admin.queryForObject("SHOW track_commit_timestamp", String.class)).isEqualTo("on");
        assertThat(admin.queryForObject("SHOW lock_timeout", String.class)).isEqualTo("5s");
        assertThat(admin.queryForObject("SHOW statement_timeout", String.class)).isEqualTo("30s");
        ecos.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                Reply selected = reply;
                event("ecos", 0, "outcome", selected.name(), "observed", dbNow().toString());
                return selected.response();
            }
        });
        ecos.start();
        Node first = restart(1, 0, "verified");
        installAudit();
        Node second = restart(2, 0, "verified");
        assertThat(first.cache()).isNotSameAs(second.cache());
        assertThat(first.context.getBean(DataSource.class)).isNotSameAs(second.context.getBean(DataSource.class));
        assertThat(first.context.getBean(PaymentServiceImpl.OwnerLocks.class))
                .isNotSameAs(second.context.getBean(PaymentServiceImpl.OwnerLocks.class));
        assertThat(first.context.getEnvironment().getProperty("local.server.port"))
                .isNotNull().isNotEqualTo(second.context.getEnvironment().getProperty("local.server.port"));
    }

    private void installAudit() {
        // 전용 컨테이너에서만 사용한다. 이 스키마와 역할은 Flyway나 운영 DB에 추가하지 않는다.
        admin.execute("CREATE SCHEMA fx_handoff_audit");
        admin.execute("CREATE ROLE fx_no_read NOLOGIN");
        admin.execute("CREATE ROLE fx_no_write NOLOGIN");
        admin.execute("GRANT SELECT ON payment_fx_quote TO fx_no_write");
        admin.execute("GRANT INSERT, UPDATE ON payment_fx_quote TO fx_no_read");
        admin.execute("""
                CREATE TABLE fx_handoff_audit.transitions(
                    attempt_id uuid, old_cents bigint, new_cents bigint, observed_at timestamptz,
                    as_of date, changed boolean)
                """);
        admin.execute("CREATE TABLE fx_handoff_audit.slow(attempt_id uuid PRIMARY KEY)");
        admin.execute("""
                CREATE FUNCTION fx_handoff_audit.note() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF EXISTS(SELECT 1 FROM fx_handoff_audit.slow WHERE attempt_id = NEW.attempt_id) THEN
                        PERFORM pg_sleep(2);
                    END IF;
                    INSERT INTO fx_handoff_audit.transitions VALUES (
                        NEW.attempt_id, OLD.provider_amount_minor, NEW.provider_amount_minor, clock_timestamp(),
                        NEW.fx_rate_as_of, OLD.provider_amount_minor IS NOT NULL);
                    RETURN NEW;
                END $$
                """);
        admin.execute("""
                CREATE TRIGGER fx_note AFTER UPDATE ON payment_attempt FOR EACH ROW
                WHEN ((OLD.provider_amount_minor, OLD.provider_currency, OLD.fx_rate_won_per_usd,
                        OLD.fx_rate_source, OLD.fx_rate_as_of)
                  IS DISTINCT FROM (NEW.provider_amount_minor, NEW.provider_currency, NEW.fx_rate_won_per_usd,
                        NEW.fx_rate_source, NEW.fx_rate_as_of))
                EXECUTE FUNCTION fx_handoff_audit.note()
                """);
    }

    Node restart(int id, int offsetSeconds, String mode) {
        stop(id);
        Node node = new Node(id);
        nodes[id - 1] = node;
        Map<String, Object> props = new LinkedHashMap<>();
        paypalTestProperties((key, supplier) -> props.put(key, supplier.get()));
        props.put("atlas.payment.bok-ecos.base-url", ecos.url("/").toString());
        props.put("atlas.payment.paypal.capture-base-url", props.get("atlas.payment.paypal.base-url"));
        for (String key : List.of("atlas.payment.bok-ecos.base-url", "atlas.payment.paypal.base-url",
                "atlas.payment.paypal.capture-base-url", "PAYPAL_BASE_URL")) {
            URI url = URI.create(props.get(key).toString());
            assertThat(url.getScheme()).isEqualTo("http");
            assertThat(url.getHost()).isIn(LOOPBACK);
            assertThat(url.getPort()).isPositive();
        }
        props.put("atlas.payment.exchange-rate.provider", "bok-ecos");
        props.put("atlas.payment.fx.shared-mode", mode);
        props.put("atlas.payment.fx.cache-ttl", "PT60S");
        props.put("atlas.payment.fx.max-stale", "PT10M");
        props.put("atlas.payment.fx.failure-backoff", "PT15S");
        props.put("atlas.admission.expiry-poll-interval", "PT24H");
        props.put("atlas.orders.expiry-poll-interval", "PT24H");
        props.put("atlas.payment.recovery.worker.enabled", false);
        props.put("atlas.payment.paypal.webhook-retry.worker.enabled", false);
        props.put("atlas.scheduling.enabled", false);
        props.put("atlas.order-inventory-reservation.enabled", false);
        props.put("atlas.order-inventory-reservation.async-submit", false);
        props.put("atlas.security.jwt.allow-ephemeral-key", true);
        props.put("atlas.llm.enabled", false);
        props.put("atlas.payment.paypal.payouts.enabled", false);
        props.put("spring.datasource.url", database.getJdbcUrl());
        props.put("spring.datasource.username", database.getUsername());
        props.put("spring.datasource.password", database.getPassword());
        props.put("spring.datasource.hikari.maximum-pool-size", 10);
        props.put("spring.datasource.hikari.connection-init-sql", "SET application_name = 'fx_node_" + id + "'");
        props.put("spring.flyway.enabled", admin.queryForObject("SELECT to_regclass('payment_fx_quote') IS NULL",
                Boolean.class));
        props.put("spring.flyway.url", database.getJdbcUrl());
        props.put("spring.flyway.user", database.getUsername());
        props.put("spring.flyway.password", database.getPassword());
        props.put("spring.flyway.postgresql.transactional-lock", false);
        props.put("spring.main.banner-mode", "off");
        props.put("server.address", "127.0.0.1");
        props.put("server.port", 0);
        props.put("management.server.address", "127.0.0.1");
        props.put("management.server.port", 0);
        if (scrapeMetrics) {
            props.put("management.endpoints.web.exposure.include", "health,prometheus");
            props.put("management.prometheus.metrics.export.enabled", true);
        }
        props.put("logging.level.root", "WARN");
        node.context = new SpringApplicationBuilder(AtlasApplication.class).web(WebApplicationType.SERVLET)
                .registerShutdownHook(false)
                .initializers(context -> {
                    context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("fxHandoff", props));
                    context.addBeanFactoryPostProcessor(factory -> {
                        // 기준선에만 Clock 의존성이 있다. 후보에는 벽시계를 주입하지 않는다.
                        boolean hasClock = Arrays.stream(CachingExchangeRateProvider.class.getConstructors())
                                .filter(ctor -> ctor.isAnnotationPresent(Autowired.class))
                                .anyMatch(ctor -> ctor.getParameterTypes()[1] == Clock.class);
                        if (hasClock) {
                            factory.getBeanDefinition("cachingExchangeRateProvider").getConstructorArgumentValues()
                                    .addIndexedArgumentValue(1, Clock.offset(Clock.systemUTC(),
                                            Duration.ofSeconds(offsetSeconds)));
                        }
                        factory.addBeanPostProcessor(node);
                    });
                }).run();
        event("start", id, "clock_offset_s", offsetSeconds, "mode", mode);
        return node;
    }

    Node node(int id) {
        return nodes[id - 1];
    }

    void exposeScrapeTargets() throws IOException {
        assertThat(scrapeMetrics).isTrue();
        var targets = new ArrayList<Map<String, Object>>();
        for (Node node : nodes) {
            Integer port = node.context.getEnvironment().getProperty("local.management.port", Integer.class);
            assertThat(port).isPositive();
            targets.add(Map.of("targets", List.of("127.0.0.1:" + port),
                    "labels", Map.of("node", "node-" + node.id)));
        }
        create("prometheus-targets.json", JSON.writeValueAsString(targets));
    }

    void stop(int id) {
        Node prior = nodes[id - 1];
        if (prior != null && prior.context != null) prior.context.close();
        nodes[id - 1] = null;
    }

    void scenario(String name) {
        scenario = name;
        event("begin", 0, "observed", dbNow().toString());
    }

    void reply(Reply next) {
        reply = next;
    }

    int requests() {
        return ecos.getRequestCount();
    }

    Instant dbNow() {
        return admin.queryForObject("SELECT clock_timestamp()", Timestamp.class).toInstant();
    }

    Instant seed(int seconds, int retrySeconds) {
        return admin.queryForObject("""
                INSERT INTO payment_fx_quote(id, won_per_usd, source, as_of_date, fetched_at, retry_not_before, updated_at)
                VALUES (1, 1332.4, ?, ?, clock_timestamp() - (? * interval '1 second'),
                        CASE WHEN ? > 0 THEN clock_timestamp() + (? * interval '1 second') ELSE NULL END, clock_timestamp())
                ON CONFLICT (id) DO UPDATE SET won_per_usd = EXCLUDED.won_per_usd, source = EXCLUDED.source,
                    as_of_date = EXCLUDED.as_of_date, fetched_at = EXCLUDED.fetched_at,
                    retry_not_before = EXCLUDED.retry_not_before, updated_at = EXCLUDED.updated_at
                RETURNING fetched_at, clock_timestamp() AS observed
                """, (result, row) -> {
            Instant fetched = result.getTimestamp("fetched_at").toInstant();
            event("synthetic_success", 0, "fetched", fetched.toString(),
                    "observed", result.getTimestamp("observed").toInstant().toString(), "retry_s", retrySeconds);
            return fetched;
        }, SOURCE, LocalDate.now(SEOUL), seconds, retrySeconds, retrySeconds);
    }

    Instant fetched() {
        return admin.queryForObject("SELECT fetched_at FROM payment_fx_quote WHERE id=1", Timestamp.class).toInstant();
    }

    void create(String file, String first) throws IOException {
        Files.writeString(out.resolve(file), first + "\n", StandardOpenOption.CREATE_NEW);
    }

    synchronized void append(String file, String line) {
        try {
            Files.writeString(out.resolve(file), line + "\n", StandardOpenOption.APPEND);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    synchronized void event(String type, int node, Object... pairs) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("case", scenario);
        data.put("arm", arm);
        data.put("node", node);
        data.put("event", type);
        data.put("tick_ns", System.nanoTime());
        for (int i = 0; i < pairs.length; i += 2) data.put(pairs[i].toString(), pairs[i + 1]);
        append("events.jsonl", JSON.writeValueAsString(data));
    }

    void timing(int node, String operation, long elapsed, int rows) {
        append("calls.csv", scenario + "," + node + "," + operation + "," + elapsed + "," + rows);
    }

    void decision(Map<String, Object> result) throws IOException {
        create("decision.json", JSON.writeValueAsString(result));
    }

    @Override
    public void close() throws IOException {
        try {
            stop(2);
        } finally {
            try {
                stop(1);
            } finally {
                try {
                    ecos.close();
                } finally {
                    database.close();
                }
            }
        }
    }

    enum Reply {
        Q0, Q1, DOWN, DELAYED, TIMEOUT, DISCONNECT, EMPTY, INVALID, TOO_OLD;

        MockResponse response() {
            MockResponse response = new MockResponse().addHeader("Content-Type", "application/json");
            return switch (this) {
                case DOWN -> response.setResponseCode(503);
                case DELAYED -> response.setHeadersDelay(2, TimeUnit.SECONDS).setResponseCode(503);
                case TIMEOUT -> response.setHeadersDelay(4, TimeUnit.SECONDS).setResponseCode(503);
                case DISCONNECT -> response.setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST);
                case EMPTY -> response.setBody("{}");
                default -> {
                    String date = LocalDate.now(SEOUL).minusDays(this == TOO_OLD ? 8 : 0)
                            .format(DateTimeFormatter.BASIC_ISO_DATE);
                    String value = this == INVALID ? "0" : this == Q1 ? "1340" : "1332.4";
                    yield response.setBody("{\"StatisticSearch\":{\"row\":[{\"TIME\":\"" + date
                            + "\",\"DATA_VALUE\":\"" + value + "\"}]}}");
                }
            };
        }
    }

    enum Fault { NONE, READ_DENIED, WRITE_DENIED, WRITE_ACK, COMMIT_ACK }

    static final class Gate {
        final CountDownLatch arrived = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        void await() throws InterruptedException {
            assertThat(arrived.await(15, TimeUnit.SECONDS)).as("주입 장벽 미진입").isTrue();
        }

        void hold() throws InterruptedException {
            arrived.countDown();
            assertThat(release.await(15, TimeUnit.SECONDS)).as("장벽 해제 누락").isTrue();
        }
    }

    final class Node implements BeanPostProcessor {
        final int id;
        final AtomicInteger sql = new AtomicInteger();
        final AtomicInteger injected = new AtomicInteger();
        volatile Fault fault = Fault.NONE;
        volatile Gate afterRead;
        volatile Gate beforeWrite;
        volatile Gate beforeLock;
        private ConfigurableApplicationContext context;

        Node(int id) {
            this.id = id;
        }

        CachingExchangeRateProvider cache() {
            return context.getBean(CachingExchangeRateProvider.class);
        }

        PaymentService payments() {
            return context.getBean(PaymentService.class);
        }

        OrderService orders() {
            return context.getBean(OrderService.class);
        }

        FxConversionService fx() {
            return context.getBean(FxConversionService.class);
        }

        UUID order() {
            var sellers = context.getBean(SellerService.class);
            var products = context.getBean(ProductService.class);
            var campaigns = context.getBean(CampaignService.class);
            var admission = context.getBean(AdmissionService.class);
            UUID seller = sellers.createSeller().sellerId();
            String sku = "fx-" + UUID.randomUUID();
            var product = products.createProduct(seller, new ProductRequest.CreateProduct("FX handoff", null));
            products.registerSku(seller, product.productId(), new ProductRequest.RegisterSellerSku(sku, 17_200, 10));
            admission.configureSellerSkuPolicy(new AdmissionRequest.ConfigureSellerSkuPolicy(seller, sku, 5));
            var campaign = campaigns.open(
                    campaigns.create(new AdmissionRequest.CreateCampaign(seller, sku, Duration.ofMinutes(5))).campaignId());
            var ticket = admission.join(new AdmissionRequest.JoinQueue(campaign.campaignId(), campaign.skuId(),
                    "fx-buyer-" + UUID.randomUUID(), "fx-key-" + UUID.randomUUID()));
            return orders().startCheckout(campaign.campaignId(), ticket.ticketId()).orderId();
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String name) {
            if (bean instanceof DataSource source && name.equals("dataSource")) {
                return new DelegatingDataSource(source) {
                    @Override
                    public Connection getConnection() throws SQLException {
                        return instrument(super.getConnection());
                    }

                    @Override
                    public Connection getConnection(String username, String password) throws SQLException {
                        return instrument(super.getConnection(username, password));
                    }
                };
            }
            if (bean instanceof BokEcosExchangeRateProvider) {
                ProxyFactory proxy = new ProxyFactory(bean);
                proxy.setProxyTargetClass(true);
                proxy.addAdvice((MethodInterceptor) invocation -> {
                    if (!invocation.getMethod().getName().equals("latestUsdKrwRate")) return invocation.proceed();
                    Instant before = dbNow();
                    long start = System.nanoTime();
                    int success = 0;
                    try {
                        Object quote = invocation.proceed();
                        if (quote != null) success = successes.incrementAndGet();
                        return quote;
                    } finally {
                        timing(id, "delegate", System.nanoTime() - start, success == 0 ? 0 : 1);
                        event("delegate", id, "before", before.toString(), "after", dbNow().toString(),
                                "success_serial", success);
                    }
                });
                return proxy.getProxy();
            }
            return bean;
        }

        private Connection instrument(Connection raw) {
            AtomicBoolean pending = new AtomicBoolean();
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                        Object result = invoke(raw, method, args);
                        if (method.getName().equals("commit") && pending.compareAndSet(true, false)) {
                            fault = Fault.NONE;
                            injected.incrementAndGet();
                            throw new SQLException("Synthetic lost commit acknowledgement", "08006");
                        }
                        if (method.getName().equals("createStatement") && result instanceof Statement plain) {
                            return Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[] {Statement.class},
                                    (ref, call, params) -> {
                                        if (call.getName().startsWith("execute") && params != null
                                                && params[0] instanceof String query) {
                                            return execute(raw, plain, query.toLowerCase(Locale.ROOT).strip(), pending,
                                                    call, params);
                                        }
                                        return invoke(plain, call, params);
                                    });
                        }
                        if (method.getName().equals("prepareStatement") && result instanceof PreparedStatement ps) {
                            String sqlText = ((String) args[0]).toLowerCase(Locale.ROOT).strip();
                            if (sqlText.contains("payment_fx_quote") || sqlText.contains("payment_attempt")
                                    || sqlText.contains("clock_timestamp()")) {
                                return instrumentStatement(raw, ps, sqlText, pending);
                            }
                        }
                        return result;
                    });
        }

        private PreparedStatement instrumentStatement(Connection raw, PreparedStatement statement, String sqlText,
                AtomicBoolean pending) {
            return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
                    new Class<?>[] {PreparedStatement.class}, (proxy, method, args) -> {
                        if (!method.getName().startsWith("execute")) return invoke(statement, method, args);
                        return execute(raw, statement, sqlText, pending, method, args);
                    });
        }

        private Object execute(Connection raw, Statement statement, String sqlText, AtomicBoolean pending,
                Method method, Object[] args) throws Throwable {
            boolean shared = sqlText.contains("payment_fx_quote");
            boolean read = shared && sqlText.startsWith("select");
            boolean update = sqlText.startsWith("update payment_attempt") && sqlText.contains("provider_amount_minor");
            boolean lock = sqlText.contains("payment_attempt") && sqlText.contains(" for ")
                    && sqlText.startsWith("select");
            boolean clockRead = sqlText.startsWith("select clock_timestamp()");
            if (shared || clockRead) sql.incrementAndGet();
            if (shared && !read && beforeWrite != null) beforeWrite.hold();
            if (lock && beforeLock != null) beforeLock.hold();
            boolean denyRead = read && fault == Fault.READ_DENIED;
            boolean denyWrite = shared && !read && fault == Fault.WRITE_DENIED;
            if (denyRead || denyWrite) {
                assertThat(raw.getAutoCommit()).isTrue();
                try (var role = raw.createStatement()) {
                    role.execute(denyRead ? "SET ROLE fx_no_read" : "SET ROLE fx_no_write");
                }
            }
            long start = System.nanoTime();
            int changes = -1;
            try {
                Object result = invoke(statement, method, args);
                if (result instanceof Integer number) changes = number;
                if (read && afterRead != null) afterRead.hold();
                if (shared && !read && fault == Fault.WRITE_ACK) {
                    assertThat(raw.getAutoCommit()).isTrue();
                    fault = Fault.NONE;
                    injected.incrementAndGet();
                    throw new SQLException("Synthetic lost write acknowledgement", "08006");
                }
                if (update && fault == Fault.COMMIT_ACK) pending.set(true);
                return result;
            } catch (SQLException failure) {
                if ("42501".equals(failure.getSQLState()) && (denyRead || denyWrite)) injected.incrementAndGet();
                event("sql_error", id, "state", failure.getSQLState());
                throw failure;
            } finally {
                if (denyRead || denyWrite) {
                    try (var reset = raw.createStatement()) {
                        reset.execute("RESET ROLE");
                    }
                }
                if (shared || lock || update || clockRead) {
                    String type = shared ? (read ? "shared_read" : "shared_write")
                            : lock ? "attempt_lock" : clockRead ? "db_time" : "flush";
                    timing(id, type, System.nanoTime() - start, changes);
                }
            }
        }
    }

    private static Object invoke(Object raw, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(raw, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }
}
