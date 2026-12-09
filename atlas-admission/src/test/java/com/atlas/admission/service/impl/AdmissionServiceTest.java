package com.atlas.admission.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyShort;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.admission.dto.response.AdmissionResponse;
import com.atlas.admission.dto.request.AdmissionRequest;
import com.atlas.admission.exception.AdmissionException;
import com.atlas.admission.persistence.entity.AdmissionPolicy;
import com.atlas.admission.persistence.entity.QueueTicket;
import com.atlas.admission.persistence.projection.DueTicketCandidate;
import com.atlas.admission.persistence.projection.DueTicketCursor;
import com.atlas.admission.model.CheckoutSlotReleaseReason;
import com.atlas.admission.model.TicketStatus;
import com.atlas.admission.repository.AdmissionPolicyRepository;
import com.atlas.admission.repository.QueueRepository;
import com.atlas.admission.repository.TicketRepository;
import com.atlas.admission.exception.CampaignException;
import com.atlas.admission.model.CampaignStatus;
import com.atlas.admission.config.AdmissionLimits;
import com.atlas.admission.service.CampaignService;
import com.atlas.catalog.exception.CatalogException;
import com.atlas.catalog.model.ProductSalesChannel;
import com.atlas.catalog.service.SellerSkuService;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

class AdmissionServiceTest {
    private static final AdmissionLimits LIMITS =
            new AdmissionLimits(20, 100, Duration.ofMinutes(7), Duration.ofHours(2), 1);

    private final TicketRepository tickets = mock(TicketRepository.class);
    private final QueueRepository queueRepository = mock(QueueRepository.class);
    private final CampaignService campaigns = mock(CampaignService.class);
    private final SellerSkuService sellerSkus = mock(SellerSkuService.class);
    private final AdmissionPolicyRepository policies = mock(AdmissionPolicyRepository.class);
    private final AdmissionServiceImpl admission = new AdmissionServiceImpl(
            tickets, queueRepository, campaigns, policies, sellerSkus, Clock.systemUTC(),
            mock(PlatformTransactionManager.class), LIMITS, 100, Duration.ofSeconds(2));
    private final UUID sellerId = UUID.randomUUID();
    private final String skuId = "sku-1";


    @Test
    void missingCounterDoesNotAbortRemainingExpiryCandidates() {
        UUID missingSeller = UUID.randomUUID();
        UUID activeSeller = UUID.randomUUID();
        String missingSku = "missing-counter";
        String activeSku = "active-counter";
        Instant expiresAt = Instant.now().minusSeconds(1);
        when(queueRepository.findDueTicketCandidates(any(Instant.class), isNull(), anyInt(), any(Duration.class)))
                .thenReturn(List.of(
                        new DueTicketCandidate(
                                UUID.randomUUID(), missingSeller, missingSku, expiresAt),
                        new DueTicketCandidate(
                                UUID.randomUUID(), activeSeller, activeSku, expiresAt)));
        when(queueRepository.tryLockCounter(missingSeller, missingSku))
                .thenReturn(QueueRepository.CounterLockResult.MISSING);
        when(queueRepository.tryLockCounter(activeSeller, activeSku))
                .thenReturn(QueueRepository.CounterLockResult.ACQUIRED);
        when(queueRepository.expireDueTicketCandidates(
                eq(activeSeller), eq(activeSku), any(), any(Instant.class)))
                .thenReturn(0);

        assertEquals(0, admission.expireDueTickets());

        verify(queueRepository).tryLockCounter(missingSeller, missingSku);
        verify(queueRepository).tryLockCounter(activeSeller, activeSku);
        verify(queueRepository).expireDueTicketCandidates(
                eq(activeSeller), eq(activeSku), any(), any(Instant.class));
    }
    @BeforeEach
    void sellerSkuExists() {
        when(sellerSkus.findOrderableSellerSku(sellerId, skuId, ProductSalesChannel.CAMPAIGN))
                .thenReturn(new CatalogResponse.SellerSku(sellerId, UUID.randomUUID(), skuId, "Product",
                        1000, null, null, null, 1000));
    }

    @Test
    void configureCreatesPolicyAfterVerifyingCatalogSku() {
        AdmissionPolicy policyForPromotion = new AdmissionPolicy(sellerId, skuId, 4);
        AtomicInteger policyLookup = new AtomicInteger();
        when(policies.findBySellerIdAndSkuId(sellerId, skuId))
                .thenAnswer(invocation -> policyLookup.getAndIncrement() == 0
                        ? Optional.empty() : Optional.of(policyForPromotion));
        when(queueRepository.lockCounter(sellerId, skuId)).thenReturn(true);

        admission.configureSellerSkuPolicy(new AdmissionRequest.ConfigureSellerSkuPolicy(sellerId, skuId, 4));

        verify(sellerSkus).findOrderableSellerSku(sellerId, skuId, ProductSalesChannel.CAMPAIGN);
        verify(policies).save(argThat(policy ->
                policy.getSellerId().equals(sellerId) && policy.getSkuId().equals(skuId)
                        && policy.getMaxActiveCheckouts() == 4));
    }

