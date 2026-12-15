package com.atlas.crash;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.support.SharedPostgresContainer;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** 로컬 재고(원격 location 예약 꺼짐) 구성의 saga 열거(결제, 취소, 환불). */
@Testcontainers
@SpringBootTest
@Import(CrashInjectionConfiguration.class)
class SagaCrashLocalInventoryIntegrationTest extends SagaCrashEnumerationBase {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry properties) {
        commonProperties(properties, POSTGRES, false);
    }

    /** 로컬 재고는 claim 확인 단계가 없으므로, 승인만 하고 돌아오지 않은 구매자의 결제는 worker가 capture까지 마무리한다. */
    @Test
    void abandonedApprovalIsCapturedOnceByTheWorker() {
        Run run = runAbandonedApproval(Scenario.PAY_LOCAL);

        assertThat(captureRequestCount()).as("PayPal capture requests").isEqualTo(1);
        assertThat(auditOf(run, Variant.V1_WORKERS_ONLY)).isEmpty();
    }

    @Override
    protected List<Scenario> scenarios() {
        return List.of(Scenario.PAY_LOCAL, Scenario.CANCEL_LOCAL, Scenario.CANCEL_AFTER_APPROVAL_LOCAL,
                Scenario.REFUND_LOCAL);
    }
}
