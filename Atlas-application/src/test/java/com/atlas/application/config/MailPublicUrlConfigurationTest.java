package com.atlas.application.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

class MailPublicUrlConfigurationTest {
    @Test
    void mailPublicBaseUrlFallsBackToComposePublicBaseUrl() throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().addFirst(new MapPropertySource("test",
                Map.of("ATLAS_PUBLIC_BASE_URL", "http://127.0.0.1:18080")));
        for (PropertySource<?> source : new YamlPropertySourceLoader()
                .load("production", new FileSystemResource("src/main/resources/application.yml"))) {
            environment.getPropertySources().addLast(source);
        }

        assertThat(environment.getProperty("atlas.account.mail.public-base-url"))
                .isEqualTo("http://127.0.0.1:18080");
    }
}