    @Test
    void configureUpdatesExistingPolicy() {
        AdmissionPolicy existing = new AdmissionPolicy(sellerId, skuId, 2);
        when(policies.findBySellerIdAndSkuId(sellerId, skuId)).thenReturn(Optional.of(existing));
        when(queueRepository.lockCounter(sellerId, skuId)).thenReturn(true);

        admission.configureSellerSkuPolicy(new AdmissionRequest.ConfigureSellerSkuPolicy(sellerId, skuId, 5));

        assertEquals(5, existing.getMaxActiveCheckouts());
        verify(policies).save(existing);
    }

    @Test
    void configureWithoutKUsesConfiguredDefault() {
        AdmissionPolicy existing = new AdmissionPolicy(sellerId, skuId, 2);
        when(policies.findBySellerIdAndSkuId(sellerId, skuId)).thenReturn(Optional.of(existing));
        when(queueRepository.lockCounter(sellerId, skuId)).thenReturn(true);

        admission.configureSellerSkuPolicy(new AdmissionRequest.ConfigureSellerSkuPolicy(sellerId, skuId, null));

        assertEquals(20, existing.getMaxActiveCheckouts());
    }

    @Test
    void configureRejectsKAboveLimitBeforeTouchingPolicy() {
        assertThrows(AdmissionException.class, () -> admission.configureSellerSkuPolicy(
                new AdmissionRequest.ConfigureSellerSkuPolicy(sellerId, skuId, 101)));

        verify(policies, never()).save(any());
    }

    @Test
    void configurePromotesOldestWaitingTicketAfterIncreasingCapacity() {
        AdmissionPolicy existing = new AdmissionPolicy(sellerId, skuId, 1);
        UUID oldestWaitingTicket = UUID.randomUUID();
        when(policies.findBySellerIdAndSkuId(sellerId, skuId)).thenReturn(Optional.of(existing));
        when(queueRepository.lockCounter(sellerId, skuId)).thenReturn(true);
        when(tickets.countBySellerIdAndSkuIdAndCheckoutSlotHeldTrue(sellerId, skuId)).thenReturn(1L);
        when(tickets.findWaitingForSellerSku(eq(sellerId), eq(skuId), eq(TicketStatus.WAITING),
                any(Instant.class), eq(PageRequest.of(0, 1))))
                .thenReturn(List.of(oldestWaitingTicket));
        UUID waitingCampaignId = UUID.randomUUID();
        Duration waitingTicketTtl = Duration.ofMinutes(7);
        QueueTicket waitingTicket = mock(QueueTicket.class);
        when(waitingTicket.getCampaignId()).thenReturn(waitingCampaignId);
        when(tickets.findById(oldestWaitingTicket)).thenReturn(Optional.of(waitingTicket));
        when(campaigns.find(waitingCampaignId)).thenReturn(new AdmissionResponse.Campaign(
                waitingCampaignId, sellerId, skuId, CampaignStatus.OPEN, waitingTicketTtl));

        admission.configureSellerSkuPolicy(new AdmissionRequest.ConfigureSellerSkuPolicy(sellerId, skuId, 2));

        verify(queueRepository).lockCounter(sellerId, skuId);
        verify(tickets).findWaitingForSellerSku(eq(sellerId), eq(skuId), eq(TicketStatus.WAITING),
                any(Instant.class), eq(PageRequest.of(0, 1)));
        verify(queueRepository).activateWaitingTicket(eq(oldestWaitingTicket), any(Instant.class), eq(waitingTicketTtl));
    }

    @Test
    void configureRejectsUnknownSku() {
        when(sellerSkus.findOrderableSellerSku(sellerId, skuId, ProductSalesChannel.CAMPAIGN)).thenReturn(null);

        assertThrows(AdmissionException.class, () -> admission.configureSellerSkuPolicy(
                new AdmissionRequest.ConfigureSellerSkuPolicy(sellerId, skuId, 3)));
    }

    @Test
    void missingPolicyIsRejectedInsteadOfReadingCapacityFromCatalog() throws Exception {
        when(policies.findBySellerIdAndSkuId(sellerId, skuId)).thenReturn(Optional.empty());
        Method requirePolicy = AdmissionServiceImpl.class.getDeclaredMethod("requirePolicy", UUID.class, String.class);
        requirePolicy.setAccessible(true);

        InvocationTargetException thrown = assertThrows(InvocationTargetException.class,
                () -> requirePolicy.invoke(admission, sellerId, skuId));

        assertEquals(AdmissionException.class, thrown.getCause().getClass());
    }

