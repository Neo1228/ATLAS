package com.atlas.application.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.application.service.CheckoutFinalizationScheduler;
import com.atlas.application.service.LocationReservationScheduler;
import com.atlas.application.service.LocationRestockScheduler;
import com.atlas.application.service.PayPalWebhookRetryScheduler;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.TestReporter;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

class SchedulingConfigurationTest {
    @Test
    void longRunningRecoveryQueuesHaveSeparateBoundedSchedulers() throws Exception {
        SchedulingConfiguration configuration = new SchedulingConfiguration();
        var expiry = configuration.taskScheduler();
        var payment = configuration.paymentRecoveryTaskScheduler();
        var orderInventory = configuration.orderInventoryRecoveryTaskScheduler();
        var webhook = configuration.paypalWebhookRetryTaskScheduler();

        assertThat(expiry.getPoolSize()).isEqualTo(4);
        assertThat(payment.getPoolSize()).isEqualTo(1);
        assertThat(orderInventory.getPoolSize()).isEqualTo(3);
        assertThat(webhook.getPoolSize()).isEqualTo(1);
        assertThat(LocationReservationScheduler.class.getMethod("poll")
                .getAnnotation(Scheduled.class).scheduler()).isEqualTo("orderInventoryRecoveryTaskScheduler");
        assertThat(CheckoutFinalizationScheduler.class.getMethod("poll")
                .getAnnotation(Scheduled.class).scheduler()).isEqualTo("orderInventoryRecoveryTaskScheduler");
        assertThat(LocationRestockScheduler.class.getMethod("poll")
                .getAnnotation(Scheduled.class).scheduler()).isEqualTo("orderInventoryRecoveryTaskScheduler");
        assertThat(PayPalWebhookRetryScheduler.class.getMethod("retryDueEvents")
                .getAnnotation(Scheduled.class).scheduler()).isEqualTo("paypalWebhookRetryTaskScheduler");
        expiry.shutdown();
        payment.shutdown();
        orderInventory.shutdown();
        webhook.shutdown();
    }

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
