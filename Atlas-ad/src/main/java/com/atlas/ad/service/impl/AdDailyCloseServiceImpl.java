package com.atlas.ad.service.impl;

import com.atlas.ad.config.AdCloseProperties;
import com.atlas.ad.config.AdProperties;
import com.atlas.ad.dto.response.AdResponse.CloseReport;
import com.atlas.ad.dto.response.AdResponse.CloseStage;
import com.atlas.ad.exception.AdException;
import com.atlas.ad.model.AdCloseState;
import com.atlas.ad.model.AdCloseState.Difference;
import com.atlas.ad.model.AdCloseState.Kind;
import com.atlas.ad.model.AdCloseState.Reason;
import com.atlas.ad.persistence.projection.AdCloseRows.Adjustment;
import com.atlas.ad.persistence.projection.AdCloseRows.Day;
import com.atlas.ad.persistence.projection.AdCloseRows.Fact;
import com.atlas.ad.persistence.projection.AdCloseRows.Input;
import com.atlas.ad.persistence.projection.AdCloseRows.Observation;
import com.atlas.ad.persistence.projection.AdCloseRows.Pending;
import com.atlas.ad.persistence.projection.AdCloseRows.Totals;
import com.atlas.ad.persistence.projection.AdCloseRows.Work;
import com.atlas.ad.persistence.projection.AdProjections.AdConversionItem;
import com.atlas.ad.repository.AdBidRepository;
import com.atlas.ad.repository.AdCloseRepository;
import com.atlas.ad.repository.AdConversionAdjustmentRepository;
import com.atlas.ad.repository.AdStatsRepository;
import com.atlas.ad.service.AdDailyCloseService;
import com.atlas.order.dto.response.OrderViewResponse.AttributionLoss;
import com.atlas.order.dto.response.OrderViewResponse.AttributionRefund;
import com.atlas.order.dto.response.OrderViewResponse.PaidAttribution;
import com.atlas.order.service.OrderService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 진행 행 잠금과 원천 대조, 최초 스냅숏, 명세 저장을 캠페인·날짜별 한 트랜잭션으로 묶는다. */
@Service
public class AdDailyCloseServiceImpl implements AdDailyCloseService {
    private static final Logger LOGGER = LoggerFactory.getLogger(AdDailyCloseServiceImpl.class);
    private final AdCloseRepository repository;
    private final AdStatsRepository stats;
    private final AdCloseEvidence evidence;
    private final AdCloseProperties properties;
    private final AdProperties attribution;
    private final Clock clock;
    private final long windowMillis;
    private final MeterRegistry metrics;
    private final Map<AdCloseState, AtomicLong> pending = new EnumMap<>(AdCloseState.class);
    private final AtomicLong oldest = new AtomicLong();
    private final TransactionTemplate transaction;