    @Test
    void promotionUsesPolicyCapacityAndKeepsWaitingSelectionFifoPaged() throws Exception {
        UUID firstWaitingTicket = UUID.randomUUID();
        when(policies.findBySellerIdAndSkuId(sellerId, skuId))
                .thenReturn(Optional.of(new AdmissionPolicy(sellerId, skuId, 3)));
        when(tickets.countBySellerIdAndSkuIdAndCheckoutSlotHeldTrue(sellerId, skuId)).thenReturn(1L);
        when(tickets.findWaitingForSellerSku(eq(sellerId), eq(skuId), eq(TicketStatus.WAITING), any(Instant.class), eq(PageRequest.of(0, 2))))
                .thenReturn(List.of(firstWaitingTicket));
        UUID waitingCampaignId = UUID.randomUUID();
        Duration waitingTicketTtl = Duration.ofMinutes(7);
        QueueTicket waitingTicket = mock(QueueTicket.class);
        when(waitingTicket.getCampaignId()).thenReturn(waitingCampaignId);
        when(tickets.findById(firstWaitingTicket)).thenReturn(Optional.of(waitingTicket));
        when(campaigns.find(waitingCampaignId)).thenReturn(new AdmissionResponse.Campaign(
                waitingCampaignId, sellerId, skuId, CampaignStatus.OPEN, waitingTicketTtl));
        Method promote = AdmissionServiceImpl.class.getDeclaredMethod("promote", UUID.class, String.class);
        promote.setAccessible(true);

        promote.invoke(admission, sellerId, skuId);

        verify(tickets).findWaitingForSellerSku(eq(sellerId), eq(skuId), eq(TicketStatus.WAITING), any(Instant.class), eq(PageRequest.of(0, 2)));
        verify(queueRepository).activateWaitingTicket(eq(firstWaitingTicket), any(Instant.class), eq(waitingTicketTtl));
    }


    @Test
    void joinLocksSellerSkuCounterBeforeReadingPolicy() {
        UUID campaignId = UUID.randomUUID();
        String buyerRef = "buyer";
        String idempotencyKey = "join-key";
        UUID ticketId = UUID.randomUUID();
        when(campaigns.findOpenForAdmission(campaignId, skuId)).thenReturn(Optional.of(
                new AdmissionResponse.Campaign(campaignId, sellerId, skuId, CampaignStatus.OPEN, Duration.ofMinutes(5))));
        when(policies.findBySellerIdAndSkuId(sellerId, skuId))
                .thenReturn(Optional.of(new AdmissionPolicy(sellerId, skuId, 1)));
        when(queueRepository.lockCounter(sellerId, skuId)).thenReturn(true);
        when(queueRepository.incrementSequence(sellerId, skuId)).thenReturn(1L);
        when(tickets.countBySellerIdAndSkuIdAndCheckoutSlotHeldTrue(sellerId, skuId)).thenReturn(0L);
        when(tickets.findByCampaignIdAndIdempotencyKey(campaignId, idempotencyKey)).thenReturn(Optional.empty());
        QueueTicket savedTicket = mock(QueueTicket.class);
        when(savedTicket.getTicketId()).thenReturn(ticketId);
        when(savedTicket.getCampaignId()).thenReturn(campaignId);
        when(savedTicket.getSellerId()).thenReturn(sellerId);
        when(savedTicket.getSkuId()).thenReturn(skuId);
        when(savedTicket.getBuyerRef()).thenReturn(buyerRef);
        when(savedTicket.getSequence()).thenReturn(1L);
        when(savedTicket.getStatus()).thenReturn(TicketStatus.CHECKOUT_ACTIVE);
        when(savedTicket.getExpiresAt()).thenReturn(Instant.now().plusSeconds(60));
        when(savedTicket.isCheckoutSlotHeld()).thenReturn(true);
        when(tickets.save(any(QueueTicket.class))).thenReturn(savedTicket);
        when(tickets.findByCampaignIdAndTicketId(campaignId, ticketId)).thenReturn(Optional.of(savedTicket));

        admission.join(new AdmissionRequest.JoinQueue(campaignId, skuId, buyerRef, idempotencyKey));

        InOrder interactions = inOrder(queueRepository, policies);
        interactions.verify(queueRepository).createCounterIfAbsent(sellerId, skuId);
        interactions.verify(queueRepository).lockCounter(sellerId, skuId);
        interactions.verify(policies).findBySellerIdAndSkuId(sellerId, skuId);
    }


