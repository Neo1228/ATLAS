package com.atlas.application.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.atlas.application.security.ServiceTokenAuthorization;
import com.atlas.application.service.ProductChangeEventConsumer;
import com.atlas.catalog.service.ProductSearchService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** 상품 검색 read model의 JVM 역할(ADR-0168): 기본(꺼짐), 색인과 검색을 함께 맡는 JVM, 검색 전용 JVM(EXP-190, #1261). */
class ProductSearchReadModelRoleTest {
    private static final String TOKEN = "role-test-service-token-0123456789abcdef";

    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
            .withBean(Clock.class, Clock::systemUTC)
            .withBean(ProductSearchService.class, () -> mock(ProductSearchService.class))
            .withUserConfiguration(ProductChangeEventConsumer.class, ReadModelServiceTokenConfiguration.class)
            .withPropertyValues("atlas.catalog.search-read-model.service-token=" + TOKEN,
                    "atlas.catalog.search-read-model.consumer.bootstrap-servers=127.0.0.1:1");

    @Test
    void offByDefault() {
        context.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).doesNotHaveBean(ProductChangeEventConsumer.class);
            assertThat(ctx).doesNotHaveBean(ServiceTokenAuthorization.class);
        });
    }

    @Test
    void indexingJvmReadsTheTopicAndOpensTheReindexTrigger() {
        context.withPropertyValues("atlas.catalog.search-read-model.enabled=true").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).hasSingleBean(ProductChangeEventConsumer.class);
            assertThat(ctx).hasSingleBean(ServiceTokenAuthorization.class);
        });
    }

    @Test
    void searchOnlyJvmHasNoConsumerAndNoReindexTrigger() {
        context.withPropertyValues("atlas.catalog.search-read-model.enabled=true",
                "atlas.catalog.search-read-model.search-only=true").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).doesNotHaveBean(ProductChangeEventConsumer.class);
            assertThat(ctx).doesNotHaveBean(ServiceTokenAuthorization.class);
        });
    }
}
