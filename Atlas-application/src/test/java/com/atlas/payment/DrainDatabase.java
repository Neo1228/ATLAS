package com.atlas.payment;

import static com.atlas.payment.PaymentDrainNode.check;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports.Binding;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** 실행 태그가 붙은 컨테이너 하나에서 셀별 DB 복제. 외부 DB 및 다른 시험의 공유 컨테이너와 격리한다. */
final class DrainDatabase implements AutoCloseable {
    private static final String IMAGE = "postgres:18.6";
    private static final String TEMPLATE = "atlas_drain_template";
    private final PostgreSQLContainer container;
    private final Endpoint admin;
    private int sequence;

    record Endpoint(String url, String user, String password) {
        // 기본 record 출력에도 시험용 자격 증명 미노출.
        @Override
        public String toString() {
            return "isolated drain database";
        }

        JdbcTemplate jdbc() {
            return new JdbcTemplate(new DriverManagerDataSource(url, user, password));
        }

        Endpoint database(String name) {
            check(name.matches("atlas_drain_[a-z0-9_]+"), "unsafe database name");
            return new Endpoint(url.replaceFirst("/atlas_drain(?=\\?|$)", "/" + name), user, password);
        }
    }

    DrainDatabase(String tag) {
        check(tag.matches("drain1337[a-f0-9]{12}"), "invalid owner");
        check("true".equals(System.getenv("TESTCONTAINERS_RYUK_DISABLED"))
                && "true".equals(System.getenv("TESTCONTAINERS_CHECKS_DISABLE")), "unlabelled helper disabled");
        DockerClientFactory.instance().client().inspectImageCmd(IMAGE).exec();
        container = new PostgreSQLContainer(IMAGE)
                .withDatabaseName("atlas_drain").withUsername("atlas_drain").withPassword(UUID.randomUUID().toString())
                .withLabel("atlasexp", tag).withImagePullPolicy(image -> false).withReuse(false)
                .withCreateContainerCmdModifier(cmd -> Objects.requireNonNull(cmd.getHostConfig())
                        .withPortBindings(new PortBinding(Binding.bindIp("127.0.0.1"), ExposedPort.tcp(5432))));
        try {
            container.start();
            check(container.getJdbcUrl().matches("jdbc:postgresql://(127[.]0[.]0[.]1|localhost):[0-9]+"
                    + "/atlas_drain(\\?.*)?"), "non-loopback database");
            admin = new Endpoint(container.getJdbcUrl(), container.getUsername(), container.getPassword());
            admin.jdbc().execute("CREATE DATABASE " + TEMPLATE);
            Endpoint template = admin.database(TEMPLATE);
            Flyway.configure().dataSource(template.url(), template.user(), template.password())
                    .locations("classpath:db/migration")
                    .configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
                    .load().migrate();
        } catch (RuntimeException | Error startupFailure) {
            try {
                close();
            } catch (RuntimeException cleanupFailure) {
                startupFailure.addSuppressed(cleanupFailure);
            }
            throw startupFailure;
        }
    }

    Endpoint next() {
        String name = "atlas_drain_cell_" + (++sequence);
        admin.jdbc().execute("CREATE DATABASE " + name + " TEMPLATE " + TEMPLATE);
        return admin.database(name);
    }

    @Override
    public void close() {
        container.close();
    }
}
