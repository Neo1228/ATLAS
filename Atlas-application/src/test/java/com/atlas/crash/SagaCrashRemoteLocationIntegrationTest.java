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

/** 원격 location 예약을 켠 구성의 saga 열거(결제, 취소, 환불과 재입고). location은 프로토콜 수준 상태 모델이다. */
@Testcontainers
@SpringBootTest
@Import(CrashInjectionConfiguration.class)
class SagaCrashRemoteLocationIntegrationTest extends SagaCrashEnumerationBase {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry properties) {
        commonProperties(properties, POSTGRES, true);
    }

    /**
     * 구매자가 승인만 하고 돌아오지 않아도, worker는 원격 claim을 확인하기 전에 capture하지 않는다. location이 claim을
     * 거절하면(예약 만료) 돈이 움직이기 전에 승인을 void해야 한다. 고치기 전에는 deadline 뒤 worker가 authorize 직후 같은
     * 호출에서 capture해 청구 후 환불로 끝났다.
     */
    @Test
    void abandonedApprovalIsNotCapturedBeforeTheRemoteClaimIsConfirmed() {
        Run run = runAbandonedApproval(Scenario.PAY_CLAIM_REJECTED);

        assertThat(captureRequestCount()).as("PayPal capture requests").isZero();
        assertThat(auditOf(run, Variant.V1_WORKERS_ONLY)).isEmpty();
    }

    @Override
    protected List<Scenario> scenarios() {
        return List.of(Scenario.PAY_REMOTE, Scenario.PAY_SPLIT, Scenario.PAY_CLAIM_REJECTED, Scenario.CANCEL_REMOTE,
                Scenario.CANCEL_AFTER_APPROVAL_REMOTE, Scenario.REFUND_REMOTE, Scenario.REFUND_SPLIT);
    }
}
