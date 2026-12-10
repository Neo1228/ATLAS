package com.atlas.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.atlas.application.repository.PayPalReconciliationCheckpointRepository;
import com.atlas.order.service.OrderRefundService;
import com.atlas.payment.provider.PayPalReconciliationProvider;
import com.atlas.payment.service.PayPalPullReconciliationService;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 대조 worker를 끄는 속성이 운영 기본값(켜짐)을 바꾸지 않는지 확인한다. saga crash 열거는 이 worker가 provider 호출 수에
 * 섞이지 않도록 끈다(CI 48441979515).
 */
class PayPalReconciliationWorkerEnabledTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(PayPalReconciliationCheckpointRepository.class,
                    () -> mock(PayPalReconciliationCheckpointRepository.class))
            .withBean(PayPalTransactionReconciliationService.class,
                    () -> mock(PayPalTransactionReconciliationService.class))
            .withBean(PayPalReconciliationProvider.class, () -> mock(PayPalReconciliationProvider.class))
            .withBean(PayPalPullReconciliationService.class, () -> mock(PayPalPullReconciliationService.class))
            .withBean(OrderRefundService.class, () -> mock(OrderRefundService.class))
            .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
            .withBean(Clock.class, Clock::systemUTC)
            .withUserConfiguration(PayPalReconciliationWorker.class);

    @Test
    void runsByDefaultWhenTheProviderIsPayPal() {
        runner.withPropertyValues("atlas.payment.provider=paypal")
                .run(context -> assertThat(context).hasSingleBean(PayPalReconciliationWorker.class));
    }

    @Test
    void canBeSwitchedOffWithoutChangingTheProvider() {
        runner.withPropertyValues("atlas.payment.provider=paypal",
                        "atlas.payment.paypal.reconciliation.worker.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(PayPalReconciliationWorker.class));
    }

    @Test
    void staysOffWhenTheProviderIsNotPayPal() {
        runner.withPropertyValues("atlas.payment.provider=disabled")
                .run(context -> assertThat(context).doesNotHaveBean(PayPalReconciliationWorker.class));
    }
}
