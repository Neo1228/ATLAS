package com.atlas.settlement.service.impl;

import com.atlas.settlement.dto.response.SettlementEntryEventResponse;
import com.atlas.settlement.persistence.projection.SettlementEntryChecksum;
import com.atlas.settlement.persistence.projection.SettlementProjections.SettlementEntryEvent;
import com.atlas.settlement.persistence.projection.SettlementProjections.SettlementEntryEventCursor;
import com.atlas.settlement.repository.SettlementBalanceCheckpointRepository;
import com.atlas.settlement.repository.SettlementEntryEventRepository;
import com.atlas.settlement.service.SettlementEntryEventPublisher;
import com.atlas.settlement.service.SettlementEntryEventService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class SettlementEntryEventServiceImpl implements SettlementEntryEventService {
    private final SettlementEntryEventRepository repository;
    private final Clock clock;

    @Autowired
    public SettlementEntryEventServiceImpl(SettlementEntryEventRepository repository) {
        this(repository, Clock.systemUTC());
    }

    public SettlementEntryEventServiceImpl(SettlementEntryEventRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    @Override
    public int relay(int batchSize, Duration leaseDuration, Duration checksumInterval,
            SettlementEntryEventPublisher publisher) {
        UUID leaseToken = UUID.randomUUID();
        if (!repository.claimLease(RELAY_GROUP, leaseToken, leaseDuration)) return 0;
        List<SettlementEntryEvent> batch;
        long endTx;
        long endSeq;
        boolean sendChecksums;
        try {
            SettlementEntryEventCursor cursor = repository.cursor(RELAY_GROUP, checksumInterval);
            batch = repository.readEvents(cursor, batchSize);
            endTx = batch.isEmpty() ? cursor.txId() : batch.get(batch.size() - 1).txId();
            endSeq = batch.isEmpty() ? cursor.eventSeq() : batch.get(batch.size() - 1).eventSeq();
            boolean windowPending = endTx != cursor.checksumTxId() || endSeq != cursor.checksumEventSeq();
            sendChecksums = cursor.checksumDue() && windowPending;
            if (batch.isEmpty() && !sendChecksums) {
                repository.releaseLease(RELAY_GROUP, leaseToken);
                return 0;
            }
            List<SettlementEntryEventResponse.Checksum> checksums = sendChecksums
                    ? repository.checksums(cursor.checksumTxId(), cursor.checksumEventSeq(), endTx, endSeq).stream()
                            .map(sum -> toResponse(sum, cursor, endTx, endSeq)).toList()
                    : List.of();
            publisher.publish(batch.stream().map(SettlementEntryEventServiceImpl::toResponse).toList(), checksums);
        } catch (RuntimeException exception) {
            releaseAfterFailure(leaseToken, exception);
            throw exception;
        }
        return repository.advanceFenced(RELAY_GROUP, endTx, endSeq, sendChecksums, leaseToken) ? batch.size() : 0;
    }

    @Override
    public long auditCoverage(Duration margin, Duration overlap) {
        UUID previous = repository.auditCursor(RELAY_GROUP);
        Instant now = clock.instant();
        UUID to = SettlementBalanceCheckpointRepository.uuidV7Floor(now.minus(margin));
        long previousMillis = previous.getMostSignificantBits() >>> 16;
        // 첫 대조(기록 없음)는 이력 전체가 아니라 overlap 만큼만 되돌아간다. 이벤트 로그를 켜기 전 항목은 backfill 이 맡는다.
        Instant start = previousMillis == 0 ? now.minus(margin) : Instant.ofEpochMilli(previousMillis);
        UUID from = SettlementBalanceCheckpointRepository.uuidV7Floor(start.minus(overlap));
        if (Long.compareUnsigned(to.getMostSignificantBits(), from.getMostSignificantBits()) <= 0) return 0;
        long unevented = repository.uneventedEntries(from, to);
        // 이벤트 없는 항목이 남아 있으면 cursor를 전진하지 않는다. 전진하면 그 구간이 다음 겹침 창 밖으로 밀려나
        // 영구 손실을 놓친다. 0이 된 뒤에만 next window로 넘어가고, 그 전까지는 같은 구간을 다시 대조한다.
        if (unevented == 0) {
            repository.advanceAudit(RELAY_GROUP, to);
        }
        return unevented;
    }

    @Override
    public long lagEvents() {
        return repository.lagEvents(RELAY_GROUP);
    }

    @Override
    public double oldestLagSeconds() {
        return repository.oldestLagSeconds(RELAY_GROUP);
    }

    @Override
    public double stalledSeconds() {
        return repository.stalledSeconds();
    }

    private void releaseAfterFailure(UUID leaseToken, RuntimeException failure) {
        try {
            repository.releaseLease(RELAY_GROUP, leaseToken);
        } catch (RuntimeException releaseFailure) {
            // lease 는 만료로도 풀리므로 반납 실패는 원래 실패에 덧붙이기만 한다.
            failure.addSuppressed(releaseFailure);
        }
    }

    private static SettlementEntryEventResponse.Entry toResponse(SettlementEntryEvent event) {
        return new SettlementEntryEventResponse.Entry(event.eventSeq(), event.txId(), event.ledgerEntryId(),
                event.sellerId(), event.journalId(), event.accountCode(), event.entrySide(), event.amountWon(),
                event.recordedAt(), event.occurredAt());
    }

    private static SettlementEntryEventResponse.Checksum toResponse(SettlementEntryChecksum sum,
            SettlementEntryEventCursor cursor, long toTx, long toSeq) {
        return new SettlementEntryEventResponse.Checksum(sum.sellerId(), cursor.checksumTxId(),
                cursor.checksumEventSeq(), toTx, toSeq, sum.entryCount(), sum.signedAmountWon(), sum.entryHash());
    }
}
