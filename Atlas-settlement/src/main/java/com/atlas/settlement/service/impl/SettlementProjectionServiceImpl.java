package com.atlas.settlement.service.impl;

import com.atlas.settlement.dto.response.SettlementEntryEventResponse;
import com.atlas.settlement.dto.response.SettlementProjectionResponse;
import com.atlas.settlement.persistence.projection.SettlementProjections.PeriodTotalRecord;
import com.atlas.settlement.persistence.projection.SettlementEntryChecksum;
import com.atlas.settlement.persistence.projection.SettlementProjections.SettlementEntryEvent;
import com.atlas.settlement.repository.SettlementProjectionRepository;
import com.atlas.settlement.service.SettlementProjectionService;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * 트랜잭션은 투영 DB의 것을 {@link SettlementProjectionRepository#inTransaction}으로 연다. 소비자는 이 트랜잭션이 커밋된 뒤에만
 * offset을 커밋하므로 적용 도중 죽으면 같은 묶음이 다시 오고, 이미 적용된 항목은 유일 제약이 걸러 낸다.
 */
@Service
@ConditionalOnProperty(name = "atlas.settlement.projection.enabled", havingValue = "true")
public class SettlementProjectionServiceImpl implements SettlementProjectionService {
    private final SettlementProjectionRepository repository;

    public SettlementProjectionServiceImpl(SettlementProjectionRepository repository) {
        this.repository = repository;
    }

    @Override
    public SettlementProjectionResponse.Batch process(List<SettlementEntryEventResponse> messages) {
        return repository.inTransaction(() -> {
            Tally tally = new Tally();
            List<SettlementEntryEventResponse.Entry> pending = new ArrayList<>();
            for (SettlementEntryEventResponse message : messages) {
                switch (message) {
                    case SettlementEntryEventResponse.Entry entry -> pending.add(entry);
                    case SettlementEntryEventResponse.Checksum checksum -> {
                        flush(pending, tally);
                        verify(checksum, tally);
                    }
                }
            }
            flush(pending, tally);
            return new SettlementProjectionResponse.Batch(tally.applied, tally.duplicates, tally.matched,
                    tally.drifted, tally.oldestOccurredAt);
        });
    }

    private void flush(List<SettlementEntryEventResponse.Entry> pending, Tally tally) {
        if (pending.isEmpty()) return;
        List<SettlementEntryEvent> events = pending.stream().map(entry -> new SettlementEntryEvent(entry.eventSeq(),
                entry.txId(), entry.ledgerEntryId(), entry.sellerId(), entry.journalId(), entry.accountCode(),
                entry.entrySide(), entry.amountWon(), entry.recordedAt(), entry.occurredAt())).toList();
        Set<UUID> newlyApplied = new HashSet<>(repository.applyEntries(events));
        tally.applied += newlyApplied.size();
        tally.duplicates += pending.size() - newlyApplied.size();
        // 지연 표본은 단계마다 하나다: 이번에 새로 적용된 항목 중 가장 오래된 것. 중복 재전달은 지연으로 세지 않는다.
        pending.stream().filter(entry -> newlyApplied.contains(entry.ledgerEntryId()))
                .map(SettlementEntryEventResponse.Entry::occurredAt).min(Instant::compareTo)
                .ifPresent(tally.oldestOccurredAt::add);
        pending.clear();
    }

    private void verify(SettlementEntryEventResponse.Checksum source, Tally tally) {
        SettlementEntryChecksum projected = repository.checksum(source.sellerId(), source.fromTxId(),
                source.fromEventSeq(), source.toTxId(), source.toEventSeq());
        if (projected.entryCount() == source.entryCount()
                && projected.signedAmountWon() == source.signedAmountWon()
                && projected.entryHash() == source.entryHash()) {
            tally.matched++;
            return;
        }
        tally.drifted++;
        repository.recordDrift(source.fromTxId(), source.fromEventSeq(), source.toTxId(), source.toEventSeq(),
                new SettlementEntryChecksum(source.sellerId(), source.entryCount(), source.signedAmountWon(),
                        source.entryHash()), projected);
    }

    @Override
    public long driftCount() {
        return repository.driftCount();
    }

    @Override
    public SettlementProjectionResponse.Balance balance(UUID sellerId) {
        return repository.findBalance(sellerId)
                .map(row -> new SettlementProjectionResponse.Balance(row.sellerId(), row.payableWon(),
                        row.reserveWon(), row.feeWon(), row.lastEventSeq(), row.lastRecordedAt()))
                .orElseGet(() -> new SettlementProjectionResponse.Balance(sellerId, 0, 0, 0, 0, null));
    }

    @Override
    public SettlementProjectionResponse.Period period(UUID sellerId, LocalDate from, LocalDate to) {
        if (to.isBefore(from)) throw new IllegalArgumentException("to must not be before from");
        List<PeriodTotalRecord> totals = repository.periodTotals(sellerId, from, to);
        long entryCount = totals.stream().mapToLong(PeriodTotalRecord::entryCount).sum();
        return new SettlementProjectionResponse.Period(sellerId, from, to, entryCount, net(totals, "SELLER_PAYABLE"),
                net(totals, "SELLER_RESERVE"), net(totals, "PLATFORM_FEE"),
                totals.stream().map(row -> new SettlementProjectionResponse.AccountTotal(row.accountCode(),
                        row.entrySide(), row.amountWon(), row.entryCount())).toList());
    }

    private static long net(List<PeriodTotalRecord> totals, String accountCode) {
        return totals.stream().filter(row -> row.accountCode().equals(accountCode))
                .mapToLong(row -> row.entrySide().equals("CREDIT") ? row.amountWon() : -row.amountWon()).sum();
    }

    /** 묶음 하나를 처리하는 동안 쌓는 개수. 한 트랜잭션 안에서만 쓰므로 가변이다. */
    private static final class Tally {
        int applied;
        int duplicates;
        int matched;
        int drifted;
        final List<Instant> oldestOccurredAt = new ArrayList<>();
    }
}
