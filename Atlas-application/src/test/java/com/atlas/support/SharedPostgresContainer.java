package com.atlas.support;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports.Binding;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 한 테스트 JVM에서 PostgreSQL 컨테이너 하나를 공유하고, 테스트 클래스마다 독립 database를 만든다.
 *
 * <p>기존 통합 테스트는 클래스마다 새 컨테이너와 Flyway migration을 실행해 테스트 클래스 수만큼 컨테이너를 띄웠다.
 * 이 컨테이너는 첫 시작 때만 Docker 컨테이너를 띄우고, 이후 클래스에는 새 database를 만들어 서로의 schema와 데이터를
 * 섞지 않는다. Spring 컨텍스트는 여전히 클래스마다 새로 뜨고 {@link ContainerBoundContextCloser}가 클래스 종료 뒤 닫는다.
 *
 * <p>기본 연결은 test 사용자이고, `.withUsername("atlas")`를 쓰는 테스트를 위해 atlas superuser 역할도 만든다.
 * 컨테이너는 JVM이 끝날 때 정리한다.
 */
public final class SharedPostgresContainer extends PostgreSQLContainer {
    private static final Object START_LOCK = new Object();
    private static final AtomicInteger DATABASE_SEQUENCE = new AtomicInteger();
    private static final Set<String> ROLES = ConcurrentHashMap.newKeySet();
    private static final String TEMPLATE_DATABASE = "atlas_test_template";
    private static PostgreSQLContainer shared;

    private String requestedDatabase = "test";
    private String requestedUsername = "test";
    private String requestedPassword = "test";
    private String database;
    private boolean started;
    private boolean useTemplate = true;

    private SharedPostgresContainer() {
        super("postgres:18.6");
    }

    public static SharedPostgresContainer create() {
        return new SharedPostgresContainer();
    }

    /** Flyway migration을 직접 실행하는 테스트용 빈 database. */
    public static SharedPostgresContainer createEmpty() {
        SharedPostgresContainer container = new SharedPostgresContainer();
        container.useTemplate = false;
        return container;
    }

    @Override
    public SharedPostgresContainer withDatabaseName(String name) {
        this.requestedDatabase = name;
        return this;
    }

    @Override
    public SharedPostgresContainer withUsername(String name) {
        this.requestedUsername = name;
        return this;
    }

    @Override
    public SharedPostgresContainer withPassword(String password) {
        this.requestedPassword = password;
        return this;
    }

    @Override
    public synchronized void start() {
        if (started) return;
        ensureShared();
        String nextDatabase = "atlas_" + requestedDatabase.replaceAll("[^A-Za-z0-9_]", "_") + "_"
                + DATABASE_SEQUENCE.incrementAndGet();
        try (Connection connection = DriverManager.getConnection(
                shared.getJdbcUrl(), shared.getUsername(), shared.getPassword());
                Statement statement = connection.createStatement()) {
            ensureRole(statement);
            String template = useTemplate ? " TEMPLATE \"" + TEMPLATE_DATABASE + "\"" : "";
            statement.execute("CREATE DATABASE \"" + nextDatabase + "\" OWNER \"" + requestedUsername + "\"" + template);
        } catch (SQLException exception) {
            throw new IllegalStateException("공유 PostgreSQL 테스트 database 생성 실패: " + nextDatabase, exception);
        }
        this.database = nextDatabase;
        this.started = true;
    }

    @Override
    public void stop() {
        // 공유 컨테이너는 JVM 종료 훅에서 정리한다. 클래스마다 container를 stop하면 공유 DB가 사라진다.
    }

    @Override
    public boolean isRunning() {
        return started;
    }

    @Override
    public String getJdbcUrl() {
        String current = databaseName();
        String base = shared().getJdbcUrl();
        int slash = base.lastIndexOf('/');
        int query = base.indexOf('?', slash);
        String suffix = query >= 0 ? base.substring(query) : "";
        return base.substring(0, slash + 1) + current + suffix;
    }

    @Override
    public String getDatabaseName() {
        return databaseName();
    }

    @Override
    public String getUsername() {
        return requestedUsername;
    }

    @Override
    public String getPassword() {
        return requestedPassword;
    }

    private String databaseName() {
        if (!started) start();
        return database;
    }

    private void ensureRole(Statement statement) throws SQLException {
        if ("test".equals(requestedUsername) || !ROLES.add(requestedUsername)) return;
        if (!requestedUsername.matches("[A-Za-z0-9_]+")) {
            throw new IllegalArgumentException("지원하지 않는 test PostgreSQL 사용자: " + requestedUsername);
        }
        String password = requestedPassword.replace("'", "''");
        statement.execute("CREATE ROLE \"" + requestedUsername + "\" LOGIN SUPERUSER PASSWORD '" + password + "'");
    }

    private static PostgreSQLContainer shared() {
        synchronized (START_LOCK) {
            if (shared == null) {
                PostgreSQLContainer container = new PostgreSQLContainer("postgres:18.6")
                        .withDatabaseName("postgres")
                        .withUsername("test")
                        .withPassword("test");
                String verificationScope = System.getenv("ATLAS_TEST_LOOPBACK_SCOPE");
                if (verificationScope != null) {
                    if (!verificationScope.matches("atlasexp-[a-zA-Z0-9-]{8,63}")) {
                        throw new IllegalArgumentException("유효하지 않은 로컬 검증 실행 이름");
                    }
                    container.withLabel("atlasexp", verificationScope)
                            .withReuse(false)
                            .withCreateContainerCmdModifier(command -> command.getHostConfig().withPortBindings(
                                    new PortBinding(Binding.bindIpAndPort("127.0.0.1", 0), ExposedPort.tcp(5432))));
                } else {
                    String owner = System.getenv("ATLAS_TEST_POSTGRES_OWNER");
                    if (owner != null && !owner.isBlank()) {
                        if (!owner.matches("atlasexp-[a-z0-9-]{1,60}")) {
                            throw new IllegalStateException("잘못된 PostgreSQL 테스트 소유 라벨");
                        }
                        container.withLabel("atlasexp", owner);
                    }
                }
                container.start();
                migrateTemplate(container);
                Runtime.getRuntime().addShutdownHook(new Thread(container::stop, "shared-postgres-cleanup"));
                shared = container;
            }
            return shared;
        }
    }

    private static void ensureShared() {
        shared();
    }

    private static void migrateTemplate(PostgreSQLContainer container) {
        String adminUrl = container.getJdbcUrl();
        try (Connection connection = DriverManager.getConnection(
                adminUrl, container.getUsername(), container.getPassword());
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE \"" + TEMPLATE_DATABASE + "\"");
        } catch (SQLException exception) {
            throw new IllegalStateException("공유 PostgreSQL template database 생성 실패", exception);
        }
        String templateUrl = replaceDatabase(adminUrl, TEMPLATE_DATABASE);
        Flyway.configure()
                .dataSource(templateUrl, container.getUsername(), container.getPassword())
                .locations("classpath:db/migration")
                .configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
                .load()
                .migrate();
    }

    private static String replaceDatabase(String url, String database) {
        int slash = url.lastIndexOf('/');
        int query = url.indexOf('?', slash);
        String suffix = query >= 0 ? url.substring(query) : "";
        return url.substring(0, slash + 1) + database + suffix;
    }
}