    @Test
    void unavailableProductRejectsJoinBeforeQueueOrIdempotencySideEffects() {
        UUID campaignId = UUID.randomUUID();
        when(campaigns.findOpenForAdmission(campaignId, skuId)).thenReturn(Optional.of(
                new AdmissionResponse.Campaign(campaignId, sellerId, skuId, CampaignStatus.OPEN, Duration.ofMinutes(5))));
        when(policies.findBySellerIdAndSkuId(sellerId, skuId))
                .thenReturn(Optional.of(new AdmissionPolicy(sellerId, skuId, 2)));
        when(sellerSkus.findOrderableSellerSku(sellerId, skuId, ProductSalesChannel.CAMPAIGN))
                .thenThrow(new CatalogException(CatalogException.Code.PRODUCT_NOT_ORDERABLE, "Unavailable"));

        assertThrows(CatalogException.class, () -> admission.join(new AdmissionRequest.JoinQueue(
                campaignId, skuId, "buyer", "idempotency")));

        verify(queueRepository, never()).createCounterIfAbsent(sellerId, skuId);
        verify(queueRepository, never()).incrementSequence(sellerId, skuId);
        verify(queueRepository, never()).lockCounter(sellerId, skuId);
        verify(tickets, never()).save(any());
    }

    @Test
    void closedCampaignRejectsNewJoinBeforeQueueMutation() {
        UUID campaignId = UUID.randomUUID();
        when(campaigns.findOpenForAdmission(campaignId, skuId)).thenReturn(Optional.empty());

        CampaignException exception = assertThrows(CampaignException.class,
                () -> admission.join(new AdmissionRequest.JoinQueue(campaignId, skuId, "buyer", "new-key")));

        assertEquals(CampaignException.Code.NOT_ELIGIBLE, exception.code());
        verify(queueRepository, never()).createCounterIfAbsent(sellerId, skuId);
        verify(queueRepository, never()).lockCounter(sellerId, skuId);
        verify(tickets, never()).save(any());
    }


    @Test
    void existingIdempotencyKeyReplaysAfterCampaignCloses() {
        UUID campaignId = UUID.randomUUID();
        UUID ticketId = UUID.randomUUID();
        String key = "existing-key";
        Instant expiresAt = Instant.now().plusSeconds(60);
        QueueTicket prior = mock(QueueTicket.class);
        when(prior.getTicketId()).thenReturn(ticketId);
        when(prior.getCampaignId()).thenReturn(campaignId);
        when(prior.getSellerId()).thenReturn(sellerId);
        when(prior.getSkuId()).thenReturn(skuId);
        when(prior.getBuyerRef()).thenReturn("buyer");
        when(prior.getSequence()).thenReturn(1L);
        when(prior.getStatus()).thenReturn(TicketStatus.CHECKOUT_ACTIVE);
        when(prior.getExpiresAt()).thenReturn(expiresAt);
        when(prior.isCheckoutSlotHeld()).thenReturn(true);
        when(tickets.findByCampaignIdAndIdempotencyKey(campaignId, key))
                .thenReturn(Optional.of(prior));
        when(tickets.findByCampaignIdAndTicketId(campaignId, ticketId))
                .thenReturn(Optional.of(prior));
        when(tickets.existsByCampaignIdAndTicketIdAndSkuIdAndBuyerRef(campaignId, ticketId, skuId, "buyer"))
                .thenReturn(true);
        when(queueRepository.lockCounter(sellerId, skuId)).thenReturn(true);

        admission.join(new AdmissionRequest.JoinQueue(campaignId, skuId, "buyer", key));

        verify(sellerSkus, never()).findOrderableSellerSku(
                sellerId, skuId, ProductSalesChannel.CAMPAIGN);
        verify(queueRepository, never()).incrementSequence(sellerId, skuId);
        verify(tickets, never()).save(any());
        verify(campaigns, never()).findOpenForAdmission(campaignId, skuId);
        verify(policies, never()).findBySellerIdAndSkuId(sellerId, skuId);
    }

