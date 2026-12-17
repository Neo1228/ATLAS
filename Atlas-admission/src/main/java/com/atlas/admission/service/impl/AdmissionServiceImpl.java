package com.atlas.admission.service.impl;

import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.admission.dto.response.AdmissionResponse;
import com.atlas.admission.dto.request.AdmissionRequest;
import com.atlas.admission.persistence.projection.DueTicketCandidate;
import com.atlas.admission.persistence.projection.DueTicketCandidate.DueTicketCursor;
import com.atlas.admission.service.AdmissionService;
import com.atlas.admission.config.AdmissionLimits.AdmissionExpirySweepPolicy;
import com.atlas.admission.config.AdmissionLimits;
import com.atlas.admission.exception.AdmissionException;
import com.atlas.admission.model.CheckoutSlotReleaseReason;
import com.atlas.admission.model.TicketStatus;
import com.atlas.admission.persistence.entity.QueueTicket;
import com.atlas.admission.repository.TicketRepository;
import com.atlas.admission.repository.QueueRepository;
import com.atlas.admission.repository.AdmissionPolicyRepository;
import com.atlas.admission.repository.AdmissionFairnessMetricsRepository;
import com.atlas.admission.persistence.projection.AdmissionFairnessSnapshot;
import com.atlas.admission.persistence.entity.AdmissionPolicy;
import com.atlas.admission.exception.CampaignException;
import com.atlas.admission.service.CampaignService;
import com.atlas.catalog.service.SellerSkuService;
import com.atlas.catalog.model.ProductSalesChannel;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Service
public class AdmissionServiceImpl implements AdmissionService {
    private static final Logger LOGGER = LoggerFactory.getLogger(AdmissionServiceImpl.class);
    private final TicketRepository tickets;
    private final QueueRepository queueRepository;
    private final CampaignService campaigns;
    private final AdmissionPolicyRepository policies;
    private final AdmissionFairnessMetricsRepository fairnessMetrics;
    private final SellerSkuService sellerSkus;
    private final Clock clock;
    private final PlatformTransactionManager transactionManager;
    private final AdmissionExpirySweepPolicy expirySweepPolicy;
    private final AdmissionLimits limits;

    public AdmissionServiceImpl(TicketRepository tickets, QueueRepository queueRepository,
            CampaignService campaigns, AdmissionPolicyRepository policies,
            AdmissionFairnessMetricsRepository fairnessMetrics, SellerSkuService sellerSkus,
            Clock clock, PlatformTransactionManager transactionManager, AdmissionLimits limits,
            @Value("${atlas.admission.expiry-sweep-batch-size:100}") int expiryBatchSize,
            @Value("${atlas.admission.expiry-sweep-time-budget:PT2S}") Duration expiryTimeBudget) {
        this.tickets = Objects.requireNonNull(tickets);
        this.queueRepository = Objects.requireNonNull(queueRepository);
        this.campaigns = Objects.requireNonNull(campaigns);
        this.policies = Objects.requireNonNull(policies);
        this.fairnessMetrics = Objects.requireNonNull(fairnessMetrics);
        this.sellerSkus = Objects.requireNonNull(sellerSkus);
        this.clock = Objects.requireNonNull(clock);
        this.transactionManager = Objects.requireNonNull(transactionManager);
        this.limits = Objects.requireNonNull(limits);
        this.expirySweepPolicy = new AdmissionExpirySweepPolicy(expiryBatchSize, expiryTimeBudget);
    }

    @Override
    @Transactional(readOnly = true)
    public AdmissionResponse.FairnessSnapshot fairnessSnapshot() {
        AdmissionFairnessSnapshot snapshot = fairnessMetrics.snapshot();
        return new AdmissionResponse.FairnessSnapshot(snapshot.worstJainIndex(), snapshot.maxRepeatShare(),
                snapshot.waiterExpiredRatio());
    }

