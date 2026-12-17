package com.atlas.application.config;

import com.atlas.order.service.ExpirySweepLockStatistics;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration
public class SchedulingConfiguration {
    /**
     * {@code @Scheduled} worker 전체의 스위치. 읽기 모델 JVM(정산 조회 투영, 상품 검색)처럼 HTTP와 consumer만 쓰는 JVM은
     * {@code atlas.scheduling.enabled=false}로 끈다. 기본은 켜짐이다. 아래 scheduler pool은 그대로 만들어 두므로 끄더라도
     * pool을 주입받는 bean은 영향이 없다.
     */
    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @ConditionalOnProperty(name = "atlas.scheduling.enabled", havingValue = "true", matchIfMissing = true)
    static class TaskSchedulers {
    }

    // Expiry/auth sweep용 기본 풀. 결제 recovery, 주문 재고 recovery, webhook retry는 별도 풀을 쓴다.
    private static final int SCHEDULER_POOL_SIZE = 4;

    @Bean(name = "taskScheduler")
    ThreadPoolTaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(SCHEDULER_POOL_SIZE);
        scheduler.setThreadNamePrefix("atlas-scheduler-");
        waitForInFlightTasks(scheduler);
        return scheduler;
    }

    @Bean(name = "paymentRecoveryTaskScheduler")
    ThreadPoolTaskScheduler paymentRecoveryTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("atlas-payment-recovery-");
        waitForInFlightTasks(scheduler);
        return scheduler;
    }

    /** coordinator·checkout finalizer·환불 재입고를 각각 하나씩 실행하는 격리된 worker pool. */
    @Bean(name = "orderInventoryRecoveryTaskScheduler")
    ThreadPoolTaskScheduler orderInventoryRecoveryTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(3);
        scheduler.setThreadNamePrefix("atlas-order-inventory-recovery-");
        waitForInFlightTasks(scheduler);
        return scheduler;
    }

    /** 결제 결과 process manager 복구는 주문 만료·정산 sweep과 분리한다. */
    @Bean(name = "orderPaymentProcessTaskScheduler")
    ThreadPoolTaskScheduler orderPaymentProcessTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("atlas-order-payment-process-");
        waitForInFlightTasks(scheduler);
        return scheduler;
    }

    /** checkout 결제 process 복구는 다른 주문·결제 worker와 분리한다. */
    @Bean(name = "checkoutPaymentProcessTaskScheduler")
    ThreadPoolTaskScheduler checkoutPaymentProcessTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("atlas-checkout-payment-process-");
        waitForInFlightTasks(scheduler);
        return scheduler;
    }

    /** 환불 process 복구는 결제·주문 worker와 분리한다. */
    @Bean(name = "refundPaymentProcessTaskScheduler")
    ThreadPoolTaskScheduler refundPaymentProcessTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("atlas-refund-payment-process-");
        waitForInFlightTasks(scheduler);
        return scheduler;
    }

    /** 구독청구는 결제 복구와 다른 업무다. 같은 1-thread pool을 공유하면 한쪽 장애가 다른 쪽을 막는다. */
    @Bean(name = "subscriptionBillingTaskScheduler")
    ThreadPoolTaskScheduler subscriptionBillingTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("atlas-subscription-billing-");
        waitForInFlightTasks(scheduler);
        return scheduler;
    }

    /** 원장 드리프트 스캔은 SMTP 알림 전송과 별도 pool에서 실행한다. */
    @Bean(name = "reconciliationScannerTaskScheduler")
    ThreadPoolTaskScheduler reconciliationScannerTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("atlas-reconciliation-scanner-");
        waitForInFlightTasks(scheduler);
        return scheduler;
    }

    /** PayPal 일일 대조는 긴 provider 순회를 한다. 기본 pool의 만료 sweep을 막지 않게 둘을 분리한다. */
    @Bean(name = "paypalReconciliationTaskScheduler")
    ThreadPoolTaskScheduler paypalReconciliationTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("atlas-paypal-reconciliation-");
        waitForInFlightTasks(scheduler);
        return scheduler;
    }

    /** Payout 전송 worker는 PayPal 호출 대기를 기본 scheduler와 분리한다. */
    @Bean(name = "payoutDispatchTaskScheduler")
    ThreadPoolTaskScheduler payoutDispatchTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("atlas-payout-dispatch-");
        waitForInFlightTasks(scheduler);
        return scheduler;
    }

    /** 1초 주기 만료 sweep은 느린 유지보수 작업과 다른 pool을 써야 한다. */
    @Bean(name = "expirySweepTaskScheduler")
    ThreadPoolTaskScheduler expirySweepTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(3);
        scheduler.setThreadNamePrefix("atlas-expiry-sweep-");
        waitForInFlightTasks(scheduler);
        return scheduler;
    }

    /** 예약 terminal webhook HTTP 전송을 expiry/auth scheduler와 분리한다. */
    @Bean(name = "reservationWebhookTaskScheduler")
    ThreadPoolTaskScheduler reservationWebhookTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("atlas-reservation-webhook-");
        waitForInFlightTasks(scheduler);
        return scheduler;
    }

    /** PayPal webhook DB 재시도를 expiry/auth scheduler와 분리한다. */
    @Bean(name = "paypalWebhookRetryTaskScheduler")
    ThreadPoolTaskScheduler paypalWebhookRetryTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("atlas-paypal-webhook-retry-");
        waitForInFlightTasks(scheduler);
        return scheduler;
    }

    /** DLQ metric scrape은 Kafka broker 응답을 기다리므로 다른 worker와 분리한다. */
    @Bean(name = "eventDeadLetterMetricsTaskScheduler")
    ThreadPoolTaskScheduler eventDeadLetterMetricsTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("atlas-event-dlq-metrics-");
        waitForInFlightTasks(scheduler);
        return scheduler;
    }

    /** 인증 메일 outbox 전송. SMTP 대기가 다른 worker와 HTTP 스레드를 붙잡지 않게 분리한다(ADR-0102). */
    @Bean(name = "accountNotificationTaskScheduler")
    ThreadPoolTaskScheduler accountNotificationTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("atlas-account-notification-");
        waitForInFlightTasks(scheduler);
        return scheduler;
    }

    /** 만료 sweep advisory lock의 획득·skip 횟수를 프로세스 로컬 gauge로 노출한다. */
    @Bean
    MeterBinder expirySweepLockMetrics(ExpirySweepLockStatistics locks) {
        return registry -> {
            Gauge.builder("atlas.expiry.sweep.lock", locks, ExpirySweepLockStatistics::acquiredCount)
                    .tag("result", "acquired")
                    .description("transaction advisory lock을 얻어 sweep을 실행한 횟수")
                    .register(registry);
            Gauge.builder("atlas.expiry.sweep.lock", locks, ExpirySweepLockStatistics::skippedCount)
                    .tag("result", "skipped")
                    .description("다른 인스턴스가 advisory lock을 보유해 이번 tick을 건너뛴 횟수")
                    .register(registry);
        };
    }

    private static void waitForInFlightTasks(ThreadPoolTaskScheduler scheduler) {
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(10);
    }

}