    @Test
    void productNotOrderableReleaseMarksFailureAndPromotesWaitingTicket() {
        UUID campaignId = UUID.randomUUID();
        UUID ticketId = UUID.randomUUID();
        when(policies.findBySellerIdAndSkuId(sellerId, skuId))
                .thenReturn(Optional.of(new AdmissionPolicy(sellerId, skuId, 1)));
        when(tickets.findByCampaignIdAndTicketId(campaignId, ticketId)).thenReturn(Optional.of(
                new QueueTicket(campaignId, sellerId, skuId,
                        "buyer", "key", 1L, (short) 0, TicketStatus.CHECKOUT_ACTIVE, Instant.now().plusSeconds(60),
                        Instant.now(), Instant.now(), true)));
        when(queueRepository.lockCounter(sellerId, skuId)).thenReturn(true);
        UUID waitingId = UUID.randomUUID();
        when(tickets.findWaitingForSellerSku(eq(sellerId), eq(skuId), eq(TicketStatus.WAITING), any(Instant.class), any()))
                .thenReturn(List.of(waitingId));
        Duration waitingTicketTtl = Duration.ofMinutes(7);
        QueueTicket waitingTicket = mock(QueueTicket.class);
        when(waitingTicket.getCampaignId()).thenReturn(campaignId);
        when(tickets.findById(waitingId)).thenReturn(Optional.of(waitingTicket));
        when(campaigns.find(campaignId)).thenReturn(new AdmissionResponse.Campaign(
                campaignId, sellerId, skuId, CampaignStatus.OPEN, waitingTicketTtl));

        admission.releaseCheckoutSlot(campaignId, ticketId, CheckoutSlotReleaseReason.PRODUCT_NOT_ORDERABLE);

        verify(tickets).releaseSlot(campaignId, ticketId, TicketStatus.CHECKOUT_FAILED);
        verify(queueRepository).activateWaitingTicket(eq(waitingId), any(Instant.class), eq(waitingTicketTtl));
    }

    @Test
    void propagatesCandidateQueryFailureToSchedulerMetrics() {
        DataAccessResourceFailureException failure = new DataAccessResourceFailureException("query failed");
        when(queueRepository.findDueTicketCandidates(any(Instant.class), isNull(), anyInt(), any(Duration.class)))
                .thenThrow(failure);

        assertThrows(DataAccessResourceFailureException.class, () -> admission.expireDueTickets());

        verify(queueRepository, never()).tryLockCounter(sellerId, skuId);
    }

    @Test
    void preservesNonNullExpiryCursorWhenCandidateQueryFails() {
        Instant expiresAt = Instant.now().minusSeconds(10);
        List<DueTicketCandidate> candidates =
                IntStream.range(0, 200)
                        .mapToObj(index -> new DueTicketCandidate(
                                UUID.randomUUID(), sellerId, skuId, expiresAt.plusMillis(index)))
                        .toList();
        DueTicketCursor lastCursor = candidates.get(candidates.size() - 1).cursor();
        DataAccessResourceFailureException failure =
                new DataAccessResourceFailureException("candidate query failed after cursor");
        when(queueRepository.findDueTicketCandidates(any(Instant.class), isNull(), anyInt(), any(Duration.class)))
                .thenReturn(candidates);
        when(queueRepository.findDueTicketCandidates(
                any(Instant.class), eq(lastCursor), anyInt(), any(Duration.class)))
                .thenThrow(failure)
                .thenReturn(List.of());
        when(queueRepository.tryLockCounter(sellerId, skuId))
                .thenReturn(QueueRepository.CounterLockResult.BUSY);

        assertEquals(0, admission.expireDueTickets());
        assertThrows(DataAccessResourceFailureException.class, () -> admission.expireDueTickets());
        assertEquals(0, admission.expireDueTickets());

        verify(queueRepository, times(2)).findDueTicketCandidates(
                any(Instant.class), eq(lastCursor), anyInt(), any(Duration.class));
    }

    @Test
    void processesFirstCandidateWhenCandidateQueryConsumesBudget() throws InterruptedException {
        UUID sellerId = UUID.randomUUID();
        String skuId = "slow-query";
        DueTicketCandidate candidate = new DueTicketCandidate(
                UUID.randomUUID(), sellerId, skuId, Instant.now().minusSeconds(1));
        when(queueRepository.findDueTicketCandidates(
                any(Instant.class), any(), anyInt(), any(Duration.class)))
                .thenAnswer(invocation -> {
                    Thread.sleep(2_100);
                    return List.of(candidate);
                });
        when(queueRepository.tryLockCounter(sellerId, skuId))
                .thenReturn(QueueRepository.CounterLockResult.ACQUIRED);
        when(queueRepository.expireDueTicketsForSellerSku(eq(sellerId), eq(skuId), any(Instant.class)))
                .thenReturn(0);

        assertEquals(0, admission.expireDueTickets());

        verify(queueRepository).tryLockCounter(sellerId, skuId);
    }

    @Test

    void rejectsNullSellerSkuPolicyRequest() {
        AdmissionException exception = assertThrows(AdmissionException.class,
                () -> admission.configureSellerSkuPolicy(null));
        assertEquals(AdmissionException.Code.INVALID_REQUEST, exception.code());
    }