    @Override
    public void configureSellerSkuPolicy(AdmissionRequest.ConfigureSellerSkuPolicy request) {
        if (request == null) throw new AdmissionException(AdmissionException.Code.INVALID_REQUEST,
                "Seller-SKU admission policy request is required");
        UUID sellerId = request.sellerId();
        String skuId = request.skuId();
        int maxActiveCheckouts = limits.resolveMaxActiveCheckouts(request.maxActiveCheckouts());
        if (sellerId == null || blank(skuId) || skuId.length() > 128
                || !limits.allowsMaxActiveCheckouts(maxActiveCheckouts)) {
            throw new AdmissionException(AdmissionException.Code.INVALID_REQUEST, "Invalid seller-SKU admission policy");
        }
        // catalog 소유 SKU read는 admission write transaction 밖에서 수행한다.
        if (sellerSkus.findOrderableSellerSku(sellerId, skuId, ProductSalesChannel.CAMPAIGN) == null) {
            throw new AdmissionException(AdmissionException.Code.INVALID_REQUEST, "Unknown Seller-SKU");
        }
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            queueRepository.createCounterIfAbsent(sellerId, skuId);
            if (!lockCounter(sellerId, skuId)) {
                throw new IllegalStateException("Admission counter initialization failed");
            }
            AdmissionPolicy policy = policies.findBySellerIdAndSkuId(sellerId, skuId)
                    .orElseGet(() -> new AdmissionPolicy(sellerId, skuId, maxActiveCheckouts));
            policy.setMaxActiveCheckouts(maxActiveCheckouts);
            policies.save(policy);
            Instant now = clock.instant();
            queueRepository.expireDueTicketsForSellerSku(sellerId, skuId, now);
            promote(sellerId, skuId, now);
        });
    }

    public AdmissionResponse.QueueTicket join(AdmissionRequest.JoinQueue request) {
        if (request == null || request.campaignId() == null || blank(request.skuId())
                || request.skuId().length() > 128 || blank(request.buyerRef()) || request.buyerRef().length() > 256
                || blank(request.idempotencyKey()) || request.idempotencyKey().length() > 256) {
            throw new AdmissionException(AdmissionException.Code.INVALID_REQUEST, "Invalid queue join request");
        }
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        AdmissionResponse.QueueTicket prior = template.execute(status -> {
            AdmissionResponse.QueueTicket found = findByKey(request.campaignId(), request.idempotencyKey());
            return found == null ? null : replayPrior(found, request);
        });
        if (prior != null) return prior;
        Optional<AdmissionResponse.Campaign> preview = template.execute(status ->
                campaigns.findOpenForAdmission(request.campaignId(), request.skuId()));
        if (preview == null || preview.isEmpty()) {
            return Objects.requireNonNull(template.execute(status -> {
                AdmissionResponse.QueueTicket concurrentPrior = findByKey(request.campaignId(),
                        request.idempotencyKey());
                if (concurrentPrior != null) return replayPrior(concurrentPrior, request);
                throw new CampaignException(CampaignException.Code.NOT_ELIGIBLE,
                        "Campaign is not open SKU " + request.skuId() + ": " + request.campaignId());
            }));
        }
        // catalog 소유 SKU read는 admission write transaction 밖에서 수행한다.
        requireSellerSku(preview.get());
        return Objects.requireNonNull(template.execute(status -> {
            Optional<AdmissionResponse.Campaign> openCampaign = campaigns.findOpenForAdmission(
                    request.campaignId(), request.skuId());
            if (openCampaign.isEmpty()) {
                AdmissionResponse.QueueTicket concurrentPrior = findByKey(request.campaignId(),
                        request.idempotencyKey());
                if (concurrentPrior != null) return replayPrior(concurrentPrior, request);
                throw new CampaignException(CampaignException.Code.NOT_ELIGIBLE,
                        "Campaign is not open SKU " + request.skuId() + ": " + request.campaignId());
            }
            AdmissionResponse.Campaign campaign = openCampaign.get();
            queueRepository.createCounterIfAbsent(campaign.sellerId(), campaign.skuId());
            if (!lockCounter(campaign.sellerId(), campaign.skuId())) {
                throw new IllegalStateException("Admission counter initialization failed");
            }
            AdmissionPolicy policy = requirePolicy(campaign.sellerId(), campaign.skuId());
            Instant now = clock.instant();
            expireDueTicketsForSellerSku(campaign.sellerId(), campaign.skuId(), now);
            AdmissionResponse.QueueTicket concurrentPrior = findByKey(request.campaignId(), request.idempotencyKey());
            if (concurrentPrior != null) {
                requireSamePayload(concurrentPrior, request);
                return requireTicket(request.campaignId(), concurrentPrior.ticketId());
            }
            // 같은 구매자의 live ticket 수는 counter 잠금 안에서 센다: 이 Seller-SKU의 다른 join이 검사와 삽입 사이에 끼어들 수 없다.
            if (limits.maxLiveTicketsPerBuyer() > 0 && queueRepository.countLiveTickets(
                    campaign.sellerId(), campaign.skuId(), request.buyerRef()) >= limits.maxLiveTicketsPerBuyer()) {
                throw new AdmissionException(AdmissionException.Code.LIVE_TICKET_LIMIT_REACHED,
                        "Buyer already holds a live ticket for this Seller-SKU: " + request.skuId());
            }
            // 빈 slot이 있어도 먼저 기존 대기자를 승격한다. 새 join이 대기자를 추월하지 않게 한다(ADR-0132).
            promote(campaign.sellerId(), campaign.skuId(), now);
            short buyerPriority = resolveBuyerPriority(campaign.sellerId(), campaign.skuId(),
                    request.buyerRef(), now);
            long sequence = queueRepository.incrementSequence(campaign.sellerId(), campaign.skuId());
            long active = tickets.countBySellerIdAndSkuIdAndCheckoutSlotHeldTrue(campaign.sellerId(),
                    campaign.skuId());
            boolean slot = active < policy.getMaxActiveCheckouts();
            Instant expiresAt = now.plus(campaign.queueTicketTtl());
            QueueTicket ticket = tickets.save(new QueueTicket(request.campaignId(), campaign.sellerId(),
                    request.skuId(), request.buyerRef(), request.idempotencyKey(), sequence, buyerPriority,
                    slot ? TicketStatus.CHECKOUT_ACTIVE : TicketStatus.WAITING,
                    expiresAt, now, slot ? now : null, slot));
            return requireTicket(request.campaignId(), ticket.getTicketId());
        }));
    }

    @Override
    @Transactional
    public void markHotSku(UUID sellerId, String skuId, boolean hotSku) {
        if (sellerId == null || blank(skuId)) {
            throw new AdmissionException(AdmissionException.Code.INVALID_REQUEST, "Seller and SKU are required");
        }
        queueRepository.createCounterIfAbsent(sellerId, skuId);
        if (!lockCounter(sellerId, skuId)) {
            throw new IllegalStateException("Admission counter initialization failed");
        }
        AdmissionPolicy policy = policies.findBySellerIdAndSkuId(sellerId, skuId)
                .orElseThrow(() -> new AdmissionException(AdmissionException.Code.INVALID_REQUEST,
                        "Seller-SKU admission policy is not configured: " + skuId));
        policy.setHotSku(hotSku);
        policies.save(policy);
    }

    @Override
    public AdmissionResponse.SellerSkuQueueTicket joinSellerSkuQueue(AdmissionRequest.JoinSellerSkuQueue request) {
        if (request == null || request.sellerId() == null || blank(request.skuId())
                || request.skuId().length() > 128 || blank(request.buyerRef()) || request.buyerRef().length() > 256
                || blank(request.idempotencyKey()) || request.idempotencyKey().length() > 256) {
            throw new AdmissionException(AdmissionException.Code.INVALID_REQUEST, "Invalid Seller-SKU queue join request");
        }
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        AdmissionResponse.SellerSkuQueueTicket prior = template.execute(status -> {
            AdmissionResponse.SellerSkuQueueTicket found = findHotByKey(request);
            return found == null ? null : replayHotPrior(found, request);
        });
        if (prior != null) return prior;
        requireHotPolicy(request.sellerId(), request.skuId());
        // catalog 소유 SKU read는 admission write transaction 밖에서 수행한다.
        requireHotSellerSku(request.sellerId(), request.skuId());
        return Objects.requireNonNull(template.execute(status -> {
            AdmissionPolicy policy = requireHotPolicy(request.sellerId(), request.skuId());
            queueRepository.createCounterIfAbsent(request.sellerId(), request.skuId());
            if (!lockCounter(request.sellerId(), request.skuId())) {
                throw new IllegalStateException("Admission counter initialization failed");
            }
            Instant now = clock.instant();
            expireDueTicketsForSellerSku(request.sellerId(), request.skuId(), now);
            AdmissionResponse.SellerSkuQueueTicket concurrentPrior = findHotByKey(request);
            if (concurrentPrior != null) return replayHotPrior(concurrentPrior, request);
            if (limits.maxLiveTicketsPerBuyer() > 0 && queueRepository.countLiveTickets(
                    request.sellerId(), request.skuId(), request.buyerRef()) >= limits.maxLiveTicketsPerBuyer()) {
                throw new AdmissionException(AdmissionException.Code.LIVE_TICKET_LIMIT_REACHED,
                        "Buyer already holds a live ticket for this Seller-SKU: " + request.skuId());
            }
            // 빈 slot이 있어도 먼저 기존 대기자를 승격한다. 새 join이 대기자를 추월하지 않게 한다(ADR-0132).
            promote(request.sellerId(), request.skuId(), now);
            short buyerPriority = resolveBuyerPriority(request.sellerId(), request.skuId(), request.buyerRef(),
                    now);
            long sequence = queueRepository.incrementSequence(request.sellerId(), request.skuId());
            long active = tickets.countBySellerIdAndSkuIdAndCheckoutSlotHeldTrue(request.sellerId(),
                    request.skuId());
            boolean slot = active < policy.getMaxActiveCheckouts();
            Duration ttl = limits.defaultTicketTtl();
            Instant expiresAt = now.plus(ttl);
            if (!slot) {
                long ahead = queueRepository.countWaitingAhead(
                        request.sellerId(), request.skuId(), buyerPriority, sequence, now);
                long position = ahead + 1;
                long estimate = estimateWaitSeconds(position, policy.getMaxActiveCheckouts(), ttl);
                if (estimate > ttl.toSeconds()) {
                    // TTL 안에 승격될 수 없는 대기 ticket은 조회·만료 비용만 만든다. ticket을 발급하지 않고 되돌린다.
                    throw new AdmissionException(AdmissionException.Code.QUEUE_FULL,
                            "Popular SKU queue cannot serve another ticket within the ticket TTL; retry after "
                                    + ttl.toSeconds() + "s", ttl.toSeconds());
                }
            }
            QueueTicket ticket = tickets.save(new QueueTicket(null, request.sellerId(), request.skuId(),
                    request.buyerRef(), request.idempotencyKey(), sequence, buyerPriority,
                    slot ? TicketStatus.CHECKOUT_ACTIVE : TicketStatus.WAITING,
                    expiresAt, now, slot ? now : null, slot));
            return toSellerSkuResponse(ticket, policy);
        }));
    }

    @Override
    @Transactional(readOnly = true)
    public AdmissionResponse.SellerSkuQueueTicket findSellerSkuTicket(UUID sellerId, String skuId, UUID ticketId) {
        QueueTicket ticket = requireHotTicket(sellerId, skuId, ticketId);
        return toSellerSkuResponse(ticket, requirePolicy(sellerId, skuId));
    }

    @Override
    @Transactional
    public AdmissionResponse.SellerSkuQueueTicket requireSellerSkuCheckoutSlot(
            UUID sellerId, String skuId, UUID ticketId, String buyerRef) {
        QueueTicket ticket = requireHotTicket(sellerId, skuId, ticketId);
        if (blank(buyerRef) || !ticket.getBuyerRef().equals(buyerRef)) throw hotTicketNotFound(ticketId);
        if (!lockCounter(sellerId, skuId)) throw hotTicketNotFound(ticketId);
        expireDueTicketsForSellerSku(sellerId, skuId, clock.instant());
        ticket = requireHotTicket(sellerId, skuId, ticketId);
        AdmissionPolicy policy = requirePolicy(sellerId, skuId);
        if (ticket.getStatus() == TicketStatus.WAITING) {
            AdmissionResponse.SellerSkuQueueTicket waiting = toSellerSkuResponse(ticket, policy);
            throw new AdmissionException(AdmissionException.Code.QUEUE_WAITING,
                    "Queue ticket is still waiting at position " + waiting.position(),
                    waiting.retryAfterSeconds());
        }
        if (!ticket.isCheckoutSlotHeld() || (ticket.getStatus() != TicketStatus.CHECKOUT_ACTIVE
                && ticket.getStatus() != TicketStatus.CHECKOUT_STARTED)) {
            throw new AdmissionException(AdmissionException.Code.CHECKOUT_SLOT_UNAVAILABLE,
                    "Ticket does not hold an available checkout slot: " + ticketId);
        }
        if (ticket.getStatus() == TicketStatus.CHECKOUT_ACTIVE) {
            tickets.markHotSkuCheckoutStarted(ticketId, TicketStatus.CHECKOUT_STARTED, clock.instant());
        }
        return toSellerSkuResponse(requireHotTicket(sellerId, skuId, ticketId), policy);
    }

    @Override
    @Transactional
    public AdmissionResponse.SellerSkuQueueTicket releaseSellerSkuCheckoutSlot(
            UUID ticketId, CheckoutSlotReleaseReason reason) {
        if (ticketId == null || reason == null) {
            throw new AdmissionException(AdmissionException.Code.INVALID_REQUEST, "Ticket and release reason are required");
        }
        QueueTicket ticket = tickets.findById(ticketId)
                .filter(found -> found.getCampaignId() == null)
                .orElseThrow(() -> hotTicketNotFound(ticketId));
        if (!lockCounter(ticket.getSellerId(), ticket.getSkuId())) throw hotTicketNotFound(ticketId);
        expireDueTicketsForSellerSku(ticket.getSellerId(), ticket.getSkuId(), clock.instant());
        ticket = tickets.findById(ticketId).filter(found -> found.getCampaignId() == null)
                .orElseThrow(() -> hotTicketNotFound(ticketId));
        if (!ticket.isCheckoutSlotHeld()) {
            return toSellerSkuResponse(ticket, requirePolicy(ticket.getSellerId(), ticket.getSkuId()));
        }
        TicketStatus status = switch (reason) {
            case INITIAL_AUTHORIZE_SUBMITTED -> TicketStatus.CHECKOUT_SUBMITTED;
            case CHECKOUT_WINDOW_EXPIRED -> TicketStatus.EXPIRED;
            case INVENTORY_UNAVAILABLE, BUYER_CANCELLED, PRODUCT_NOT_ORDERABLE -> TicketStatus.CHECKOUT_FAILED;
        };
        tickets.releaseHotSkuSlot(ticketId, status);
        promote(ticket.getSellerId(), ticket.getSkuId());
        return toSellerSkuResponse(tickets.findById(ticketId).orElseThrow(() -> hotTicketNotFound(ticketId)),
                requirePolicy(ticket.getSellerId(), ticket.getSkuId()));
    }

    @Override
    @Transactional(readOnly = true)
    public boolean isHotSku(UUID sellerId, String skuId) {
        if (sellerId == null || blank(skuId)) return false;
        return policies.findBySellerIdAndSkuId(sellerId, skuId).map(AdmissionPolicy::isHotSku).orElse(false);
    }

    private AdmissionPolicy requireHotPolicy(UUID sellerId, String skuId) {
        AdmissionPolicy policy = policies.findBySellerIdAndSkuId(sellerId, skuId)
                .orElseThrow(() -> new AdmissionException(AdmissionException.Code.INVALID_REQUEST,
                        "Seller-SKU admission policy is not configured: " + skuId));
        if (!policy.isHotSku()) {
            throw new AdmissionException(AdmissionException.Code.INVALID_REQUEST,
                    "Seller-SKU is not marked hot: " + skuId);
        }
        return policy;
    }

    private void requireHotSellerSku(UUID sellerId, String skuId) {
        if (sellerSkus.findOrderableSellerSku(sellerId, skuId, ProductSalesChannel.ONLINE_STORE) == null) {
            throw new AdmissionException(AdmissionException.Code.INVALID_REQUEST,
                    "Seller-SKU is not orderable in the online store: " + skuId);
        }
    }

    private AdmissionResponse.SellerSkuQueueTicket findHotByKey(AdmissionRequest.JoinSellerSkuQueue request) {
        return tickets.findBySellerIdAndSkuIdAndIdempotencyKeyAndCampaignIdIsNull(
                        request.sellerId(), request.skuId(), request.idempotencyKey())
                .map(ticket -> toSellerSkuResponse(ticket, requirePolicy(request.sellerId(), request.skuId())))
                .orElse(null);
    }

    private AdmissionResponse.SellerSkuQueueTicket replayHotPrior(
            AdmissionResponse.SellerSkuQueueTicket prior, AdmissionRequest.JoinSellerSkuQueue request) {
        if (!tickets.existsBySellerIdAndSkuIdAndTicketIdAndBuyerRefAndCampaignIdIsNull(
                request.sellerId(), request.skuId(), prior.ticketId(), request.buyerRef())) {
            throw new AdmissionException(AdmissionException.Code.IDEMPOTENCY_PAYLOAD_MISMATCH,
                    "Idempotency key was already used with a different payload: " + request.skuId()
                            + "/" + request.idempotencyKey());
        }
        return prior;
    }

    private QueueTicket requireHotTicket(UUID sellerId, String skuId, UUID ticketId) {
        if (sellerId == null || blank(skuId) || ticketId == null) throw hotTicketNotFound(ticketId);
        return tickets.findBySellerIdAndSkuIdAndTicketId(sellerId, skuId, ticketId)
                .filter(ticket -> ticket.getCampaignId() == null)
                .orElseThrow(() -> hotTicketNotFound(ticketId));
    }

    private static AdmissionException hotTicketNotFound(UUID ticketId) {
        return new AdmissionException(AdmissionException.Code.TICKET_NOT_FOUND,
                "Popular SKU queue ticket not found: " + ticketId);
    }

    private AdmissionResponse.SellerSkuQueueTicket toSellerSkuResponse(QueueTicket ticket, AdmissionPolicy policy) {
        if (ticket.getStatus() != TicketStatus.WAITING) {
            return new AdmissionResponse.SellerSkuQueueTicket(ticket.getTicketId(), ticket.getSellerId(),
                    ticket.getSkuId(), ticket.getBuyerRef(), ticket.getSequence(), ticket.getStatus(),
                    ticket.getExpiresAt(), ticket.isCheckoutSlotHeld(), 0, 0, 0, 0);
        }
        long ahead = queueRepository.countWaitingAhead(ticket.getSellerId(), ticket.getSkuId(),
                ticket.getBuyerPriority(), ticket.getSequence(), clock.instant());
        long position = ahead + 1;
        long estimate = estimateWaitSeconds(position, policy.getMaxActiveCheckouts(), limits.defaultTicketTtl());
        long retryAfter = Math.min(30, Math.max(2, Math.ceilDiv(estimate, 4)));
        return new AdmissionResponse.SellerSkuQueueTicket(ticket.getTicketId(), ticket.getSellerId(),
                ticket.getSkuId(), ticket.getBuyerRef(), ticket.getSequence(), ticket.getStatus(),
                ticket.getExpiresAt(), ticket.isCheckoutSlotHeld(), position, ahead, estimate, retryAfter);
    }

    /** 같은 wave에서 이미 승격된 구매자는 첫 turn 구매자 뒤로 보낸다. wave가 비면 모두 0에서 다시 시작한다. */
    private short resolveBuyerPriority(UUID sellerId, String skuId, String buyerRef, Instant now) {
        Instant waveStart = queueRepository.startOrResumeWave(sellerId, skuId, now);
        return queueRepository.servedInWave(sellerId, skuId, buyerRef, waveStart) ? (short) 1 : 0;
    }

    /**
     * 현재 K와 ticket TTL로 계산한 대기 시간 상한. slot 하나가 TTL 안에 반드시 끝난다는 보장만 쓰므로
     * 실제 대기보다 크거나 같다(하한이 아니라 상한). 확정 시간으로 표현하지 않는다(ADR-0124).
     */
    private static long estimateWaitSeconds(long position, int maxActiveCheckouts, Duration ticketTtl) {
        return Math.ceilDiv(position, (long) maxActiveCheckouts) * ticketTtl.toSeconds();
    }

    private AdmissionResponse.QueueTicket replayPrior(AdmissionResponse.QueueTicket prior, AdmissionRequest.JoinQueue request) {
        requireSamePayload(prior, request);
        queueRepository.createCounterIfAbsent(prior.sellerId(), prior.skuId());
        if (!lockCounter(prior.sellerId(), prior.skuId())) {
            throw new IllegalStateException("Admission counter initialization failed");
        }
        expireDueTicketsForSellerSku(prior.sellerId(), prior.skuId(), clock.instant());
        return requireTicket(request.campaignId(), prior.ticketId());
    }

    private CatalogResponse.SellerSku requireSellerSku(AdmissionResponse.Campaign campaign) {
        CatalogResponse.SellerSku sellerSku = sellerSkus.findOrderableSellerSku(
                campaign.sellerId(), campaign.skuId(), ProductSalesChannel.CAMPAIGN);
        if (sellerSku == null) throw new AdmissionException(AdmissionException.Code.INVALID_REQUEST, "Campaign Seller-SKU is not registered");
        return sellerSku;
    }
    private AdmissionPolicy requirePolicy(UUID sellerId, String skuId) {
        return policies.findBySellerIdAndSkuId(sellerId, skuId)
                .orElseThrow(() -> new AdmissionException(AdmissionException.Code.INVALID_REQUEST, "Seller-SKU admission policy is not configured"));
    }


    @Override
    @Transactional(readOnly = true)
    public AdmissionResponse.QueueTicket find(UUID campaignId, UUID ticketId) {
        return tickets.findByCampaignIdAndTicketId(campaignId, ticketId)
                .map(AdmissionServiceImpl::toResponse)
                .orElseThrow(() -> new AdmissionException(AdmissionException.Code.TICKET_NOT_FOUND,
                        "Ticket not found: " + ticketId + " in campaign: " + campaignId));
    }

    @Override
    @Transactional
    public AdmissionResponse.QueueTicket requireCheckoutSlot(UUID campaignId, UUID ticketId) {
        requireTicketKey(campaignId, ticketId);
        AdmissionResponse.QueueTicket ticket = requireTicket(campaignId, ticketId);
        if (!lockCounter(ticket.sellerId(), ticket.skuId())) throw ticketNotFound(campaignId, ticketId);
        expireDueTicketsForSellerSku(ticket.sellerId(), ticket.skuId(), clock.instant());
        ticket = requireTicket(campaignId, ticketId);
        if (!ticket.checkoutSlotHeld() || (ticket.status() != TicketStatus.CHECKOUT_ACTIVE && ticket.status() != TicketStatus.CHECKOUT_STARTED)) {
            throw new AdmissionException(AdmissionException.Code.CHECKOUT_SLOT_UNAVAILABLE, "Ticket does not hold an available checkout slot: " + campaignId + "/" + ticketId);
        }
        return ticket;
    }

    @Override
    @Transactional
    public AdmissionResponse.QueueTicket startCheckout(UUID campaignId, UUID ticketId) {
        requireTicketKey(campaignId, ticketId);
        AdmissionResponse.QueueTicket ticket = requireTicket(campaignId, ticketId);
        if (!lockCounter(ticket.sellerId(), ticket.skuId())) throw ticketNotFound(campaignId, ticketId);
        expireDueTicketsForSellerSku(ticket.sellerId(), ticket.skuId(), clock.instant());
        ticket = requireTicket(campaignId, ticketId);
        if (ticket.status() == TicketStatus.CHECKOUT_ACTIVE && ticket.checkoutSlotHeld()) {
            tickets.markCheckoutStarted(campaignId, ticketId, TicketStatus.CHECKOUT_STARTED, clock.instant());
        } else if (!(ticket.status() == TicketStatus.CHECKOUT_STARTED && ticket.checkoutSlotHeld())) {
            throw new AdmissionException(AdmissionException.Code.CHECKOUT_SLOT_UNAVAILABLE, "Ticket does not hold an available checkout slot: " + campaignId + "/" + ticketId);
        }
        return requireTicket(campaignId, ticketId);
    }

    @Override
    @Transactional
    public AdmissionResponse.QueueTicket releaseCheckoutSlot(UUID campaignId, UUID ticketId, CheckoutSlotReleaseReason reason) {
        requireTicketKey(campaignId, ticketId);
        if (reason == null) throw new AdmissionException(AdmissionException.Code.INVALID_REQUEST, "Release reason is required");
        AdmissionResponse.QueueTicket ticket = requireTicket(campaignId, ticketId);
        if (!lockCounter(ticket.sellerId(), ticket.skuId())) throw ticketNotFound(campaignId, ticketId);
        expireDueTicketsForSellerSku(ticket.sellerId(), ticket.skuId(), clock.instant());
        ticket = requireTicket(campaignId, ticketId);
        if (!ticket.checkoutSlotHeld()) return ticket;
        TicketStatus status = switch (reason) {
            case INITIAL_AUTHORIZE_SUBMITTED -> TicketStatus.CHECKOUT_SUBMITTED;
            case CHECKOUT_WINDOW_EXPIRED -> TicketStatus.EXPIRED;
            case INVENTORY_UNAVAILABLE, BUYER_CANCELLED, PRODUCT_NOT_ORDERABLE -> TicketStatus.CHECKOUT_FAILED;
        };
        tickets.releaseSlot(campaignId, ticketId, status);
        promote(ticket.sellerId(), ticket.skuId());
        return requireTicket(campaignId, ticketId);
    }

    @Override
    public synchronized int expireDueTickets() {
        Instant now = clock.instant();
        long deadline = System.nanoTime() + expirySweepPolicy.timeBudget().toNanos();
        // 다중 인스턴스에서 공유하지 않는 JVM cursor를 두면 다른 replica가 전진시킨 위치를 건너뛸 수 있다.
        // 만료 후보 조회를 매번 처음부터 시작해 correctness를 우선하고, batch·time budget으로 비용을 제한한다.
        List<DueTicketCandidate> candidates = queueRepository.findDueTicketCandidates(
                now, null, expirySweepPolicy.candidateWindowSize(), expirySweepPolicy.timeBudget());
        if (candidates.isEmpty()) return 0;

        TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);
        transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        Set<SellerSkuKey> visitedPairs = new HashSet<>();
        int attemptedPairs = 0;
        int consumedRows = 0;
        int expired = 0;
        for (DueTicketCandidate candidate : candidates) {
            if (System.nanoTime() >= deadline && consumedRows > 0) break;
            SellerSkuKey pair = new SellerSkuKey(candidate.sellerId(), candidate.skuId());
            if (visitedPairs.add(pair)) {
                if (attemptedPairs >= expirySweepPolicy.batchSize()) break;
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
                    if (changed == null || changed >= 0) expired += changed == null ? 0 : changed;
                } catch (MissingAdmissionCounterException exception) {
                    LOGGER.error("Admission expiry candidate has no counter; sellerId={} skuId={}",
                            pair.sellerId(), pair.skuId());
                } catch (RuntimeException exception) {
                    LOGGER.warn("Admission expiry failed for seller-SKU; failureType={}",
                            exception.getClass().getSimpleName());
                }
            }
            consumedRows++;
        }
        return expired;
    }

    private int timeoutSecondsUntil(long deadline) {
        long remainingNanos = deadline - System.nanoTime();
        long remainingSeconds = Duration.ofNanos(Math.max(0, remainingNanos)).toSeconds();
        return Math.max(1, Math.min(
                Math.toIntExact(expirySweepPolicy.timeBudget().toSeconds()),
                Math.toIntExact(remainingSeconds)));
    }


    private static final class MissingAdmissionCounterException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private record SellerSkuKey(UUID sellerId, String skuId) { }

    private int expireDueTicketsForSellerSku(UUID sellerId, String skuId, Instant now) {
        int expired = queueRepository.expireDueTicketsForSellerSku(sellerId, skuId, now);
        if (expired > 0) promote(sellerId, skuId);
        return expired;
    }

    private int expireDueTicketCandidates(UUID sellerId, String skuId, List<UUID> ticketIds, Instant now) {
        int expired = queueRepository.expireDueTicketCandidates(sellerId, skuId, ticketIds, now);
        if (expired > 0) promote(sellerId, skuId);
        return expired;
    }

    private AdmissionResponse.QueueTicket findByKey(UUID campaignId, String key) {
        return tickets.findByCampaignIdAndIdempotencyKey(campaignId, key).map(AdmissionServiceImpl::toResponse).orElse(null);
    }

    private AdmissionResponse.QueueTicket requireSamePayload(AdmissionResponse.QueueTicket prior, AdmissionRequest.JoinQueue request) {
        if (!tickets.existsByCampaignIdAndTicketIdAndSkuIdAndBuyerRef(request.campaignId(), prior.ticketId(), request.skuId(), request.buyerRef())) {
            throw new AdmissionException(AdmissionException.Code.IDEMPOTENCY_PAYLOAD_MISMATCH, "Idempotency key was already used with a different payload: " + request.campaignId() + "/" + request.idempotencyKey());
        }
        return prior;
    }

    private boolean lockCounter(UUID sellerId, String skuId) { return queueRepository.lockCounter(sellerId, skuId); }

    private AdmissionResponse.QueueTicket requireTicket(UUID campaignId, UUID ticketId) {
        AdmissionResponse.QueueTicket ticket = find(campaignId, ticketId);
        if (ticket == null) throw ticketNotFound(campaignId, ticketId);
        return ticket;
    }

    private static AdmissionException ticketNotFound(UUID campaignId, UUID ticketId) {
        return new AdmissionException(AdmissionException.Code.TICKET_NOT_FOUND, "Unknown ticket: " + campaignId + "/" + ticketId);
    }

    private static void requireTicketKey(UUID campaignId, UUID ticketId) {
        if (campaignId == null || ticketId == null) throw new AdmissionException(AdmissionException.Code.INVALID_REQUEST, "Campaign and ticket IDs are required");
    }

    private void promote(UUID sellerId, String skuId) {
        promote(sellerId, skuId, clock.instant());
    }

    private void promote(UUID sellerId, String skuId, Instant now) {
        long active = tickets.countBySellerIdAndSkuIdAndCheckoutSlotHeldTrue(sellerId, skuId);
        int slots = requirePolicyForPromotion(sellerId, skuId) - Math.toIntExact(active);
        if (slots <= 0) return;
        List<UUID> waiting = tickets.findWaitingForSellerSku(sellerId, skuId, TicketStatus.WAITING, now, PageRequest.of(0, slots));
        // 승격된 ticket의 checkout 창은 slot 획득 시점부터 시작합니다. join 즉시 slot을 얻은 ticket과 같이
        // Campaign ticket은 Campaign TTL을, Campaign 없는 인기 상품 ticket은 admission 기본 TTL을 씁니다.
        Map<UUID, Duration> checkoutSlotWindows = new HashMap<>();
        for (UUID ticketId : waiting) {
            QueueTicket waitingTicket = requireWaitingTicket(ticketId);
            Duration checkoutSlotWindow;
            if (waitingTicket.getCampaignId() == null) {
                checkoutSlotWindow = limits.defaultTicketTtl();
            } else {
                checkoutSlotWindow = checkoutSlotWindows.computeIfAbsent(waitingTicket.getCampaignId(),
                        campaignId -> campaigns.find(campaignId).queueTicketTtl());
            }
            queueRepository.activateWaitingTicket(ticketId, now, checkoutSlotWindow);
        }
    }

    private QueueTicket requireWaitingTicket(UUID ticketId) {
        return tickets.findById(ticketId)
                .orElseThrow(() -> new IllegalStateException("Waiting ticket disappeared during promotion: " + ticketId));
    }

    private int requirePolicyForPromotion(UUID sellerId, String skuId) {
        return requirePolicy(sellerId, skuId).getMaxActiveCheckouts();
    }

    private static AdmissionResponse.QueueTicket toResponse(QueueTicket entity) {
        return new AdmissionResponse.QueueTicket(entity.getTicketId(), entity.getCampaignId(), entity.getSellerId(), entity.getSkuId(), entity.getBuyerRef(), entity.getSequence(), entity.getStatus(), entity.getExpiresAt(), entity.isCheckoutSlotHeld());
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }
}
