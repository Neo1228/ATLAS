package com.atlas.application.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;

class SchedulingConfigurationTest {
    /** 읽기 모델 JVM(정산 조회 투영, 상품 검색)은 이 스위치로 @Scheduled worker 전체를 끈다. 기본은 켜짐이다. */
    @Test
    void scheduledWorkersAreOnByDefaultAndOffWithTheSchedulingSwitch() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(SchedulingConfiguration.TaskSchedulers.class);

        runner.run(context -> assertThat(context).hasSingleBean(ScheduledAnnotationBeanPostProcessor.class));
        runner.withPropertyValues("atlas.scheduling.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(ScheduledAnnotationBeanPostProcessor.class));
    }
}
