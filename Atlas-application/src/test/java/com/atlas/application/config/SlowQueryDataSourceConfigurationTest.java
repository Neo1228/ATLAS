package com.atlas.application.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.atlas.payment.PayPalIntegrationTestSupport;
import com.atlas.support.SharedPostgresContainer;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.List;
import javax.sql.DataSource;
import net.ttddyy.dsproxy.support.ProxyDataSource;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
@Testcontainers
@SpringBootTest(properties = "ATLAS_DB_SLOW_QUERY_THRESHOLD_MS=200")
class SlowQueryDataSourceConfigurationTest extends PayPalIntegrationTestSupport {

    private static final String THRESHOLD_ENV = "ATLAS_DB_SLOW_QUERY_THRESHOLD_MS";
    private static final Logger LOGGER = (Logger) LoggerFactory.getLogger(SlowQueryDataSourceConfiguration.class);

    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create()
            .withDatabaseName("atlas")
            .withUsername("atlas")
            .withPassword("atlas");

    @Autowired private DataSource applicationDataSource;
    @Autowired private MeterRegistry meterRegistry;

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
    }

    @Test
    void applicationDataSourcePreservesHikariMetricsWhenSlowQueryDetectionIsEnabled() throws Exception {
        assertThat(applicationDataSource).isInstanceOf(ProxyDataSource.class);
        assertThat(applicationDataSource.unwrap(HikariDataSource.class)).isNotNull();
        try (Connection connection = applicationDataSource.getConnection()) {
            connection.createStatement().execute("SELECT 1");
        }
        assertThat(meterRegistry.find("hikaricp.connections.active").meter()).isNotNull();
    }

    @Test
    void logsSlowPreparedStatementWithRequestIdWithoutBindValuesAndKeepsHikariUnwrapping() throws Exception {
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        LOGGER.addAppender(appender);

        HikariDataSource hikari = new HikariDataSource();
        hikari.setJdbcUrl(POSTGRES.getJdbcUrl());
        hikari.setUsername(POSTGRES.getUsername());
        hikari.setPassword(POSTGRES.getPassword());
        try {
            BeanPostProcessor postProcessor = SlowQueryDataSourceConfiguration.slowQueryDataSourcePostProcessor(
                    new MockEnvironment().withProperty(THRESHOLD_ENV, "200"));
            DataSource dataSource = (DataSource) postProcessor.postProcessAfterInitialization(hikari, "dataSource");

            assertThat(dataSource.unwrap(HikariDataSource.class)).isSameAs(hikari);
            try (Connection connection = dataSource.getConnection()) {
                connection.createStatement().execute("SELECT 1");
                try (PreparedStatement statement = connection.prepareStatement("SELECT pg_sleep(?)")) {
                    statement.setDouble(1, 0.4);
                    MDC.put("requestId", "slow-query-request-123");
                    try {
                        statement.execute();
                    } finally {
                        MDC.remove("requestId");
                    }
                }
            }

            // The appender sits on a shared class logger: under host load, the Spring context's own wrapped
            // datasource and the unscoped `SELECT 1` above can also cross 200 ms and log. Count only this request.
            List<String> slowMessages = appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .filter(message -> message.startsWith("slow_sql requestId=slow-query-request-123 "))
                    .toList();
            assertThat(slowMessages).hasSize(1);
            assertThat(slowMessages.get(0))
                    .contains("requestId=slow-query-request-123", "datasource=dataSource", "elapsed_ms=",
                            "success=true", "statement_count=1")
                    .containsPattern("statement_fingerprint=[0-9a-f]{64}")
                    .doesNotContain("SELECT pg_sleep", "0.4");
        } finally {
            hikari.close();
            LOGGER.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void leavesDataSourceUnwrappedWhenThresholdIsNotConfigured() {
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        LOGGER.addAppender(appender);
        HikariDataSource hikari = new HikariDataSource();
        try {
            BeanPostProcessor postProcessor = SlowQueryDataSourceConfiguration.slowQueryDataSourcePostProcessor(
                    new MockEnvironment());
            assertThat(postProcessor.postProcessAfterInitialization(hikari, "dataSource")).isSameAs(hikari);
            assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage)
                    .contains("slow_sql_detection enabled=false threshold_env=" + THRESHOLD_ENV);
        } finally {
            hikari.close();
            LOGGER.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void rejectsNonPositiveOrMalformedThreshold() {
        assertThatThrownBy(() -> SlowQueryDataSourceConfiguration.slowQueryDataSourcePostProcessor(
                new MockEnvironment().withProperty(THRESHOLD_ENV, "0")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("greater than zero");
        assertThatThrownBy(() -> SlowQueryDataSourceConfiguration.slowQueryDataSourcePostProcessor(
                new MockEnvironment().withProperty(THRESHOLD_ENV, "fast")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("positive integer");
    }
}
