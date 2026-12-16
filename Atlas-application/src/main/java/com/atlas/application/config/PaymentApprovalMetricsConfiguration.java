package com.atlas.application.config;

import com.atlas.payment.model.PaymentState;
import com.atlas.payment.service.ApprovalObserver;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 결제 모듈은 Micrometer나 actuator를 직접 참조하지 않는다. */
@Configuration(proxyBeanMethods = false)
public class PaymentApprovalMetricsConfiguration {
    @Bean
    ApprovalObserver approvalObserver(MeterRegistry registry) {
        return new ApprovalObserver() {
            @Override
            public void claim(Claim result) {
                registry.counter("atlas.payment.approval.claim", "result", result.name()).increment();
            }

            @Override
            public void dispatch(Path path, PaymentState outcome, Duration elapsed) {
                registry.counter("atlas.payment.approval.dispatch", "path", path.name(),
                        "outcome", outcome.name()).increment();
                registry.timer("atlas.payment.approval.settle", "path", path.name()).record(elapsed);
            }
        };
    }
}
