package com.atlas.ai.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

class LlmConfigurationContextTest {

    @Test
    void bindsPropertiesWithDefaultCircuitSettings() {
        new ApplicationContextRunner()
                .withUserConfiguration(LlmConfiguration.class)
                .withBean(RestClient.Builder.class, RestClient::builder)
                .withBean(ObjectMapper.class, () -> JsonMapper.builder().build())
                .run(context -> assertThat(context).hasNotFailed());
    }
}
