package com.atlas.order.persistence.entity;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.order.model.SubscriptionInvoiceStatus;
import com.atlas.order.model.SubscriptionStatus;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SubscriptionDunningTest {
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void lateResultsRespectBuyerChoiceAcrossTwoBillingPeriods() {
        // 각 회차의 미해소 횟수: 0은 결제 완료 또는 미시도, 1·2는 재시도, 3은 실패 종결.
        for (SubscriptionStatus before : SubscriptionStatus.values()) {
            for (int a = 0; a <= 3; a++) {
                for (int b = 0; b <= 3; b++) {
                    Subscription subscription = new Subscription(UUID.randomUUID(), UUID.randomUUID(),
                            "fixture", "buyer", 2, 39_000, 30, START);
                    switch (before) {
                        case CANCELLED -> subscription.cancel(START);
                        case PAUSED -> subscription.pause(START);
                        case PAST_DUE -> subscription.markPaymentFailed(1, START);
                        case ACTIVE -> { }
                    }
                    Instant next = subscription.nextBillingAt();
                    SubscriptionStatus expected = switch (before) {
                        case CANCELLED, PAUSED -> before;
                        case ACTIVE, PAST_DUE -> a == 3 || b == 3
                                ? SubscriptionStatus.PAST_DUE : SubscriptionStatus.ACTIVE;
                    };
                    subscription.applyDunningSummary(Math.max(a, b), a == 3 || b == 3, START.plusSeconds(1));
                    assertThat(subscription.status()).as("%s, A=%s, B=%s", before, a, b).isEqualTo(expected);
                    assertThat(subscription.failedPaymentCount()).isEqualTo(Math.max(a, b));
                    assertThat(subscription.currentPeriodStart()).isEqualTo(START);
                    assertThat(subscription.currentPeriodEnd()).isEqualTo(next);
                    assertThat(subscription.nextBillingAt()).isEqualTo(next);
                }
            }
        }
    }

    @Test
    void resultPreviewDoesNotMutateTheInvoiceAndPaidKeepsPriorFailureHistory() {
        SubscriptionInvoice invoice = new SubscriptionInvoice(UUID.randomUUID(), START, START.plusSeconds(30),
                78_000, START);
        Instant retry = START.plusSeconds(86_400);
        var failed = invoice.failureResult("DECLINED", retry, 3);
        assertThat(invoice.attemptCount()).isZero();
        invoice.applyResult(failed, START);
        var paid = invoice.paidResult();
        assertThat(invoice.status()).isEqualTo(SubscriptionInvoiceStatus.OPEN);
        assertThat(invoice.nextAttemptAt()).isEqualTo(retry);
        assertThat(paid.requestFailureCode()).isNull();
        invoice.applyResult(paid, START.plusSeconds(1));
        assertThat(invoice.status()).isEqualTo(SubscriptionInvoiceStatus.PAID);
        assertThat(invoice.attemptCount()).isOne();
        assertThat(invoice.failureCode()).isEqualTo("DECLINED");
        assertThat(invoice.nextAttemptAt()).isNull();
    }
}