    /** hot SKU 대기열 join의 준비: K=2인 hot 정책, 현재 slot 점유 {@code active}, 앞선 대기자 {@code ahead}, 구매자 live ticket {@code live}. */
    private AdmissionResponse.SellerSkuQueueTicket joinHot(long active, long ahead, long live) {
        return joinHot(admission, new AdmissionRequest.JoinSellerSkuQueue(sellerId, skuId, "buyer", "key"), active, ahead,
                live);
    }

    private AdmissionResponse.SellerSkuQueueTicket joinHot(AdmissionServiceImpl service,
            AdmissionRequest.JoinSellerSkuQueue request, long active, long ahead, long live) {
        AdmissionPolicy policy = new AdmissionPolicy(sellerId, request.skuId(), 2);
        policy.setHotSku(true);
        when(policies.findBySellerIdAndSkuId(eq(sellerId), anyString())).thenReturn(Optional.of(policy));
        when(sellerSkus.findOrderableSellerSku(eq(sellerId), anyString(), eq(ProductSalesChannel.ONLINE_STORE)))
                .thenReturn(new CatalogResponse.SellerSku(sellerId, UUID.randomUUID(), request.skuId(), "Product", 1000,
                        null, null, null, 1000));
        when(queueRepository.lockCounter(eq(sellerId), anyString())).thenReturn(true);
        when(queueRepository.incrementSequence(eq(sellerId), anyString())).thenReturn(7L);
        when(queueRepository.countLiveTickets(eq(sellerId), anyString(), anyString())).thenReturn(live);
        when(tickets.countBySellerIdAndSkuIdAndCheckoutSlotHeldTrue(eq(sellerId), anyString())).thenReturn(active);
        when(queueRepository.countWaitingAhead(eq(sellerId), anyString(), anyShort(), anyLong(), any(Instant.class)))
                .thenReturn(ahead);
        when(tickets.save(any(QueueTicket.class))).thenAnswer(call -> call.getArgument(0));
        return service.joinSellerSkuQueue(request);
    }

    /** 캠페인 join의 준비: 열린 campaign, K=2 정책, 현재 slot 점유 {@code active}, 구매자 live ticket {@code live}. */
    private AdmissionResponse.QueueTicket joinCampaign(AdmissionServiceImpl service, long active, long live) {
        UUID campaignId = UUID.randomUUID();
        UUID ticketId = UUID.randomUUID();
        when(campaigns.findOpenForAdmission(campaignId, skuId)).thenReturn(Optional.of(
                new AdmissionResponse.Campaign(campaignId, sellerId, skuId, CampaignStatus.OPEN, Duration.ofMinutes(5))));
        when(policies.findBySellerIdAndSkuId(sellerId, skuId))
                .thenReturn(Optional.of(new AdmissionPolicy(sellerId, skuId, 2)));
        when(queueRepository.lockCounter(sellerId, skuId)).thenReturn(true);
        when(queueRepository.incrementSequence(sellerId, skuId)).thenReturn(7L);
        when(queueRepository.countLiveTickets(sellerId, skuId, "buyer")).thenReturn(live);
        when(tickets.countBySellerIdAndSkuIdAndCheckoutSlotHeldTrue(sellerId, skuId)).thenReturn(active);
        when(tickets.save(any(QueueTicket.class))).thenAnswer(call -> {
            QueueTicket saved = call.getArgument(0);
            ReflectionTestUtils.setField(saved, "ticketId", ticketId);
            when(tickets.findByCampaignIdAndTicketId(campaignId, ticketId)).thenReturn(Optional.of(saved));
            return saved;
        });
        return service.join(new AdmissionRequest.JoinQueue(campaignId, skuId, "buyer", "key-" + active + "-" + live));
    }

    /** 점유 slot이 K 미만이면 바로 checkout slot을 얻고, K와 같으면 대기하며 그때 승격 조회를 하지 않는다(K+1번째 동시 checkout 없음). */
    @Test
    void hotJoinGrantsASlotOnlyWhileActiveCheckoutsAreBelowK() {
        AdmissionResponse.SellerSkuQueueTicket granted = joinHot(1, 0, 0);

        assertEquals(TicketStatus.CHECKOUT_ACTIVE, granted.status());
        assertTrue(granted.checkoutSlotHeld());
        assertEquals(0, granted.position());

        clearInvocations(tickets);
        AdmissionResponse.SellerSkuQueueTicket waiting = joinHot(2, 1, 0);

        assertEquals(TicketStatus.WAITING, waiting.status());
        assertFalse(waiting.checkoutSlotHeld());
        // 앞선 대기자 1명 -> 순번 2, K=2라 ceil(2/2) × TTL 7분 = 420초.
        assertEquals(2, waiting.position());
        assertEquals(420, waiting.estimatedWaitSeconds());
        verify(tickets, never()).findWaitingForSellerSku(any(), any(), any(), any(), any());
    }

