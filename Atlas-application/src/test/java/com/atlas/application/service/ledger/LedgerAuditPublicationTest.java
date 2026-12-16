package com.atlas.application.service.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.settlement.LedgerAuditOracle;
import com.atlas.settlement.dto.response.LedgerAuditResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** EXP-228. DB 장애와 별개인 게이지 등록·수집·시계 경계의 단위 시험. */
class LedgerAuditPublicationTest {
    private static final String GENERATION = "settlement.ledger.audit.generation";
    private static final String LAST = "settlement.ledger.audit.lastrunepochseconds";
    private static final String FAILED = "settlement.ledger.audit.refreshfailures";
    private static final String VIOLATIONS = "settlement.ledger.audit.violations";

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private void verify(String scenario, long last) {
        assertThat(meters.get(LAST).gauge().value()).isEqualTo((double) last);
        assertThat(meters.get(VIOLATIONS).gauges()).hasSize(18);
        LedgerAuditOracle.expected(scenario).forEach(row -> assertThat(meters.get(VIOLATIONS)
                .tag("check", row.check()).gauge().value()).as(row.check()).isEqualTo((double) row.violations()));
    }

    @Test
    void registrationFailureMustNotAdvertiseCompletedRun() {
        var fail = new AtomicBoolean(true);
        meters.config().onMeterAdded(meter -> {
            if (LedgerAuditOracle.names().get(5).equals(meter.getId().getTag("check"))
                    && fail.compareAndSet(true, false)) throw new IllegalStateException("여섯 번째 게이지 등록 실패");
        });
        var metrics = new LedgerAuditMetrics(() -> new LedgerAuditResponse(Instant.ofEpochSecond(1),
                LedgerAuditOracle.expected("committed")), meters);
        metrics.refresh();
        assertThat(meters.get(FAILED).counter().count()).isEqualTo(1);
        assertThat(meters.get(LAST).gauge().value()).isZero();
        assertThat(meters.get(VIOLATIONS).gauges().size()).isLessThan(18);
        assertThat(meters.get(VIOLATIONS).tag("check", LedgerAuditOracle.names().get(4))
                .gauge().value()).isNaN();
        assertThat(meters.get(GENERATION).gauge().value()).isZero();
        metrics.refresh();
        verify("committed", 1);
    }

    @Test
    void scrapeAcrossPublicationAndSameSecondAreNotFreshnessProof() {
        var result = new AtomicReference<>(new LedgerAuditResponse(Instant.ofEpochSecond(10),
                LedgerAuditOracle.expected("clean")));
        var metrics = new LedgerAuditMetrics(result::get, meters);
        assertThat(meters.get(LAST).gauge().value()).isZero();
        assertThat(meters.find(VIOLATIONS).gauges()).isEmpty();
        metrics.refresh();
        verify("clean", 10);
        double before = meters.get(GENERATION).gauge().value();
        double firstRead = meters.get(VIOLATIONS).tag("check", LedgerAuditOracle.names().get(4)).gauge().value();
        result.set(new LedgerAuditResponse(Instant.ofEpochSecond(10), LedgerAuditOracle.expected("committed")));
        metrics.refresh();
        assertThat(firstRead).isZero();
        assertThat(meters.get(GENERATION).gauge().value()).isGreaterThan(before);
        verify("committed", 10);
        result.set(new LedgerAuditResponse(Instant.ofEpochSecond(9), LedgerAuditOracle.expected("clean")));
        metrics.refresh();
        verify("clean", 9);
    }

    @Test
    void missingRepeatedNegativeOrChangedChecksNeverReplaceLastCompleteSnapshot() {
        var result = new AtomicReference<>(new LedgerAuditResponse(Instant.ofEpochSecond(1),
                LedgerAuditOracle.expected("committed")));
        var metrics = new LedgerAuditMetrics(result::get, meters);
        metrics.refresh();
        for (int test = 0; test < 4; test++) {
            var findings = new ArrayList<>(LedgerAuditOracle.expected("clean"));
            switch (test) {
                case 0 -> findings.removeLast();
                case 1 -> findings.set(0, findings.get(1));
                case 2 -> findings.set(0, new LedgerAuditResponse.Finding(findings.getFirst().check(), -1));
                case 3 -> findings.set(0, new LedgerAuditResponse.Finding("other", 1));
                default -> throw new AssertionError();
            }
            result.set(new LedgerAuditResponse(Instant.ofEpochSecond(2), findings));
            metrics.refresh();
            verify("committed", 1);
            assertThat(meters.get(GENERATION).gauge().value()).isOne();
        }
        assertThat(meters.get(FAILED).counter().count()).isEqualTo(4);
    }
}
