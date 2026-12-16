package com.atlas.payment.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Test;

class ApprovalWindowTest {
    @Test
    void deadlineIsInclusiveAndProviderOwnershipIsExclusiveAtDatabasePrecision() {
        Instant boundary = Instant.parse("2026-01-01T00:00:00.123456Z");
        Instant before = boundary.minus(1, ChronoUnit.MICROS);
        Instant after = boundary.plus(1, ChronoUnit.MICROS);

        assertThat(PaymentServiceImpl.approvalDue(boundary, before)).isFalse();
        assertThat(PaymentServiceImpl.approvalDue(boundary, boundary)).isTrue();
        assertThat(PaymentServiceImpl.approvalDue(boundary, after)).isTrue();
        assertThat(PaymentServiceImpl.approvalDue(null, before)).isTrue();

        assertThat(PaymentServiceImpl.claimLive(boundary, before)).isTrue();
        assertThat(PaymentServiceImpl.claimLive(boundary, boundary)).isFalse();
        assertThat(PaymentServiceImpl.claimLive(boundary, after)).isFalse();
        assertThat(PaymentServiceImpl.claimLive(null, before)).isFalse();
    }
}