    /** 대기 추정이 ticket TTL을 넘기면(순번 3 -> ceil(3/2) × 420초) ticket을 발급하지 않고 QUEUE_FULL이다. TTL과 같으면 발급한다. */
    @Test
    void hotJoinRefusesAWaitingTicketThatCannotBePromotedWithinItsTtl() {
        assertEquals(TicketStatus.WAITING, joinHot(2, 1, 0).status());

        AdmissionException full = assertThrows(AdmissionException.class, () -> joinHot(2, 2, 0));

        assertEquals(AdmissionException.Code.QUEUE_FULL, full.code());
        assertEquals(420, full.retryAfterSeconds());
    }

    /**
     * 구매자 live ticket이 한도(1)에 닿으면 거절하고 한도 미만이면 받는다. 한도가 0이면 검사를 끈다(live ticket이 몇 개여도 받는다).
     * hot SKU join과 campaign join 모두 같은 규칙이다.
     */
    @Test
    void joinRefusesABuyerAtTheLiveTicketLimitAcceptsOneBelowItAndZeroTurnsTheLimitOff() {
        AdmissionServiceImpl unlimited = new AdmissionServiceImpl(tickets, queueRepository, campaigns, policies,
                sellerSkus, Clock.systemUTC(), mock(PlatformTransactionManager.class),
                new AdmissionLimits(20, 100, Duration.ofMinutes(7), Duration.ofHours(2), 0), 100, Duration.ofSeconds(2));

        assertEquals(TicketStatus.CHECKOUT_ACTIVE, joinHot(0, 0, 0).status());
        assertEquals(AdmissionException.Code.LIVE_TICKET_LIMIT_REACHED,
                assertThrows(AdmissionException.class, () -> joinHot(0, 0, 1)).code());
        assertEquals(TicketStatus.CHECKOUT_ACTIVE, joinHot(unlimited,
                new AdmissionRequest.JoinSellerSkuQueue(sellerId, skuId, "buyer", "key"), 0, 0, 5).status());

        assertEquals(TicketStatus.CHECKOUT_ACTIVE, joinCampaign(admission, 0, 0).status());
        assertEquals(AdmissionException.Code.LIVE_TICKET_LIMIT_REACHED,
                assertThrows(AdmissionException.class, () -> joinCampaign(admission, 0, 1)).code());
        assertEquals(TicketStatus.CHECKOUT_ACTIVE, joinCampaign(unlimited, 0, 5).status());
    }

    /** campaign join도 점유 slot이 K 미만일 때만 checkout slot을 준다(K-1 -> 허용, K -> 대기). */
    @Test
    void campaignJoinGrantsASlotOnlyWhileActiveCheckoutsAreBelowK() {
        assertEquals(TicketStatus.CHECKOUT_ACTIVE, joinCampaign(admission, 1, 0).status());
        assertEquals(TicketStatus.WAITING, joinCampaign(admission, 2, 0).status());
    }

    /** 요청 필드 길이는 DB 열 한도(SKU 128, buyer 256, key 256)까지 받고 한 글자 넘으면 INVALID_REQUEST다. */
    @Test
    void joinRequestFieldsAreAcceptedUpToTheColumnLimitsAndRejectedBeyond() {
        UUID campaignId = UUID.randomUUID();
        String maxSku = "s".repeat(128);
        String maxBuyer = "b".repeat(256);
        String maxKey = "k".repeat(256);

        // 경계 값은 입력 검증을 지나 다음 단계(열려 있는 campaign 조회, 여기서는 없음)에서 멈춘다.
        assertThrows(CampaignException.class,
                () -> admission.join(new AdmissionRequest.JoinQueue(campaignId, maxSku, maxBuyer, maxKey)));
        assertEquals(TicketStatus.CHECKOUT_ACTIVE, joinHot(admission,
                new AdmissionRequest.JoinSellerSkuQueue(sellerId, maxSku, maxBuyer, maxKey), 0, 0, 0).status());
        for (AdmissionRequest.JoinQueue invalid : List.of(
                new AdmissionRequest.JoinQueue(campaignId, maxSku + "s", maxBuyer, maxKey),
                new AdmissionRequest.JoinQueue(campaignId, maxSku, maxBuyer + "b", maxKey),
                new AdmissionRequest.JoinQueue(campaignId, maxSku, maxBuyer, maxKey + "k"),
                new AdmissionRequest.JoinQueue(campaignId, " ", maxBuyer, maxKey))) {
            assertEquals(AdmissionException.Code.INVALID_REQUEST,
                    assertThrows(AdmissionException.class, () -> admission.join(invalid)).code());
        }
        for (AdmissionRequest.JoinSellerSkuQueue invalid : List.of(
                new AdmissionRequest.JoinSellerSkuQueue(sellerId, maxSku + "s", maxBuyer, maxKey),
                new AdmissionRequest.JoinSellerSkuQueue(sellerId, maxSku, maxBuyer + "b", maxKey),
                new AdmissionRequest.JoinSellerSkuQueue(sellerId, maxSku, maxBuyer, maxKey + "k"))) {
            assertEquals(AdmissionException.Code.INVALID_REQUEST,
                    assertThrows(AdmissionException.class, () -> admission.joinSellerSkuQueue(invalid)).code());
        }
    }

