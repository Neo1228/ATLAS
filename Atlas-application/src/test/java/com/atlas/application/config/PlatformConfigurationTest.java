package com.atlas.application.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

class PlatformConfigurationTest {
    @Test
    void readinessProbeIncludesDatabaseHealth() throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        for (PropertySource<?> source : new YamlPropertySourceLoader()
                .load("observability", new FileSystemResource("src/main/resources/application-observability.yml"))) {
            environment.getPropertySources().addLast(source);
        }

        assertThat(environment.getProperty("management.endpoint.health.group.readiness.include"))
                .isEqualTo("readinessState,db");
    }

    @Test
    void gracefulShutdownAndReadinessAreConfigured() throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        for (PropertySource<?> source : new YamlPropertySourceLoader()
                .load("production", new FileSystemResource("src/main/resources/application.yml"))) {
            environment.getPropertySources().addLast(source);
        }
        for (PropertySource<?> source : new YamlPropertySourceLoader()
                .load("observability", new FileSystemResource("src/main/resources/application-observability.yml"))) {
            environment.getPropertySources().addLast(source);
        }

        assertThat(environment.getProperty("server.shutdown")).isEqualTo("graceful");
        assertThat(environment.getProperty("spring.lifecycle.timeout-per-shutdown-phase")).isNotBlank();
        assertThat(environment.getProperty("management.endpoint.health.probes.enabled")).isEqualTo("true");
        assertThat(environment.getProperty("management.endpoint.health.group.readiness.include"))
                .isEqualTo("readinessState,db");
        assertThat(environment.getProperty("spring.datasource.url"))
                .contains("tcpKeepAlive=true")
                .contains("connectTimeout=2");
    }

    @Test
    void notificationAuditConcurrencyAndDlqAllowedTopicsAreConfigured() throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        for (PropertySource<?> source : new YamlPropertySourceLoader()
                .load("production", new FileSystemResource("src/main/resources/application.yml"))) {
            environment.getPropertySources().addLast(source);
        }

        assertThat(environment.getProperty("atlas.notification.consumer.audit-concurrency")).isEqualTo("1");
        assertThat(environment.getProperty("atlas.event-dlq.allowed-topics"))
                .contains("atlas.notification.events")
                .contains("atlas.audit.events");
        assertThat(environment.getProperty("atlas.notification.consumer.inbox-lease")).isEqualTo("PT2M");
        assertThat(environment.getProperty("atlas.notification.consumer.max-poll-interval")).isEqualTo("PT5M");
        assertThat(environment.getProperty("spring.mail.properties.mail.smtp.auth")).isEqualTo("false");
        assertThat(environment.getProperty("spring.mail.properties.mail.smtp.quitwait")).isEqualTo("false");
    }

    @Test
    void catalogCacheRedisCommandTimeoutIsBounded() throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        for (PropertySource<?> source : new YamlPropertySourceLoader()
                .load("production", new FileSystemResource("src/main/resources/application.yml"))) {
            environment.getPropertySources().addLast(source);
        }

        assertThat(environment.getProperty("atlas.catalog.cache.command-timeout")).isEqualTo("PT0.2S");
    }
}
