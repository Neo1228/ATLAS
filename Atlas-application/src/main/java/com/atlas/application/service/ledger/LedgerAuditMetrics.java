package com.atlas.application.service.ledger;

import com.atlas.settlement.dto.response.LedgerAuditResponse;
import com.atlas.settlement.service.SettlementLedgerAuditService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 원장 전체를 읽어 18개 위반 건수를 노출한다(탐지 전용, 기본 꺼짐). 문장별 제한은 데이터소스의
 * {@code statement_timeout}을 따른다. 게이지 등록이 모두 끝나기 전까지 첫 결과는 미확정이다.
 *
 * <p>게시 단위는 한 회차다. 수집 도중 회차가 바뀔 수 있어 여러 게이지를 대조할 때는 읽기 전후의
 * 세대가 같은지 확인한다. 세대는 프로세스 안에서만 유효하며 라벨로 쓰지 않는다.
 */
@Component
@ConditionalOnProperty(prefix = "atlas.settlement.ledger-audit", name = "enabled", havingValue = "true")
public class LedgerAuditMetrics {
    private static final Logger log = LoggerFactory.getLogger(LedgerAuditMetrics.class);
    private static final String VIOLATIONS = "settlement.ledger.audit.violations";
    private static final int CHECK_COUNT = 18;
    private final SettlementLedgerAuditService audits;
    private final MeterRegistry meters;
    private final AtomicReference<Snapshot> latest = new AtomicReference<>(new Snapshot(0, 0, Map.of()));

    public LedgerAuditMetrics(SettlementLedgerAuditService audits, MeterRegistry meters) {
        this.audits = Objects.requireNonNull(audits);
        this.meters = Objects.requireNonNull(meters);
        meters.gauge("settlement.ledger.audit.lastrunepochseconds", latest, ref -> ref.get().checkedAt());
        meters.gauge("settlement.ledger.audit.generation", latest, ref -> ref.get().generation());
    }

    @Scheduled(fixedDelayString = "${atlas.settlement.ledger-audit.poll-interval:PT1H}",
            initialDelayString = "${atlas.settlement.ledger-audit.initial-delay:PT1M}")
    public void refresh() {
        try {
            publish(audits.audit());
        } catch (RuntimeException exception) {
            meters.counter("settlement.ledger.audit.refreshfailures").increment();
            log.warn("ledger audit 실패", exception);
        }
    }

    private synchronized void publish(LedgerAuditResponse report) {
        var previous = latest.get();
        var values = new LinkedHashMap<String, Long>();
        for (var finding : report.findings()) {
            if (finding.check() == null || finding.check().isBlank() || finding.violations() < 0
                    || values.putIfAbsent(finding.check(), finding.violations()) != null) {
                throw new IllegalStateException("원장 점검 이름 또는 위반 건수 오류");
            }
        }
        if (values.size() != CHECK_COUNT
                || previous.generation() > 0 && !values.keySet().equals(previous.findings().keySet())) {
            throw new IllegalStateException("원장 점검 항목 누락 또는 변경");
        }
        var next = new Snapshot(previous.generation() + 1, report.checkedAt().getEpochSecond(), Map.copyOf(values));
        if (previous.generation() == 0) {
            for (String check : values.keySet()) {
                meters.gauge(VIOLATIONS, Tags.of("check", check), latest, ref -> ref.get().violations(check));
                if (meters.find(VIOLATIONS).tag("check", check).gauge() == null) {
                    throw new IllegalStateException("원장 점검 게이지 등록 실패");
                }
            }
        }
        latest.set(next);
        values.forEach((check, count) -> {
            if (count > 0) log.error("ledger audit 위반 check={} count={}", check, count);
        });
    }

    private record Snapshot(long generation, long checkedAt, Map<String, Long> findings) {
        double violations(String check) {
            Long value = findings.get(check);
            return value == null ? Double.NaN : value.doubleValue();
        }
    }
}