    /** 만료 sweep은 쌍마다 만료한 ticket 수를 합산하고, 다른 인스턴스가 잠근 쌍(BUSY)은 세지 않으며, 쌍 수를 batch로 제한한다. */
    @Test
    void expirySweepSumsExpiredTicketsPerPairSkipsBusyPairsAndCapsThePairsPerRun() {
        AdmissionServiceImpl capped = new AdmissionServiceImpl(tickets, queueRepository, campaigns, policies, sellerSkus,
                Clock.systemUTC(), mock(PlatformTransactionManager.class), LIMITS, 2, Duration.ofSeconds(2));
        Instant due = Instant.now().minusSeconds(1);
        String[] skus = {"s1", "s2", "s3", "s4"};
        List<DueTicketCandidate> candidates = new ArrayList<>();
        for (String sku : skus) {
            candidates.add(new DueTicketCandidate(UUID.randomUUID(), sellerId, sku, due));
        }
        when(queueRepository.findDueTicketCandidates(any(Instant.class), isNull(), anyInt(), any(Duration.class)))
                .thenReturn(candidates);
        when(queueRepository.tryLockCounter(sellerId, "s1")).thenReturn(QueueRepository.CounterLockResult.ACQUIRED);
        when(queueRepository.tryLockCounter(sellerId, "s2")).thenReturn(QueueRepository.CounterLockResult.BUSY);
        when(queueRepository.tryLockCounter(sellerId, "s3")).thenReturn(QueueRepository.CounterLockResult.ACQUIRED);
        when(queueRepository.expireDueTicketCandidates(eq(sellerId), eq("s1"), any(), any(Instant.class))).thenReturn(3);
        when(queueRepository.expireDueTicketCandidates(eq(sellerId), eq("s3"), any(), any(Instant.class))).thenReturn(2);
        AdmissionPolicy policy = new AdmissionPolicy(sellerId, "s1", 1);
        when(policies.findBySellerIdAndSkuId(eq(sellerId), anyString())).thenReturn(Optional.of(policy));
        when(tickets.countBySellerIdAndSkuIdAndCheckoutSlotHeldTrue(eq(sellerId), anyString())).thenReturn(1L);

        // batch 2: s1(3건 만료), s2(BUSY)까지만 시도한다. s3, s4는 다음 tick이다.
        assertEquals(3, capped.expireDueTickets());

        verify(queueRepository, never()).tryLockCounter(sellerId, "s3");
        verify(queueRepository, never()).tryLockCounter(sellerId, "s4");
    }

    /** 후보를 모두 소진하면 다음 sweep은 처음(cursor 없음)부터 시작하고, 만료가 0건인 쌍은 승격 조회를 하지 않는다. */
    @Test
    void expirySweepRestartsFromTheBeginningAfterConsumingEveryCandidateAndDoesNotPromoteWhenNothingExpired() {
        Instant due = Instant.now().minusSeconds(1);
        when(queueRepository.findDueTicketCandidates(any(Instant.class), any(), anyInt(), any(Duration.class)))
                .thenReturn(List.of(new DueTicketCandidate(UUID.randomUUID(), sellerId, "quiet", due)));
        when(queueRepository.tryLockCounter(sellerId, "quiet")).thenReturn(QueueRepository.CounterLockResult.ACQUIRED);
        when(queueRepository.expireDueTicketCandidates(eq(sellerId), eq("quiet"), any(), any(Instant.class)))
                .thenReturn(0);

        assertEquals(0, admission.expireDueTickets());
        assertEquals(0, admission.expireDueTickets());

        // 두 번째 호출의 cursor 인자가 null이어야 한다(후보를 다 소비했으므로 처음부터).
        verify(queueRepository, times(2)).findDueTicketCandidates(any(Instant.class), isNull(), anyInt(),
                any(Duration.class));
        verify(tickets, never()).countBySellerIdAndSkuIdAndCheckoutSlotHeldTrue(eq(sellerId), eq("quiet"));
    }
}