    public AdDailyCloseServiceImpl(AdCloseRepository repository, AdStatsRepository stats, AdBidRepository bids,
            AdConversionAdjustmentRepository adjustments, OrderService orders, AdCloseProperties properties,
            Clock clock, AdProperties ad, MeterRegistry metrics, PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.stats = stats;
        this.evidence = new AdCloseEvidence(bids, adjustments, orders, ad.attributionWindowMillis());
        this.properties = properties;
        this.attribution = ad;
        this.clock = clock;
        this.windowMillis = ad.attributionWindowMillis();
        this.metrics = metrics;
        this.transaction = new TransactionTemplate(transactionManager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setTimeout(30);
        for (AdCloseState state : AdCloseState.values()) {
            if (state == AdCloseState.SEALED) continue;
            AtomicLong value = new AtomicLong();
            pending.put(state, value);
            metrics.gauge("atlas.ad.close.pending", Tags.of("state", state.name()), value);
        }
        metrics.gauge("atlas.ad.close.oldest.age", oldest);
    }

    @Override
    public int closeDueThrough(LocalDate through, CloseReport report) {
        return close(through, Objects.requireNonNull(report), false);
    }

    @Override
    public int captureConversionDailySnapshot(LocalDate day) {
        return close(day, new CloseReport(List.of()), true);
    }

    private int close(LocalDate through, CloseReport report, boolean singleDay) {
        Instant now = clock.instant();
        if (through == null || !through.isBefore(LocalDate.ofInstant(now, ZoneOffset.UTC))) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "Only completed UTC days can be closed");
        }
        if ((!properties.guarded() && !properties.shadow()) || through.isBefore(properties.closeStartDay())) return 0;
        if (attribution.attributionPaused()) {
            result("BLOCKED", Reason.ATTRIBUTION_PAUSED);
            return 0;
        }
        if (report.globalFailure()) {
            result("BLOCKED", report.stages().stream().filter(CloseStage::blocks)
                    .map(CloseStage::reason).findFirst().orElseThrow());
            return 0;
        }
        LocalDate start = singleDay ? through : properties.closeStartDay();
        UUID runId = UUID.randomUUID();
        List<Day> missing = metrics.timer("atlas.ad.close.duration", "stage", "discover").record(() ->
                transaction.execute(status -> {
                    repository.limitWait();
                    List<Day> days = repository.discover(start, through, windowMillis, properties.closeDiscoveryLimit());
                    if (properties.guarded()) repository.register(days, now);
                    return days;
                }));
        List<Work> due = new ArrayList<>(repository.due(start, through, now, properties.closeBatchSize(), false));
        if (properties.shadow()) {
            for (Day day : missing) {
                if (due.size() >= properties.closeBatchSize()) break;
                due.add(new Work(day, 0, 0, AdCloseState.PENDING));
            }
        }
        int sealed = 0;
        for (Work work : due) {
            if (process(work, report, runId, now)) sealed++;
        }
        if (properties.guarded()) {
            for (Work work : repository.due(start, through, now, properties.closeAuditLimit(), true)) {
                process(work, report, runId, now);
            }
            refreshPending(through, now);
        }
        return sealed;
    }

    private boolean process(Work work, CloseReport report, UUID runId, Instant now) {
        String stage = work.state() == AdCloseState.SEALED ? "audit" : "close";
        long started = System.nanoTime();
        Outcome outcome;
        try {
            outcome = transaction.execute(status -> verify(work, report, runId, now));
            if (outcome.conflict() != null) {
                Inspection expected = outcome.conflict();
                outcome = transaction.execute(status -> confirmConflict(work, expected, now));
            }
        } catch (RuntimeException failure) {
            Reason reason = classify(failure);
            outcome = recover(work, reason, now);
            LOGGER.warn("광고 마감 실패 run={} day={} stage={} reason={} attempt={} failureType={}",
                    runId, work.day().date(), stage, reason, work.attempts() + 1, failure.getClass().getSimpleName());
        } finally {
            metrics.timer("atlas.ad.close.duration", "stage", stage).record(Duration.ofNanos(System.nanoTime() - started));
        }
        result(outcome.name(), outcome.reason());
        outcome.differences().forEach((kind, count) ->
                metrics.counter("atlas.ad.close.difference", "kind", kind.name()).increment(count));
        if (outcome.reason() != Reason.MATCHED) {
            LOGGER.info("광고 마감 판정 run={} day={} stage={} outcome={} reason={} attempt={}",
                    runId, work.day().date(), stage, outcome.name(), outcome.reason(), work.attempts() + 1);
        }
        return "SEALED".equals(outcome.name());
    }

    private Outcome verify(Work work, CloseReport report, UUID runId, Instant now) {
        repository.limitWait();
        Day day = work.day();
        Observation observation = properties.shadow() ? repository.observe() : repository.claim(work, now).orElse(null);
        if (observation == null) return new Outcome("SKIPPED", Reason.LOCKED);
        boolean audit = work.state() == AdCloseState.SEALED;
        if (!audit && repository.hasSnapshot(day)) {
            if (properties.shadow()) return new Outcome("SHADOW", Reason.UNKNOWN_BASELINE);
            repository.hold(work, AdCloseState.LEGACY_REVIEW, Reason.UNKNOWN_BASELINE.name(), now);
            Fact unknown = new Fact("legacy", Kind.ORIGINAL, "unknown");
            boolean recorded = repository.appendDifference(day, unknown, Difference.UNKNOWN_BASELINE,
                    digest(Map.of()), null, null, now, runId);
            return new Outcome("LEGACY_REVIEW", Reason.UNKNOWN_BASELINE,
                    recorded ? Map.of(Difference.UNKNOWN_BASELINE, 1) : Map.of(), null);
        }
        Reason blocked = blockingReason(report, day);
        if (!audit && blocked != Reason.MATCHED) return defer(work, blocked, now);
        Inspection inspection = metrics.timer("atlas.ad.close.duration", "stage", "sources")
                .record(() -> evidence.inspect(day));
        Reason reason = inspection.reason();
        if (!stats.dailyTotals(day).equals(inspection.totals())) reason = Reason.TOTAL_MISMATCH;
        Observation after = repository.observe();
        if (after.backend() != observation.backend() || !after.snapshot().equals(observation.snapshot())) {
            if (audit) throw new IllegalStateException("Ad close read boundary changed");
            return defer(work, Reason.INPUT_CHANGED, now);
        }
        if (audit) {
            Map<Difference, Integer> differences = audit(day, inspection.facts(), runId, now);
            repository.scheduleAudit(day, now.plusSeconds(300));
            return new Outcome(reason == Reason.MATCHED ? "AUDITED" : "UNRESOLVED", reason, differences, null);
        }
        if (properties.shadow()) return new Outcome("SHADOW", reason);
        if (reason != Reason.MATCHED) return defer(work, reason, now);
        if (!stats.captureDailySnapshot(day, observation.observedAt(), inspection.totals())) {
            return new Outcome("CONFLICT", Reason.SNAPSHOT_CONFLICT, Map.of(), inspection);
        }
        repository.saveFacts(day, inspection.facts());
        repository.seal(work, observation, inspection.facts().size(), digest(inspection.facts()), runId, now);
        return new Outcome("SEALED", Reason.MATCHED);
    }

    private Outcome confirmConflict(Work work, Inspection expected, Instant now) {
        repository.limitWait();
        if (repository.matchesSeal(work.day(), expected.totals(), digest(expected.facts()), expected.facts().size())
                && repository.facts(work.day()).equals(expected.facts())) {
            return new Outcome("EXISTING", Reason.MATCHED);
        }
        return defer(work, Reason.SNAPSHOT_CONFLICT, now);
    }

    private Map<Difference, Integer> audit(Day day, Map<Fact, Long> current, UUID runId, Instant now) {
        Map<Fact, Long> baseline = repository.facts(day);
        Set<Fact> union = new HashSet<>(baseline.keySet());
        union.addAll(current.keySet());
        Map<Difference, Integer> counts = new EnumMap<>(Difference.class);
        for (Fact fact : union) {
            Long before = baseline.get(fact);
            Long after = current.get(fact);
            if (Objects.equals(before, after)) continue;
            Difference kind = before == null ? Difference.ADDED : after == null ? Difference.REMOVED : Difference.AMOUNT;
            // 키·차이 유형·버전의 조합이 유일하다. 무관한 다른 항목이 바뀌어도 같은 차이를 다시 쓰지 않는다.
            String version = digest(Map.of(fact, after == null ? before : after));
            if (repository.appendDifference(day, fact, kind, version, before, after, now, runId)) {
                counts.merge(kind, 1, Integer::sum);
            }
        }
        return counts;
    }

    private Outcome recover(Work work, Reason reason, Instant now) {
        if (properties.shadow()) return new Outcome("SHADOW_FAILED", reason);
        try {
            return transaction.execute(status -> {
                repository.limitWait();
                if (repository.claim(work, now).isEmpty()) return new Outcome("SKIPPED", Reason.STALE);
                if (work.state() == AdCloseState.SEALED) {
                    repository.scheduleAudit(work.day(), now.plusSeconds(30));
                    return new Outcome("AUDIT_FAILED", reason);
                }
                return defer(work, reason, now);
            });
        } catch (RuntimeException unavailable) {
            // 진행 상태도 쓸 수 없으면 다음 회차에 같은 행을 다시 선택한다.
            return new Outcome("RETRY_UNRECORDED", reason);
        }
    }

    private Outcome defer(Work work, Reason reason, Instant now) {
        if (properties.shadow()) return new Outcome("SHADOW", reason);
        int attempt = work.attempts() + 1;
        AdCloseState state = reason.requiresReview() || attempt >= 5 ? AdCloseState.REVIEW : AdCloseState.WAITING;
        return repository.hold(work, state, reason.name(), retryAt(clock.instant(), attempt))
                ? new Outcome(state.name(), reason) : new Outcome("SKIPPED", Reason.STALE);
    }

    @Override
    public boolean resumeClose(UUID campaignId, LocalDate date, long generation) {
        Instant now = clock.instant();
        if (!properties.guarded() || date == null || date.isBefore(properties.closeStartDay())
                || !date.isBefore(LocalDate.ofInstant(now, ZoneOffset.UTC))) return false;
        return Boolean.TRUE.equals(transaction.execute(status -> {
            repository.limitWait();
            return repository.resume(new Day(campaignId, date), generation, now);
        }));
    }

    /** 커밋 뒤에만 점검을 앞당긴다. 외부 트랜잭션 참여·응답 유실·동시 마감은 기한순 점검으로 보완한다. */
    @Override
    public void requestAudit(List<String> events) {
        if (!properties.guarded() || events.isEmpty() || TransactionSynchronizationManager.isActualTransactionActive()) {
            return;
        }
        try {
            for (int start = 0; start < events.size(); start += 200) {
                List<String> chunk = events.subList(start, Math.min(start + 200, events.size()));
                transaction.executeWithoutResult(status -> {
                    repository.limitWait();
                    repository.requestAudit(chunk, clock.instant());
                });
            }
        } catch (RuntimeException failure) {
            result("DEFERRED", Reason.AUDIT_HINT_FAILED);
        }
    }

    private void refreshPending(LocalDate through, Instant now) {
        List<Pending> rows = repository.pending(properties.closeStartDay(), through);
        pending.values().forEach(value -> value.set(0));
        long maxAge = 0;
        for (Pending row : rows) {
            pending.get(row.state()).set(row.count());
            maxAge = Math.max(maxAge, Duration.between(row.firstDueAt(), now).toSeconds());
        }
        oldest.set(maxAge);
    }

    private void result(String outcome, Reason reason) {
        metrics.counter("atlas.ad.close.result", "outcome", outcome, "reason", reason.name()).increment();
    }

    static Instant retryAt(Instant now, int attempt) {
        return now.plusSeconds(30L << Math.min(attempt - 1, 3));
    }

    static Reason blockingReason(CloseReport report, Day day) {
        return report.stages().stream().filter(CloseStage::blocks)
                .filter(stage -> day.campaignId().equals(stage.campaignId())
                        && !day.date().isBefore(stage.from()) && !day.date().isAfter(stage.through()))
                .map(CloseStage::reason).findFirst().orElse(Reason.MATCHED);
    }

    private static Reason classify(RuntimeException failure) {
        if (failure instanceof ArithmeticException) return Reason.OVERFLOW;
        if (failure instanceof QueryTimeoutException || failure instanceof TransactionTimedOutException) {
            return Reason.TIMEOUT;
        }
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && ("55P03".equals(sql.getSQLState())
                    || "57014".equals(sql.getSQLState()))) return Reason.TIMEOUT;
        }
        return Reason.TRANSACTION_FAILED;
    }

    static String digest(Map<Fact, Long> facts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            facts.entrySet().stream().sorted(Map.Entry.comparingByKey(Comparator.comparing(Fact::eventId)
                    .thenComparing(fact -> fact.kind().name()).thenComparing(Fact::sourceKey))).forEach(entry -> {
                        Fact key = entry.getKey();
                        for (String field : List.of(key.eventId(), key.kind().name(), key.sourceKey())) {
                            byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
                            digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
                            digest.update(bytes);
                        }
                        digest.update(ByteBuffer.allocate(Long.BYTES).putLong(entry.getValue()).array());
                    });
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 is unavailable", failure);
        }
    }

    private record Outcome(String name, Reason reason, Map<Difference, Integer> differences, Inspection conflict) {
        Outcome(String name, Reason reason) {
            this(name, reason, Map.of(), null);
        }
    }

    private record Inspection(Map<Fact, Long> facts, Totals totals, Reason reason) {
    }

    /** 읽기 시점 S에서 주문·결제 원천과 광고에 실제 반영된 목록을 양방향 대조한다. */
    private static final class AdCloseEvidence {
        private final AdBidRepository bids;
        private final AdConversionAdjustmentRepository adjustments;
        private final OrderService orders;
        private final long windowMillis;

        AdCloseEvidence(AdBidRepository bids, AdConversionAdjustmentRepository adjustments, OrderService orders,
                long windowMillis) {
            this.bids = bids;
            this.adjustments = adjustments;
            this.orders = orders;
            this.windowMillis = windowMillis;
        }

        Inspection inspect(Day day) {
            Instant from = day.date().atStartOfDay(ZoneOffset.UTC).toInstant();
            Instant to = day.date().plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
            List<Input> inputs = bids.findCloseInputs(day.campaignId(), from, to, windowMillis);
            Reason reason = missingConversion(inputs, from, to);
            Map<Fact, Long> facts = new HashMap<>();
            long gross = 0;
            long delta = 0;
            long count = 0;
            for (Input input : inputs) {
                if (input.eventId() == null) continue;
                String event = input.eventId();
                long value = input.gross() == null ? 0 : input.gross();
                facts.put(new Fact(event, Kind.ORIGINAL, event), value);
                Map<UUID, Long> actualItems = new HashMap<>();
                for (AdConversionItem item : adjustments.findItems(event)) {
                    actualItems.put(item.orderItemId(), item.valueMicros());
                    facts.put(new Fact(event, Kind.ITEM, item.orderItemId().toString()), item.valueMicros());
                }
                long eventDelta = 0;
                Map<String, Long> actualLosses = new HashMap<>();
                for (Adjustment adjustment : adjustments.findAdjustments(event)) {
                    String key = adjustment.sourceType() + ":" + adjustment.sourceId();
                    String expectedReason = "ORDER_REFUND".equals(adjustment.sourceType()) ? "REFUND" : "DISPUTE";
                    if (!input.bidId().equals(adjustment.bidId()) || !"RETRACT".equals(adjustment.type())
                            || !Set.of("ORDER_REFUND", "PAYMENT_DISPUTE", "PAYMENT_REVERSAL")
                                    .contains(adjustment.sourceType())
                            || !expectedReason.equals(adjustment.reason())
                            || actualLosses.put(key, adjustment.delta()) != null) {
                        reason = Reason.ADJUSTMENT_MISMATCH;
                    }
                    facts.put(new Fact(event, Kind.ADJUSTMENT, key), adjustment.delta());
                    eventDelta = Math.addExact(eventDelta, adjustment.delta());
                }
                Reason verified = verifySource(input, actualItems, actualLosses);
                if (reason == Reason.MATCHED || verified.requiresReview()) reason = verified;
                long net = Math.addExact(value, eventDelta);
                if (net < 0 || net > value) reason = Reason.TOTAL_MISMATCH;
                gross = Math.addExact(gross, value);
                delta = Math.addExact(delta, eventDelta);
                if (net > 0) count++;
            }
            return new Inspection(facts, new Totals(gross, delta, Math.addExact(gross, delta), count), reason);
        }

        private Reason missingConversion(List<Input> inputs, Instant from, Instant to) {
            List<String> tokens = inputs.stream().filter(input -> input.eventId() == null)
                    .map(Input::token).distinct().toList();
            if (tokens.isEmpty()) return Reason.MATCHED;
            // 주문 소유 모듈이 토큰을 200개씩 조회한다. 여러 주문 중 어느 것도 여기서 새로 선택하지 않는다.
            Map<String, List<PaidAttribution>> byToken = orders.findPaidAttributions(tokens).stream()
                    .collect(Collectors.groupingBy(PaidAttribution::attributionToken));
            Reason reason = Reason.MATCHED;
            for (Input input : inputs) {
                if (input.eventId() != null) continue;
                if (input.productId() == null && input.sku() == null) return Reason.SOURCE_MISSING;
                for (PaidAttribution item : byToken.getOrDefault(input.token(), List.of())) {
                    if (!matches(input, item)) continue;
                    if (item.paidAt() == null) return Reason.SOURCE_MISSING;
                    if (item.paidAt().isBefore(from) || !item.paidAt().isBefore(to)
                            || item.paidAt().isBefore(input.click())
                            || item.paidAt().isAfter(input.click().plusMillis(windowMillis))) continue;
                    if (input.closed()) return Reason.CLOSED_CLICK;
                    reason = Reason.CONVERSION_MISSING;
                }
            }
            return reason;
        }

        private Reason verifySource(Input input, Map<UUID, Long> actualItems, Map<String, Long> actualLosses) {
            if (!input.charged() || input.orderId() == null || input.click() == null || input.gross() == null
                    || input.gross() <= 0 || input.convertedAt().isAfter(input.click().plusMillis(windowMillis))) {
                return Reason.SOURCE_MISSING;
            }
            // 원 전환의 주문과 발생일을 유지한다. 현재 주문의 updated_at으로 귀속일을 재계산하지 않는다.
            Map<UUID, Long> expectedItems = new HashMap<>();
            long total = 0;
            for (PaidAttribution item : orders.findPaidAttributionsForOrder(input.orderId())) {
                if (!input.orderId().equals(item.orderId()) || !matches(input, item)) continue;
                long micros = Math.multiplyExact(item.lineTotalWon(), 1_000_000L);
                if (micros <= 0 || expectedItems.put(item.orderItemId(), micros) != null) return Reason.ITEM_MISMATCH;
                total = Math.addExact(total, micros);
            }
            if (expectedItems.isEmpty()) return Reason.SOURCE_MISSING;
            if (total != input.gross()) return Reason.ITEM_MISMATCH;
            if (actualItems.isEmpty()) return Reason.BACKFILL_MISSING;
            if (!actualItems.equals(expectedItems)) return Reason.ITEM_MISMATCH;

            Map<String, Long> expectedLosses = new HashMap<>();
            for (AttributionRefund refund : orders.findAttributionRefunds(input.orderId())) {
                String source = "ORDER_REFUND:" + refund.refundId() + ":" + refund.orderItemId();
                if (!deduct(expectedItems, expectedLosses, refund.orderItemId(), source, refund.amountWon())) {
                    return Reason.ADJUSTMENT_MISMATCH;
                }
            }
            for (AttributionLoss loss : orders.findAttributionLosses(input.orderId())) {
                String source = "PAYMENT_" + loss.kind() + ":" + loss.adjustmentId() + ":" + loss.orderItemId();
                if (!input.orderId().equals(loss.orderId())
                        || !("DISPUTE".equals(loss.kind()) || "REVERSAL".equals(loss.kind()))
                        || !deduct(expectedItems, expectedLosses, loss.orderItemId(), source, loss.amountWon())) {
                    return Reason.ADJUSTMENT_MISMATCH;
                }
            }
            if (expectedLosses.equals(actualLosses)) return Reason.MATCHED;
            return expectedLosses.entrySet().containsAll(actualLosses.entrySet())
                    ? Reason.ADJUSTMENT_MISSING : Reason.ADJUSTMENT_MISMATCH;
        }

        private static boolean matches(Input input, PaidAttribution item) {
            return input.sellerId().equals(item.sellerId()) && Objects.equals(input.token(), item.attributionToken())
                    && ((input.productId() != null && input.productId().equals(item.productId()))
                    || (input.sku() != null && input.sku().equals(item.skuId())));
        }

        private static boolean deduct(Map<UUID, Long> balances, Map<String, Long> expected, UUID item, String key,
                long amountWon) {
            Long balance = balances.get(item);
            if (balance == null || amountWon == 0) return true;
            long amount = Math.multiplyExact(amountWon, 1_000_000L);
            if (amount < 0 || amount > balance || expected.put(key, -amount) != null) return false;
            balances.put(item, balance - amount);
            return true;
        }
    }
}
