package com.atlas.admission.service.impl;

import com.atlas.admission.persistence.projection.DueTicketCandidate;
import com.atlas.admission.persistence.projection.DueTicketCursor;
import com.atlas.admission.repository.QueueRepository;
import com.atlas.admission.service.AdmissionExpirySweepPolicy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** admission 만료 candidate를 cursor로 훑고 seller-SKU별로 만료·승격합니다. */
class AdmissionExpirySweeper {
    private static final Logger LOGGER = LoggerFactory.getLogger(AdmissionExpirySweeper.class);

    private final QueueRepository queueRepository;
    private final AdmissionExpirySweepPolicy policy;
    private final PlatformTransactionManager transactionManager;
    private final Clock clock;
    private final BiConsumer<UUID, String> promote;
    private DueTicketCursor expiryCursor;

    AdmissionExpirySweeper(QueueRepository queueRepository, AdmissionExpirySweepPolicy policy,
            PlatformTransactionManager transactionManager, Clock clock, BiConsumer<UUID, String> promote) {
        this.queueRepository = queueRepository;
        this.policy = policy;
        this.transactionManager = transactionManager;
        this.clock = clock;
        this.promote = promote;
    }

    synchronized int expireDueTickets() {
        Instant now = clock.instant();
        long deadline = System.nanoTime() + policy.timeBudget().toNanos();
        List<DueTicketCandidate> candidates = queueRepository.findDueTicketCandidates(
                now, expiryCursor, policy.candidateWindowSize(), policy.timeBudget());
        if (candidates.isEmpty()) {
            expiryCursor = null;
            return 0;
        }

        TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);
        transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        Set<SellerSkuKey> visitedPairs = new HashSet<>();
        int attemptedPairs = 0;
        int consumedRows = 0;
        int expired = 0;
        DueTicketCursor lastConsumed = expiryCursor;
        for (DueTicketCandidate candidate : candidates) {
            if (System.nanoTime() >= deadline && consumedRows > 0) break;
            SellerSkuKey pair = new SellerSkuKey(candidate.sellerId(), candidate.skuId());
            if (visitedPairs.add(pair)) {
                if (attemptedPairs >= policy.batchSize()) break;
                attemptedPairs++;
                try {
                    transactionTemplate.setTimeout(timeoutSecondsUntil(deadline));
                    Integer changed = transactionTemplate.execute(status -> {
                        QueueRepository.CounterLockResult lockResult = queueRepository
                                .tryLockCounter(pair.sellerId(), pair.skuId());
                        if (lockResult == QueueRepository.CounterLockResult.BUSY) return -1;
                        if (lockResult == QueueRepository.CounterLockResult.MISSING) {
                            throw new MissingAdmissionCounterException();
                        }
                        return expireDueTicketCandidates(
                                pair.sellerId(), pair.skuId(),
                                candidates.stream()
                                        .filter(dueCandidate -> dueCandidate.sellerId().equals(pair.sellerId())
                                                && dueCandidate.skuId().equals(pair.skuId()))
                                        .map(DueTicketCandidate::ticketId)
                                        .toList(),
                                now);
                    });
                    expired += changed == null || changed < 0 ? 0 : changed;
                } catch (MissingAdmissionCounterException exception) {
                    LOGGER.error("Admission expiry candidate has no counter; sellerId={} skuId={}",
                            pair.sellerId(), pair.skuId());
                } catch (RuntimeException exception) {
                    LOGGER.warn("Admission expiry failed for seller-SKU; failureType={}",
                            exception.getClass().getSimpleName());
                }
            }
            lastConsumed = candidate.cursor();
            consumedRows++;
        }
        expiryCursor = lastConsumed;
        if (consumedRows == candidates.size() && candidates.size() < policy.candidateWindowSize()) {
            expiryCursor = null;
        }
        return expired;
    }

    private int timeoutSecondsUntil(long deadline) {
        long remainingNanos = deadline - System.nanoTime();
        long remainingSeconds = Duration.ofNanos(Math.max(0, remainingNanos)).toSeconds();
        return Math.max(1, Math.min(
                Math.toIntExact(policy.timeBudget().toSeconds()),
                Math.toIntExact(remainingSeconds)));
    }

    private int expireDueTicketCandidates(UUID sellerId, String skuId, List<UUID> ticketIds, Instant now) {
        int expired = queueRepository.expireDueTicketCandidates(sellerId, skuId, ticketIds, now);
        if (expired > 0) promote.accept(sellerId, skuId);
        return expired;
    }

    private static final class MissingAdmissionCounterException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private record SellerSkuKey(UUID sellerId, String skuId) { }
}
