package com.atlas.application.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.atlas.application.service.PaymentRecoveryScheduler;
import com.atlas.application.service.SubscriptionBillingScheduler;
import com.atlas.order.service.ExpirySweepLockStatistics;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

class BillingRecoveryWiringTest {
    @Test
    void productionAnnotationsResolveToDistinctManualSingleThreadPools(TestReporter reporter) throws Exception {
        Scheduled recovery = PaymentRecoveryScheduler.class.getMethod("poll").getAnnotation(Scheduled.class);
        Scheduled billing = SubscriptionBillingScheduler.class.getMethod("billDue").getAnnotation(Scheduled.class);
        assertThat(recovery.scheduler()).isEqualTo("paymentRecoveryTaskScheduler");
        assertThat(billing.scheduler()).isEqualTo("subscriptionBillingTaskScheduler");
        assertThat(billing.fixedDelayString()).isEqualTo("${atlas.subscription.billing.poll-interval:PT1M}");
        assertThat(recovery.fixedDelayString()).isEqualTo("${atlas.payment.recovery.poll-interval:PT1S}");
        reporter.publishEntry("production→experiment", "auto on→off; billing disabled/60s→enabled/10s; "
                + "recovery registration 30s→0s; starts S/S+4s; A shares recovery, B keeps separate pools");
        new ApplicationContextRunner()
                .withUserConfiguration(SchedulingConfiguration.class)
                .withBean(ExpirySweepLockStatistics.class, () -> mock(ExpirySweepLockStatistics.class))
                .withPropertyValues("atlas.scheduling.enabled=false")
                .run(context -> {
                    assertThat(context).doesNotHaveBean(ScheduledAnnotationBeanPostProcessor.class);
                    var paymentPool = context.getBean(recovery.scheduler(), ThreadPoolTaskScheduler.class);
                    var billingPool = context.getBean(billing.scheduler(), ThreadPoolTaskScheduler.class);
                    assertThat(paymentPool).isNotSameAs(billingPool);
                    assertThat(paymentPool.getScheduledThreadPoolExecutor().getCorePoolSize()).isOne();
                    assertThat(billingPool.getScheduledThreadPoolExecutor().getCorePoolSize()).isOne();
                    Future<String> first = paymentPool.submit(() -> Thread.currentThread().getName());
                    Future<String> second = billingPool.submit(() -> Thread.currentThread().getName());
                    assertThat(first.get(5, TimeUnit.SECONDS)).startsWith("atlas-payment-recovery-");
                    assertThat(second.get(5, TimeUnit.SECONDS)).startsWith("atlas-subscription-billing-");
                });
    }
}
