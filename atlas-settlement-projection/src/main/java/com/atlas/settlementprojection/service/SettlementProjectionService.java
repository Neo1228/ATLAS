package com.atlas.settlementprojection.service;

import com.atlas.settlementprojection.dto.response.SellerBalanceResponse;
import com.atlas.settlementprojection.dto.response.SellerPeriodResponse;
import com.atlas.settlementprojection.model.LedgerEventMessage;
import com.atlas.settlementprojection.persistence.projection.ChecksumRecord;
import com.atlas.settlementprojection.persistence.projection.PeriodTotalRecord;
import com.atlas.settlementprojection.repository.SettlementProjectionRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 원장 항목 이벤트를 투영 DB 에 적용하고, 원본의 대사 값과 비교하고, 투영을 읽는다(ADR-0167).
 *
 * <p>{@link #process}는 poll 한 번의 메시지를 도착 순서대로 한 트랜잭션에서 처리한다. 연속한 항목은 문장 하나로 적용하고,
 * 대사 값을 만나면 그 앞의 항목을 먼저 적용한 뒤 비교한다. 같은 판매자의 항목과 대사 값은 같은 partition 이라 대사 값은
 * 항상 구간 안의 모든 항목 뒤에 도착하므로 불일치는 곧 drift 다. 트랜잭션이 커밋돼야 offset 이 커밋되므로(소비자 설정)
 * 적용 도중 죽으면 같은 묶음이 다시 오고, 이미 적용된 항목은 유일 제약이 걸러 낸다.
 */
@Service
public class SettlementProjectionService {
    private final SettlementProjectionRepository repository;
    private final Clock clock;
    private final Counter applied;
    private final Counter duplicates;
    private final Counter matched;
    private final Counter drifted;
    private final Timer lag;

    public SettlementProjectionService(SettlementProjectionRepository repository, Clock clock, MeterRegistry meters) {
        this.repository = repository;
        this.clock = clock;
        this.applied = Counter.builder("atlas.settlement.projection.entries.applied").register(meters);
        this.duplicates = Counter.builder("atlas.settlement.projection.entries.duplicate").register(meters);
        this.matched = Counter.builder("atlas.settlement.projection.checksum.match").register(meters);
        this.drifted = Counter.builder("atlas.settlement.projection.checksum.drift").register(meters);
        this.lag = Timer.builder("atlas.settlement.projection.lag")
                .description("원장 항목 삽입부터 투영 적용까지")
                .publishPercentileHistogram()
                .minimumExpectedValue(Duration.ofMillis(1))
                .maximumExpectedValue(Duration.ofMinutes(10))
                .register(meters);
    }

    @Transactional
    public void process(List<LedgerEventMessage> messages) {
        List<LedgerEventMessage.Entry> pending = new ArrayList<>();
        for (LedgerEventMessage message : messages) {
            if (message instanceof LedgerEventMessage.Entry entry) {
                pending.add(entry);
            } else if (message instanceof LedgerEventMessage.Checksum checksum) {
                flush(pending);
                verify(checksum);
            }
        }
        flush(pending);
    }

    private void flush(List<LedgerEventMessage.Entry> pending) {
        if (pending.isEmpty()) return;
        Set<UUID> newlyApplied = new HashSet<>(repository.applyEntries(pending));
        applied.increment(newlyApplied.size());
        duplicates.increment(pending.size() - newlyApplied.size());
        Instant now = clock.instant();
        // 지연 표본은 묶음마다 하나다: 이번에 새로 적용된 항목 중 가장 오래된 것. 중복 재전달은 지연으로 세지 않는다.
        pending.stream().filter(entry -> newlyApplied.contains(entry.ledgerEntryId()))
                .map(LedgerEventMessage.Entry::occurredAt).min(Instant::compareTo)
                .ifPresent(oldest -> lag.record(Duration.between(oldest, now).abs()));
        pending.clear();
    }

    private void verify(LedgerEventMessage.Checksum source) {
        ChecksumRecord projected = repository.checksum(source);
        if (projected.entryCount() == source.entryCount()
                && projected.signedAmountWon() == source.signedAmountWon()
                && projected.entryHash() == source.entryHash()) {
            matched.increment();
            return;
        }
        drifted.increment();
        repository.recordDrift(source, projected);
    }

    @Transactional(readOnly = true)
    public SellerBalanceResponse balance(UUID sellerId) {
        return repository.findBalance(sellerId)
                .map(row -> new SellerBalanceResponse(row.sellerId(), row.payableWon(), row.reserveWon(),
                        row.feeWon(), row.lastEventSeq(), row.lastRecordedAt()))
                .orElseGet(() -> new SellerBalanceResponse(sellerId, 0, 0, 0, 0, null));
    }

    @Transactional(readOnly = true)
    public SellerPeriodResponse period(UUID sellerId, LocalDate from, LocalDate to) {
        if (to.isBefore(from)) throw new IllegalArgumentException("to must not be before from");
        List<PeriodTotalRecord> totals = repository.periodTotals(sellerId, from, to);
        long entryCount = totals.stream().mapToLong(PeriodTotalRecord::entryCount).sum();
        return new SellerPeriodResponse(sellerId, from, to, entryCount, net(totals, "SELLER_PAYABLE"),
                net(totals, "SELLER_RESERVE"), net(totals, "PLATFORM_FEE"),
                totals.stream().map(row -> new SellerPeriodResponse.AccountTotal(row.accountCode(), row.entrySide(),
                        row.amountWon(), row.entryCount())).toList());
    }

    private static long net(List<PeriodTotalRecord> totals, String accountCode) {
        return totals.stream().filter(row -> row.accountCode().equals(accountCode))
                .mapToLong(row -> row.entrySide().equals("CREDIT") ? row.amountWon() : -row.amountWon()).sum();
    }
}
