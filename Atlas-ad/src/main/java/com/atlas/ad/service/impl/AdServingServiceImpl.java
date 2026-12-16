package com.atlas.ad.service.impl;

import com.atlas.ad.config.AdProperties;
import com.atlas.ad.dto.request.AdRequest;
import com.atlas.ad.dto.response.AdResponse;
import com.atlas.ad.exception.AdException;
import com.atlas.ad.model.AdCloseState.Reason;
import com.atlas.ad.model.AdEventType;
import com.atlas.ad.model.AdLedgerEntryType;
import com.atlas.ad.model.AdNoBidReason;
import com.atlas.ad.model.AdPacing;
import com.atlas.ad.model.AdReservationStatus;
import com.atlas.ad.model.Money;
import com.atlas.ad.persistence.projection.AdProjections.AdCampaign;
import com.atlas.ad.persistence.projection.AdProjections.AdCreative;
import com.atlas.ad.persistence.projection.AdProjections.AdBidReservation;
import com.atlas.ad.persistence.projection.AdProjections.AdConversionCandidate;
import com.atlas.ad.persistence.projection.AdProjections.AdConversionItem;
import com.atlas.ad.persistence.projection.AdProjections.AdConvertedCandidate;
import com.atlas.ad.repository.AdBidRepository;
import com.atlas.ad.repository.AdConversionAdjustmentRepository;
import com.atlas.ad.repository.AdBudgetRepository;
import com.atlas.ad.repository.AdCampaignRepository;
import com.atlas.ad.repository.AdEventRepository;
import com.atlas.ad.repository.AdLedgerRepository;
import com.atlas.ad.service.AdDailyCloseService;
import com.atlas.ad.service.AdFrequencyCap;
import com.atlas.ad.service.AdServingService;
import com.atlas.order.dto.response.OrderViewResponse;
import com.atlas.order.exception.OrderException;
import com.atlas.order.model.OrderState;
import com.atlas.order.service.OrderService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class AdServingServiceImpl implements AdServingService {
    private static final Logger LOGGER = LoggerFactory.getLogger(AdServingServiceImpl.class);
    private static final List<String> EVENT_RESULTS = List.of("accepted", "duplicate", "duplicate_impression",
            "unmatched", "expired", "charged", "reconciled");
    private static final List<String> FREQUENCY_RESULTS = List.of("reserved", "capped", "unavailable",
            "missing_identity");
    private static final ThreadLocal<MessageDigest> SHA_256 = ThreadLocal.withInitial(() -> {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    });
    private static final HexFormat HEX = HexFormat.of();

    private final AdCampaignRepository campaigns;
    private final AdBudgetRepository budgets;
    private final AdBidRepository bids;
    private final AdEventRepository events;
    private final AdLedgerRepository ledger;
    private final AdConversionAdjustmentRepository adjustments;
    private final AdDailyCloseService dailyClose;
    private final AdProperties properties;
    private final OrderService orders;
    private final Optional<AdFrequencyCap> frequencyCap;
    private final Clock clock;
    private final MeterRegistry metrics;
    private final TransactionTemplate transactions;
    private final TransactionTemplate readTransactions;
    private final Map<AdNoBidReason, Counter> noBidCounters;
    private final Map<String, Counter> bidOutcomeCounters;
    private final Map<String, Timer> bidTimers;
    private final Map<String, Counter> frequencyCapCounters;
    private final Map<String, Counter> eventCounters;
    private final Counter conversionValueCounter;
    private final Counter adjustmentRetractCounter;
    private final Counter adjustmentFailedCounter;
    private final Counter expiredCounter;

    public AdServingServiceImpl(AdCampaignRepository campaigns, AdBudgetRepository budgets,
            AdBidRepository bids, AdEventRepository events, AdLedgerRepository ledger,
            AdConversionAdjustmentRepository adjustments, AdDailyCloseService dailyClose, AdProperties properties,
            OrderService orders, Optional<AdFrequencyCap> frequencyCap, Clock clock, MeterRegistry metrics,
            PlatformTransactionManager transactionManager) {
        this.campaigns = campaigns;
        this.budgets = budgets;
        this.bids = bids;
        this.events = events;
        this.ledger = ledger;
        this.adjustments = adjustments;
        this.dailyClose = dailyClose;
        this.properties = properties;
        this.orders = orders;
        this.frequencyCap = frequencyCap;
        this.clock = clock;
        this.metrics = metrics;
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        TransactionTemplate readOnly = new TransactionTemplate(transactionManager);
        readOnly.setReadOnly(true);
        this.readTransactions = readOnly;
        this.noBidCounters = new EnumMap<>(AdNoBidReason.class);
        for (AdNoBidReason reason : AdNoBidReason.values()) {
            noBidCounters.put(reason, Counter.builder("atlas.ad.no_bid").tag("reason", reason.name())
                    .register(metrics));
        }
        this.bidOutcomeCounters = new HashMap<>();
        this.bidTimers = new HashMap<>();
        for (String outcome : List.of("bid", "no_bid")) {
            bidOutcomeCounters.put(outcome, Counter.builder("atlas.ad.bid.outcome").tag("result", outcome)
                    .register(metrics));
            bidTimers.put(outcome, Timer.builder("atlas.ad.bid").tag("result", outcome)
                    .publishPercentileHistogram().register(metrics));
        }
        this.frequencyCapCounters = new HashMap<>();
        for (String result : FREQUENCY_RESULTS) {
            frequencyCapCounters.put(result, Counter.builder("atlas.ad.frequency_cap").tag("result", result)
                    .register(metrics));
        }
        this.eventCounters = new HashMap<>();
        for (AdEventType type : AdEventType.values()) {
            for (String result : EVENT_RESULTS) {
                eventCounters.put(type.name() + "|" + result,
                        Counter.builder("atlas.ad.event").tag("type", type.name()).tag("result", result)
                                .register(metrics));
            }
        }
        this.conversionValueCounter = Counter.builder("atlas.ad.conversion.value_micros").register(metrics);
        this.adjustmentRetractCounter = Counter.builder("atlas.ad.conversion.adjustment")
                .tag("type", "RETRACT").register(metrics);
        this.adjustmentFailedCounter = Counter.builder("atlas.ad.conversion.adjustment.failed").register(metrics);
        this.expiredCounter = Counter.builder("atlas.ad.expired").register(metrics);
    }

    @Override
    public AdResponse.OpenRtbBid bid(AdRequest.OpenRtbBid request) {
        long started = System.nanoTime();
        String outcome = "no_bid";
        try {
            if (invalidRequest(request)) {
                noBid(AdNoBidReason.INVALID_REQUEST);
                return null;
            }
            if (request.cur() != null && !request.cur().isEmpty()
                    && request.cur().stream().noneMatch("KRW"::equalsIgnoreCase)) {
                noBid(AdNoBidReason.INVALID_REQUEST);
                return null;
            }
            int tmax = request.tmax() == null ? 100 : request.tmax();
            if (tmax <= 0) {
                noBid(AdNoBidReason.INVALID_REQUEST);
                return null;
            }
            long deadlineMs = Math.min(tmax, properties.internalDeadlineMillis());
            String siteId = request.site() == null || request.site().id() == null ? "" : request.site().id();
            String userId = request.user() == null ? null : request.user().id();
            List<AdResponse.OpenRtbBid.SeatBid> seats = new ArrayList<>();
            for (AdRequest.OpenRtbBid.Imp imp : request.imp()) {
                if (elapsedMs(started) >= deadlineMs) {
                    noBid(AdNoBidReason.DEADLINE);
                    break;
                }
                AdResponse.OpenRtbBid.SeatBid seat = bidImp(request.id(), imp, siteId, userId, started, deadlineMs);
                if (seat != null) {
                    seats.add(seat);
                }
            }
            if (seats.isEmpty()) {
                return null;
            }
            outcome = "bid";
            return new AdResponse.OpenRtbBid(request.id(), seats, "KRW",
                    seats.getFirst().bid().getFirst().id());
        } finally {
            recordBid(started, outcome);
        }
    }

    private static boolean invalidRequest(AdRequest.OpenRtbBid request) {
        return request == null || request.id() == null || request.id().isBlank() || request.imp() == null
                || request.imp().isEmpty();
    }

    private AdResponse.OpenRtbBid.SeatBid bidImp(String requestId, AdRequest.OpenRtbBid.Imp imp,
            String siteId, String userId, long started, long deadlineMs) {
        if (imp == null || imp.id() == null || imp.id().isBlank() || imp.banner() == null
                || imp.banner().w() == null || imp.banner().h() == null || imp.banner().w() <= 0
                || imp.banner().h() <= 0) {
            noBid(AdNoBidReason.INVALID_REQUEST);
            return null;
        }
        int width = imp.banner().w();
        int height = imp.banner().h();
        Instant now = Instant.now(clock);
        LocalDate budgetDate = LocalDate.ofInstant(now, ZoneOffset.UTC);
        BidSelection selection = biddableCandidates(now, siteId, width, height, imp.bidfloor());
        if (selection.candidates().isEmpty()) {
            noBid(elapsedMs(started) >= deadlineMs ? AdNoBidReason.DEADLINE : selection.lastReason());
            return null;
        }
        AdNoBidReason lastReason = selection.lastReason();
        for (Candidate candidate : selection.candidates()) {
            if (elapsedMs(started) >= deadlineMs) {
                noBid(AdNoBidReason.DEADLINE);
                return null;
            }
            AdCampaign campaign = candidate.campaign();
            AdCreative creative = candidate.creative();
            UUID campaignId = UUID.fromString(campaign.campaignId());
            UUID bidId = UUID.randomUUID();
            String attributionToken = "ad_" + UUID.randomUUID();
            String frequencyKey = null;
            boolean frequencyReserved = false;
            if (campaign.frequencyCapLimit() > 0) {
                if (userId == null || userId.isBlank()) {
                    frequencyCapMetric("missing_identity");
                } else if (frequencyCap.isEmpty()) {
                    lastReason = AdNoBidReason.FREQUENCY_CAP_UNAVAILABLE;
                    frequencyCapMetric("unavailable");
                    continue;
                } else {
                    frequencyKey = frequencyKey(campaignId, userId);
                    if (!frequencyCap.get().tryReserve(frequencyKey, bidId.toString(),
                            Duration.ofSeconds(campaign.frequencyCapWindowSeconds()),
                            campaign.frequencyCapLimit())) {
                        lastReason = AdNoBidReason.FREQUENCY_CAPPED;
                        frequencyCapMetric("capped");
                        continue;
                    }
                    frequencyReserved = true;
                    frequencyCapMetric("reserved");
                }
            }
            if (elapsedMs(started) >= deadlineMs) {
                if (frequencyReserved) releaseFrequency(frequencyKey, bidId);
                noBid(AdNoBidReason.DEADLINE);
                return null;
            }
            ReserveResult result;
            try {
                result = reserveBid(bidId, requestId, imp.id(), campaign, creative, budgetDate,
                        candidate.impressionCost(), now, frequencyKey, attributionToken);
            } catch (RuntimeException exception) {
                if (frequencyReserved) releaseFrequency(frequencyKey, bidId);
                throw exception;
            }
            if (result == ReserveResult.DUPLICATE) {
                if (frequencyReserved) releaseFrequency(frequencyKey, bidId);
                noBid(AdNoBidReason.DUPLICATE_REQUEST);
                return null;
            }
            if (result == ReserveResult.BUDGET_EXHAUSTED) {
                if (frequencyReserved) releaseFrequency(frequencyKey, bidId);
                lastReason = AdNoBidReason.BUDGET_EXHAUSTED;
                continue;
            }
            BigDecimal price = BigDecimal.valueOf(campaign.bidCpmMicros(), 6).setScale(6, RoundingMode.UNNECESSARY);
            AdResponse.OpenRtbBid.Bid bid = new AdResponse.OpenRtbBid.Bid(bidId.toString(), imp.id(), price,
                    creative.creativeId(), creative.creativeId(), campaignId.toString(),
                    advertisementMarkup(creative, campaignId, bidId, attributionToken), width, height);
            return new AdResponse.OpenRtbBid.SeatBid(List.of(bid), campaignId.toString());
        }
        noBid(elapsedMs(started) >= deadlineMs ? AdNoBidReason.DEADLINE : lastReason);
        return null;
    }

    private BidSelection biddableCandidates(Instant now, String siteId, int width, int height,
            BigDecimal bidfloor) {
        return readTransactions.execute(status -> {
            List<AdCampaign> candidates = campaigns.findBiddableCampaigns(now, siteId, width, height);
            if (candidates.isEmpty()) {
                return new BidSelection(List.of(), AdNoBidReason.NO_ACTIVE_CAMPAIGN);
            }
            List<Candidate> matching = new ArrayList<>();
            AdNoBidReason lastReason = AdNoBidReason.NO_ACTIVE_CAMPAIGN;
            for (AdCampaign campaign : candidates) {
                if (bidfloor != null && BigDecimal.valueOf(campaign.bidCpmMicros(), 6)
                        .compareTo(bidfloor) < 0) {
                    lastReason = AdNoBidReason.FLOOR_ABOVE_BID;
                    continue;
                }
                UUID campaignId = UUID.fromString(campaign.campaignId());
                AdCreative creative = matchingCreative(campaignId, width, height);
                if (creative == null) {
                    lastReason = AdNoBidReason.SIZE_MISMATCH;
                    continue;
                }
                long impressionCost = Money.impressionCostMicros(campaign.bidCpmMicros());
                if (impressionCost <= 0) {
                    lastReason = AdNoBidReason.INVALID_REQUEST;
                    continue;
                }
                matching.add(new Candidate(campaign, creative, impressionCost));
            }
            return new BidSelection(List.copyOf(matching), lastReason);
        });
    }

    private ReserveResult reserveBid(UUID bidId, String requestId, String impId, AdCampaign campaign,
            AdCreative creative, LocalDate budgetDate, long impressionCost, Instant now,
            String frequencyKey, String attributionToken) {
        UUID campaignId = UUID.fromString(campaign.campaignId());
        ReserveResult result = transactions.execute(status -> {
            int shardCount = properties.budgetShards();
            int startShard = Math.floorMod((requestId + ":" + impId).hashCode(), shardCount);
            int chosenShard = reserveAcrossShards(campaignId, budgetDate, startShard, shardCount, impressionCost,
                    campaign.pacing(), now);
            if (chosenShard < 0 && !budgets.hasDayBuckets(campaignId, budgetDate)) {
                // 날짜가 바뀐 첫 입찰이나 활성화 뒤 버킷이 없을 때만 만든다. 매 입찰 INSERT ON CONFLICT는
                // 예산 샤드 분산 효과를 덮는 추가 쓰기 경합이 된다.
                budgets.ensureBuckets(campaignId, budgetDate, shardCount, campaign.dailyBudgetWon());
                chosenShard = reserveAcrossShards(campaignId, budgetDate, startShard, shardCount, impressionCost,
                        campaign.pacing(), now);
            }
            if (chosenShard < 0) {
                return ReserveResult.BUDGET_EXHAUSTED;
            }
            Instant expiresAt = now.plusMillis(properties.reservationTtlMillis());
            if (!bids.insertReservation(bidId, requestId, impId, campaignId,
                    UUID.fromString(creative.creativeId()), budgetDate, chosenShard,
                    impressionCost, expiresAt, now, frequencyKey, attributionToken)) {
                status.setRollbackOnly();
                return ReserveResult.DUPLICATE;
            }
            return ReserveResult.RESERVED;
        });
        return result == null ? ReserveResult.BUDGET_EXHAUSTED : result;
    }

    private AdCreative matchingCreative(UUID campaignId, int width, int height) {
        return campaigns.findActiveCreatives(campaignId).stream()
                .filter(creative -> creative.width() == width && creative.height() == height)
                .findFirst().orElse(null);
    }

    private int reserveAcrossShards(UUID campaignId, LocalDate budgetDate, int startShard, int shardCount,
            long impressionCost, AdPacing pacing, Instant now) {
        for (int offset = 0; offset < shardCount; offset++) {
            int shard = (startShard + offset) % shardCount;
            if (budgets.reserve(campaignId, budgetDate, shard, impressionCost, pacing, now)) {
                return shard;
            }
        }
        return -1;
    }

    @Override
    public List<AdResponse.BidOutcome> applyAuctionResults(AdRequest.AuctionResults request) {
        if (request == null || request.results() == null || request.results().isEmpty()) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "results are required");
        }
        List<FrequencyRelease> releases = new ArrayList<>();
        List<AdResponse.BidOutcome> outcomes = transactions.execute(status ->
                applyAuctionResults(request, releases));
        releaseFrequencies(releases);
        return outcomes;
    }

    private List<AdResponse.BidOutcome> applyAuctionResults(AdRequest.AuctionResults request,
            List<FrequencyRelease> releases) {
        List<AdResponse.BidOutcome> outcomes = new ArrayList<>();
        for (AdRequest.AuctionResults.Result item : request.results()) {
            UUID bidId = parseUuid(item.bidId());
            AdBidReservation reservation = bids.findReservationForUpdate(bidId)
                    .orElseThrow(() -> new AdException(AdException.Code.INVALID_REQUEST, "Bid not found: " + bidId));
            String outcome = item.outcome() == null ? "" : item.outcome().toUpperCase();
            AdReservationStatus current = reservation.status();
            if ("WON".equals(outcome)) {
                if (current == AdReservationStatus.RESERVED) {
                    bids.transitionReservation(bidId, AdReservationStatus.RESERVED, AdReservationStatus.WON);
                    current = AdReservationStatus.WON;
                } else if (current != AdReservationStatus.WON && current != AdReservationStatus.CHARGED) {
                    throw new AdException(AdException.Code.INVALID_REQUEST,
                            "Cannot mark " + current + " bid as WON");
                }
            } else if ("LOST".equals(outcome)) {
                if (current == AdReservationStatus.RESERVED) {
                    bids.transitionReservation(bidId, AdReservationStatus.RESERVED, AdReservationStatus.RELEASED);
                    budgets.release(UUID.fromString(reservation.campaignId()),
                            LocalDate.parse(reservation.budgetDate()), reservation.shardNo(),
                            reservation.amountMicros());
                    releases.add(new FrequencyRelease(reservation.frequencyKey(), bidId));
                    current = AdReservationStatus.RELEASED;
                } else if (current != AdReservationStatus.RELEASED) {
                    throw new AdException(AdException.Code.INVALID_REQUEST,
                            "Cannot mark " + current + " bid as LOST");
                }
            } else {
                throw new AdException(AdException.Code.INVALID_REQUEST, "Unknown outcome: " + item.outcome());
            }
            outcomes.add(new AdResponse.BidOutcome(bidId.toString(), reservation.campaignId(),
                    current.name(), reservation.amountMicros()));
        }
        return outcomes;
    }

    @Override
    public AdResponse.EventResult collectEvent(AdRequest.Event request) {
        List<FrequencyRelease> releases = new ArrayList<>();
        AdResponse.EventResult result = transactions.execute(status ->
                collectEventInTransaction(request, releases));
        releaseFrequencies(releases);
        if (result != null && !result.duplicate() && AdEventType.CONVERSION.name().equals(result.type())) {
            dailyClose.requestAudit(List.of(result.eventId()));
        }
        return result;
    }

    private AdResponse.EventResult collectEventInTransaction(AdRequest.Event request,
            List<FrequencyRelease> releases) {
        validateEvent(request);
        AdEventType type = parseEventType(request.type());
        UUID bidId = parseUuid(request.bidId());
        if (bids.findReservation(bidId).isEmpty()) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "Bid not found: " + bidId);
        }
        Instant receivedAt = Instant.now(clock);
        Instant occurredAt = request.occurredAt() == null ? receivedAt : request.occurredAt();
        String orderIdText = type == AdEventType.CONVERSION ? request.orderId() : null;
        long conversionValueMicros = type == AdEventType.CONVERSION
                ? resolveConversion(request, bidId, occurredAt, false).valueMicros() : 0L;
        String hash = eventHash(request.eventId(), type, bidId, occurredAt, orderIdText, conversionValueMicros);
        AdResponse.EventResult duplicate = duplicateOrConflict(request.eventId(), hash, type);
        if (duplicate != null) {
            return duplicate;
        }
        if (type != AdEventType.IMPRESSION) {
            UUID orderId = null;
            Long valueMicros = null;
            ConversionAttribution attribution = null;
            if (type == AdEventType.CONVERSION) {
                attribution = resolveConversion(request, bidId, occurredAt, true);
                orderId = attribution.orderId();
                valueMicros = attribution.valueMicros();
            }
            if (!events.insertEvent(request.eventId(), type, bidId, occurredAt, receivedAt, hash, orderId,
                    valueMicros)) {
                AdResponse.EventResult raced = duplicateOrConflict(request.eventId(), hash, type);
                if (raced != null) {
                    return raced;
                }
                throw new AdException(AdException.Code.EVENT_CONFLICT, "Event id conflict");
            }
            if (attribution != null) {
                for (MatchedItem item : attribution.items()) {
                    adjustments.insertItem(request.eventId(), item.orderItemId(), item.valueMicros());
                }
            }
            eventMetric(type, "accepted");
            if (valueMicros != null) {
                conversionValueCounter.increment(valueMicros);
            }
            return new AdResponse.EventResult(request.eventId(), type.name(), false, false, 0);
        }
        return chargeImpression(request, bidId, occurredAt, receivedAt, hash, releases);
    }

    private record ConversionAttribution(UUID orderId, long valueMicros, List<MatchedItem> items) {
    }

    private record MatchedItem(UUID orderItemId, long valueMicros) {
    }

    private record FrequencyRelease(String frequencyKey, UUID bidId) {
    }

    private record Candidate(AdCampaign campaign, AdCreative creative, long impressionCost) {
    }

    private record BidSelection(List<Candidate> candidates, AdNoBidReason lastReason) {
    }

    private enum ReserveResult {
        RESERVED, BUDGET_EXHAUSTED, DUPLICATE
    }

    /**
     * 전환을 실제 광고주 주문에 연결한다. PAID 주문 항목이 캠페인 판매자와 소재 상품에 일치하면
     * 일치 항목 금액 합계를 전환 가치로 귀속한다. finalCheck는 예약 행 잠금, 중복 전환, 클릭 존재와
     * last-click 귀속 창까지 확인한다.
     */
    private ConversionAttribution resolveConversion(AdRequest.Event request, UUID bidId, Instant occurredAt,
            boolean finalCheck) {
        if (request.orderId() == null || request.orderId().isBlank()) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "orderId is required for CONVERSION");
        }
        UUID orderId = parseUuid(request.orderId());
        AdBidReservation reservation = finalCheck
                ? bids.findReservationForUpdate(bidId)
                        .orElseThrow(() -> new AdException(AdException.Code.INVALID_REQUEST,
                                "Bid not found: " + bidId))
                : bids.findReservation(bidId)
                        .orElseThrow(() -> new AdException(AdException.Code.INVALID_REQUEST,
                                "Bid not found: " + bidId));
        if (finalCheck) {
            if (events.hasEvent(bidId, AdEventType.CONVERSION)) {
                throw new AdException(AdException.Code.EVENT_CONFLICT, "Conversion already recorded for bid");
            }
            if (reservation.status() != AdReservationStatus.CHARGED) {
                throw new AdException(AdException.Code.EVENT_CONFLICT,
                        "Conversion requires a charged impression, bid status=" + reservation.status());
            }
        }
        UUID campaignId = UUID.fromString(reservation.campaignId());
        AdCampaign campaign = campaigns.findCampaign(campaignId)
                .orElseThrow(() -> new AdException(AdException.Code.INVALID_REQUEST, "Campaign not found"));
        if (reservation.creativeId() == null) {
            throw new AdException(AdException.Code.EVENT_CONFLICT, "Bid has no creative attribution");
        }
        AdCreative creative = campaigns.findCreative(campaignId, UUID.fromString(reservation.creativeId()))
                .orElseThrow(() -> new AdException(AdException.Code.EVENT_CONFLICT, "Creative not found"));
        OrderViewResponse.Order order;
        try {
            order = orders.find(orderId);
        } catch (OrderException exception) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "Order not found: " + orderId);
        }
        if (order == null) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "Order not found: " + orderId);
        }
        if (order.state() != OrderState.PAID) {
            throw new AdException(AdException.Code.EVENT_CONFLICT,
                    "Conversion requires PAID order, state=" + order.state());
        }
        List<OrderViewResponse.PaidAttribution> paidItems = orders.findPaidAttributionsForOrder(orderId);
        List<MatchedItem> matchedItems = new ArrayList<>();
        long valueMicros = 0L;
        for (OrderViewResponse.PaidAttribution item : paidItems) {
            boolean tokenMatches = reservation.attributionToken() == null
                    ? item.attributionToken() == null
                    : reservation.attributionToken().equals(item.attributionToken());
            boolean sameItem = item.sellerId() != null
                    && item.sellerId().toString().equals(campaign.sellerId())
                    && tokenMatches
                    && ((creative.productId() != null && item.productId() != null
                    && item.productId().toString().equals(creative.productId()))
                    || (creative.landingSkuId() != null && creative.landingSkuId().equals(item.skuId())));
            if (!sameItem) continue;
            long itemValue;
            try {
                itemValue = Math.multiplyExact(item.lineTotalWon(), 1_000_000L);
                valueMicros = Math.addExact(valueMicros, itemValue);
            } catch (ArithmeticException overflow) {
                throw new AdException(AdException.Code.INVALID_REQUEST, "Conversion value overflow");
            }
            matchedItems.add(new MatchedItem(item.orderItemId(), itemValue));
        }
        if (matchedItems.isEmpty()) {
            throw new AdException(AdException.Code.EVENT_CONFLICT,
                    "Order item does not match advertised product or seller");
        }
        if (finalCheck) {
            Optional<Instant> latestClick = events.findLatestClickAt(bidId);
            if (latestClick.isEmpty()) {
                throw new AdException(AdException.Code.EVENT_CONFLICT, "Conversion requires a prior click");
            }
            if (occurredAt.isBefore(latestClick.get())
                    || occurredAt.isAfter(latestClick.get().plusMillis(properties.attributionWindowMillis()))) {
                throw new AdException(AdException.Code.EVENT_CONFLICT,
                        "Conversion is outside the last-click attribution window");
            }
        }
        return new ConversionAttribution(orderId, valueMicros, List.copyOf(matchedItems));
    }

    private AdResponse.EventResult chargeImpression(AdRequest.Event request, UUID bidId, Instant occurredAt,
            Instant receivedAt, String hash, List<FrequencyRelease> releases) {
        // 같은 bid의 노출 이벤트는 예약 행 잠금으로 직렬화한다. 중복 노출이 DB unique index에 걸리기 전에
        // 상태로 판단해 불필요한 제약 위반과 transaction abort를 피한다.
        AdBidReservation reservation = bids.findReservationForUpdate(bidId)
                .orElseThrow(() -> new AdException(AdException.Code.INVALID_REQUEST, "Bid not found: " + bidId));
        AdResponse.EventResult raced = duplicateOrConflict(request.eventId(), hash, AdEventType.IMPRESSION);
        if (raced != null) {
            return raced;
        }
        if (reservation.status() == AdReservationStatus.CHARGED
                || ledger.findLedgerByBidAndType(bidId, AdLedgerEntryType.CHARGE).isPresent()) {
            eventMetric(AdEventType.IMPRESSION, "duplicate_impression");
            return new AdResponse.EventResult(request.eventId(), AdEventType.IMPRESSION.name(), false, false, 0);
        }
        if (reservation.status() != AdReservationStatus.WON) {
            eventMetric(AdEventType.IMPRESSION, "unmatched");
            return new AdResponse.EventResult(request.eventId(), AdEventType.IMPRESSION.name(), false, false, 0);
        }
        UUID campaignId = UUID.fromString(reservation.campaignId());
        LocalDate budgetDate = LocalDate.parse(reservation.budgetDate());
        if (!reservation.expiresAt().isAfter(receivedAt)) {
            bids.transitionReservation(bidId, AdReservationStatus.WON, AdReservationStatus.EXPIRED);
            budgets.release(campaignId, budgetDate, reservation.shardNo(), reservation.amountMicros());
            releases.add(new FrequencyRelease(reservation.frequencyKey(), bidId));
            eventMetric(AdEventType.IMPRESSION, "expired");
            return new AdResponse.EventResult(request.eventId(), AdEventType.IMPRESSION.name(), false, false, 0);
        }
        if (!events.insertEvent(request.eventId(), AdEventType.IMPRESSION, bidId, occurredAt, receivedAt,
                hash, null, null)) {
            AdResponse.EventResult conflict = duplicateOrConflict(request.eventId(), hash, AdEventType.IMPRESSION);
            if (conflict != null) {
                return conflict;
            }
            throw new AdException(AdException.Code.EVENT_CONFLICT, "Event id conflict");
        }
        if (!bids.transitionReservation(bidId, AdReservationStatus.WON, AdReservationStatus.CHARGED)
                || !budgets.charge(campaignId, budgetDate, reservation.shardNo(), reservation.amountMicros())) {
            throw new IllegalStateException("Impression charge transition failed for bid " + bidId);
        }
        ledger.insertLedgerEntry(UUID.randomUUID(), bidId, request.eventId(), AdLedgerEntryType.CHARGE,
                reservation.amountMicros(), receivedAt);
        eventMetric(AdEventType.IMPRESSION, "charged");
        return new AdResponse.EventResult(request.eventId(), AdEventType.IMPRESSION.name(), false, true,
                reservation.amountMicros());
    }

    private AdResponse.EventResult duplicateOrConflict(String eventId, String hash, AdEventType type) {
        Optional<String> existing = events.findEventPayloadHash(eventId);
        if (existing.isEmpty()) {
            return null;
        }
        if (!existing.get().equals(hash)) {
            throw new AdException(AdException.Code.EVENT_CONFLICT,
                    "Event id already used with a different payload");
        }
        eventMetric(type, "duplicate");
        return new AdResponse.EventResult(eventId, type.name(), true, false, 0);
    }

    @Override
    public int expireDue() {
        Instant now = Instant.now(clock);
        List<FrequencyRelease> releases = new ArrayList<>();
        Integer expired = transactions.execute(status -> {
            int count = 0;
            for (AdBidReservation reservation : bids.findExpiredActive(now, properties.expiryBatchSize())) {
                Optional<AdBidReservation> claimed = bids.expireReservation(UUID.fromString(reservation.bidId()), now);
                if (claimed.isPresent()) {
                    budgets.release(UUID.fromString(reservation.campaignId()),
                            LocalDate.parse(reservation.budgetDate()), reservation.shardNo(),
                            reservation.amountMicros());
                    releases.add(new FrequencyRelease(reservation.frequencyKey(),
                            UUID.fromString(reservation.bidId())));
                    count++;
                }
            }
            return count;
        });
        int count = expired == null ? 0 : expired;
        if (count > 0) {
            expiredCounter.increment(count);
        }
        releaseFrequencies(releases);
        return count;
    }

    @Override
    public int reconcileConversions() {
        return reconcileConversions(new Progress("conversion"));
    }

    private int reconcileConversions(Progress progress) {
        // 기존 일괄 트랜잭션을 유지한다. 롤백된 전환을 후발 입력으로 통지하지 않는다.
        Integer count = transactions.execute(status -> convert(progress));
        dailyClose.requestAudit(progress.events);
        return count == null ? 0 : count;
    }

    private int convert(Progress progress) {
        Instant now = Instant.now(clock);
        int converted = 0;
        Instant afterClickAt = null;
        UUID afterBidId = null;
        int batchSize = properties.conversionBatchSize();
        while (true) {
            List<AdConversionCandidate> candidates = bids.findConversionCandidates(now, afterClickAt,
                    afterBidId, batchSize);
            if (candidates.isEmpty()) break;
            List<String> tokens = candidates.stream().map(AdConversionCandidate::attributionToken)
                    .filter(token -> token != null && !token.isBlank()).distinct().toList();
            Map<String, List<OrderViewResponse.PaidAttribution>> byToken = new HashMap<>();
            if (!tokens.isEmpty()) {
                for (OrderViewResponse.PaidAttribution attribution : orders.findPaidAttributions(tokens)) {
                    if (attribution.attributionToken() != null) {
                        byToken.computeIfAbsent(attribution.attributionToken(), ignored -> new ArrayList<>())
                                .add(attribution);
                    }
                }
            }
            for (AdConversionCandidate candidate : candidates) {
                progress.attempted++;
                afterClickAt = candidate.clickAt();
                afterBidId = UUID.fromString(candidate.bidId());
                if (candidate.clickAt().isAfter(now)) continue;
                List<OrderViewResponse.PaidAttribution> attributions = byToken.get(candidate.attributionToken());
                List<OrderViewResponse.PaidAttribution> matched = attributions == null ? List.of()
                        : attributions.stream()
                        .filter(attribution -> attribution.sellerId() != null
                                && candidate.sellerId().equals(attribution.sellerId().toString()))
                        .filter(attribution -> (candidate.productId() != null && attribution.productId() != null
                                && candidate.productId().equals(attribution.productId().toString()))
                                || (candidate.landingSkuId() != null
                                && candidate.landingSkuId().equals(attribution.skuId())))
                        .filter(attribution -> attribution.paidAt() != null
                                && !attribution.paidAt().isBefore(candidate.clickAt())
                                && !attribution.paidAt().isAfter(candidate.clickAt()
                                .plusMillis(properties.attributionWindowMillis())))
                        .toList();
                if (matched.isEmpty()) {
                    if (now.isAfter(candidate.clickAt().plusMillis(properties.attributionWindowMillis()))) {
                        bids.closeConversionCandidate(UUID.fromString(candidate.bidId()), now);
                    }
                    continue;
                }
                long valueMicros = 0L;
                try {
                    for (OrderViewResponse.PaidAttribution item : matched) {
                        valueMicros = Math.addExact(valueMicros,
                                Math.multiplyExact(item.lineTotalWon(), 1_000_000L));
                    }
                } catch (ArithmeticException overflow) {
                    progress.block(candidate.campaignId(), candidate.clickAt(),
                            candidate.clickAt().plusMillis(properties.attributionWindowMillis()), Reason.OVERFLOW, true);
                    continue;
                }
                UUID bidId = UUID.fromString(candidate.bidId());
                AdBidReservation reservation = bids.findReservationForUpdate(bidId).orElse(null);
                if (reservation == null || reservation.status() != AdReservationStatus.CHARGED
                        || !Objects.equals(reservation.attributionToken(), candidate.attributionToken())) {
                    progress.block(candidate.campaignId(), candidate.clickAt(),
                            candidate.clickAt().plusMillis(properties.attributionWindowMillis()),
                            Reason.SOURCE_MISSING, false);
                    continue;
                }
                if (events.hasEvent(bidId, AdEventType.CONVERSION)) continue;
                OrderViewResponse.PaidAttribution first = matched.getFirst();
                String eventId = "order-paid:" + bidId;
                String hash = eventHash(eventId, AdEventType.CONVERSION, bidId, first.paidAt(),
                        first.orderId().toString(), valueMicros);
                if (!events.insertEvent(eventId, AdEventType.CONVERSION, bidId, first.paidAt(), now, hash,
                        first.orderId(), valueMicros)) {
                    progress.block(candidate.campaignId(), candidate.clickAt(),
                            candidate.clickAt().plusMillis(properties.attributionWindowMillis()),
                            Reason.CONVERSION_MISSING, false);
                    continue;
                }
                for (OrderViewResponse.PaidAttribution item : matched) {
                    adjustments.insertItem(eventId, item.orderItemId(),
                            Math.multiplyExact(item.lineTotalWon(), 1_000_000L));
                }
                eventMetric(AdEventType.CONVERSION, "reconciled");
                conversionValueCounter.increment(valueMicros);
                progress.events.add(eventId);
                converted++;
            }
            if (candidates.size() < batchSize) break;
        }
        return converted;
    }

    @Override
    public int reconcileConversionAdjustments() {
        return reconcileConversionAdjustments(new Progress("adjustment"));
    }

    private int reconcileConversionAdjustments(Progress progress) {
        Instant afterConvertedAt = null;
        UUID afterBidId = null;
        int adjusted = 0;
        int batchSize = properties.conversionBatchSize();
        while (true) {
            List<AdConvertedCandidate> candidates = bids.findConvertedCandidates(afterConvertedAt, afterBidId,
                    batchSize);
            if (candidates.isEmpty()) break;
            for (AdConvertedCandidate candidate : candidates) {
                progress.attempted++;
                afterConvertedAt = candidate.convertedAt();
                afterBidId = UUID.fromString(candidate.bidId());
                try {
                    AdjustmentResult result = transactions.execute(status -> reconcileAdjustmentsFor(candidate));
                    if (result.reason() != Reason.MATCHED) {
                        progress.block(candidate.campaignId(), candidate.convertedAt(), candidate.convertedAt(),
                                result.reason(), false);
                    }
                    adjusted += result.inserted();
                    if (result.inserted() > 0) progress.events.add(candidate.conversionEventId());
                } catch (RuntimeException exception) {
                    adjustmentFailedCounter.increment();
                    progress.block(candidate.campaignId(), candidate.convertedAt(), candidate.convertedAt(),
                            exception instanceof ArithmeticException ? Reason.OVERFLOW : Reason.ADJUSTMENT_FAILED, true);
                    LOGGER.warn("광고 전환 보정 실패 day={} failureType={}",
                            LocalDate.ofInstant(candidate.convertedAt(), ZoneOffset.UTC),
                            exception.getClass().getSimpleName());
                }
            }
            dailyClose.requestAudit(progress.events);
            progress.events.clear();
            if (candidates.size() < batchSize) break;
        }
        return adjusted;
    }

    @Override
    public AdResponse.CloseReport reconcileForClose() {
        List<AdResponse.CloseStage> stages = new ArrayList<>();
        Progress conversion = new Progress("conversion");
        try {
            reconcileConversions(conversion);
            conversion.record(stages);
        } catch (RuntimeException failure) {
            conversion.fail(stages, Reason.CONVERSION_FAILED, failure);
        }
        Progress adjustment = new Progress("adjustment");
        try {
            reconcileConversionAdjustments(adjustment);
            adjustment.record(stages);
        } catch (RuntimeException failure) {
            adjustment.fail(stages, Reason.ADJUSTMENT_FAILED, failure);
        }
        return new AdResponse.CloseReport(stages);
    }

    @Override
    public int captureConversionDailySnapshot(LocalDate day) {
        return dailyClose.captureConversionDailySnapshot(day);
    }

    /** 성공은 합계로, 보류한 후보만 영향 범위와 함께 남긴다. */
    private static final class Progress {
        private final String stage;
        private final List<AdResponse.CloseStage> problems = new ArrayList<>();
        private final List<String> events = new ArrayList<>();
        private int attempted;

        private Progress(String stage) {
            this.stage = stage;
        }

        private void block(String campaignId, Instant start, Instant end, Reason reason, boolean failure) {
            problems.add(new AdResponse.CloseStage(stage, UUID.fromString(campaignId),
                    LocalDate.ofInstant(start, ZoneOffset.UTC), LocalDate.ofInstant(end, ZoneOffset.UTC),
                    1, 0, failure ? 1 : 0, failure ? 0 : 1, reason));
        }

        private void record(List<AdResponse.CloseStage> stages) {
            int succeeded = attempted - problems.size();
            stages.add(new AdResponse.CloseStage(stage, null, null, null, succeeded, succeeded, 0, 0, Reason.MATCHED));
            stages.addAll(problems);
        }

        private void fail(List<AdResponse.CloseStage> stages, Reason reason, RuntimeException failure) {
            stages.add(new AdResponse.CloseStage(stage, null, null, null, attempted, 0, 1, 0, reason));
            LOGGER.warn("광고 대조 전체 보류 stage={} attempted={} failureType={}", stage, attempted,
                    failure.getClass().getSimpleName());
        }
    }

    private record AdjustmentResult(int inserted, Reason reason) {
    }

    private AdjustmentResult reconcileAdjustmentsFor(AdConvertedCandidate candidate) {
        UUID bidId = UUID.fromString(candidate.bidId());
        AdBidReservation reservation = bids.findReservationForUpdate(bidId).orElse(null);
        if (reservation == null || reservation.status() != AdReservationStatus.CHARGED) {
            return new AdjustmentResult(0, Reason.SOURCE_MISSING);
        }
        List<AdConversionItem> items = adjustments.findItems(candidate.conversionEventId());
        if (items.isEmpty()) {
            items = backfillConversionItems(candidate);
            if (items.isEmpty()) return new AdjustmentResult(0, Reason.BACKFILL_MISSING);
        }
        long total = 0;
        for (AdConversionItem item : items) total = Math.addExact(total, item.valueMicros());
        if (total != candidate.valueMicros()) return new AdjustmentResult(0, Reason.ITEM_MISMATCH);
        Set<UUID> matchedItemIds = items.stream().map(AdConversionItem::orderItemId)
                .collect(Collectors.toSet());
        long remaining = Math.addExact(candidate.valueMicros(),
                adjustments.adjustedMicros(candidate.conversionEventId()));
        if (remaining < 0) return new AdjustmentResult(0, Reason.TOTAL_MISMATCH);
        if (remaining == 0) return new AdjustmentResult(0, Reason.MATCHED);
        List<OrderViewResponse.AttributionRefund> refunds =
                orders.findAttributionRefunds(UUID.fromString(candidate.orderId()));
        int inserted = 0;
        for (OrderViewResponse.AttributionRefund refund : refunds) {
            if (!matchedItemIds.contains(refund.orderItemId()) || remaining <= 0) continue;
            long refundMicros = Math.multiplyExact(refund.amountWon(), 1_000_000L);
            long delta = -Math.min(refundMicros, remaining);
            if (delta == 0) continue;
            String key = "ad-refund:" + candidate.bidId() + ":" + refund.refundId() + ":"
                    + refund.orderItemId();
            if (adjustments.insertAdjustment(candidate.conversionEventId(), bidId, "RETRACT", "REFUND", delta, key,
                    "ORDER_REFUND", refund.refundId() + ":" + refund.orderItemId(), refund.occurredAt())) {
                inserted++;
                remaining += delta;
                adjustmentRetractCounter.increment();
            }
        }
        List<OrderViewResponse.AttributionLoss> losses =
                orders.findAttributionLosses(UUID.fromString(candidate.orderId()));
        for (OrderViewResponse.AttributionLoss loss : losses) {
            if (!matchedItemIds.contains(loss.orderItemId()) || remaining <= 0) continue;
            long lossMicros = Math.multiplyExact(loss.amountWon(), 1_000_000L);
            long delta = -Math.min(lossMicros, remaining);
            if (delta == 0) continue;
            String key = "ad-provider-loss:" + candidate.bidId() + ":" + loss.adjustmentId() + ":"
                    + loss.orderItemId();
            // V62 reason 집합에는 REVERSAL이 없으므로 분쟁·역전 모두 DISPUTE 사유로 기록하고 source_type으로 구분한다.
            String sourceType = "PAYMENT_" + loss.kind();
            if (adjustments.insertAdjustment(candidate.conversionEventId(), bidId, "RETRACT", "DISPUTE", delta, key,
                    sourceType, loss.adjustmentId() + ":" + loss.orderItemId(), loss.occurredAt())) {
                inserted++;
                remaining += delta;
                adjustmentRetractCounter.increment();
            }
        }
        return new AdjustmentResult(inserted, Reason.MATCHED);
    }

    /** 이 기능 이전 전환 이벤트는 항목 스냅숏이 없으므로 같은 귀속 규칙으로 한 번 채운다. */
    private List<AdConversionItem> backfillConversionItems(AdConvertedCandidate candidate) {
        List<OrderViewResponse.PaidAttribution> paid = orders.findPaidAttributionsForOrder(
                UUID.fromString(candidate.orderId()));
        List<AdConversionItem> derived = new ArrayList<>();
        for (OrderViewResponse.PaidAttribution item : paid) {
            boolean tokenMatches = candidate.attributionToken() == null
                    ? item.attributionToken() == null
                    : candidate.attributionToken().equals(item.attributionToken());
            boolean sameItem = item.sellerId() != null && item.sellerId().toString().equals(candidate.sellerId())
                    && tokenMatches
                    && ((candidate.productId() != null && item.productId() != null
                    && candidate.productId().equals(item.productId().toString()))
                    || (candidate.landingSkuId() != null && candidate.landingSkuId().equals(item.skuId())));
            if (!sameItem) continue;
            long value;
            try {
                value = Math.multiplyExact(item.lineTotalWon(), 1_000_000L);
            } catch (ArithmeticException overflow) {
                throw new AdException(AdException.Code.INVALID_REQUEST, "Conversion value overflow");
            }
            adjustments.insertItem(candidate.conversionEventId(), item.orderItemId(), value);
            derived.add(new AdConversionItem(item.orderItemId(), value));
        }
        return derived;
    }

    private static void validateEvent(AdRequest.Event request) {
        if (request == null || request.eventId() == null || request.eventId().isBlank()
                || request.bidId() == null || request.bidId().isBlank()) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "eventId and bidId are required");
        }
    }

    private static AdEventType parseEventType(String value) {
        try {
            return AdEventType.valueOf(value == null ? "" : value.toUpperCase());
        } catch (IllegalArgumentException exception) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "Unknown event type: " + value);
        }
    }

    private static UUID parseUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (RuntimeException exception) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "Invalid id: " + value);
        }
    }

    private void releaseFrequency(String frequencyKey, UUID bidId) {
        if (frequencyKey == null || frequencyKey.isBlank() || frequencyCap.isEmpty()) return;
        frequencyCap.get().release(frequencyKey, bidId.toString());
    }

    private void releaseFrequencies(List<FrequencyRelease> releases) {
        for (FrequencyRelease release : releases) {
            releaseFrequency(release.frequencyKey(), release.bidId());
        }
    }

    private void frequencyCapMetric(String result) {
        frequencyCapCounters.get(result).increment();
    }

    private void noBid(AdNoBidReason reason) {
        noBidCounters.get(reason).increment();
    }

    private void recordBid(long startedNanos, String outcome) {
        bidOutcomeCounters.get(outcome).increment();
        bidTimers.get(outcome).record(Duration.ofNanos(System.nanoTime() - startedNanos));
    }

    private void eventMetric(AdEventType type, String result) {
        eventCounters.get(type.name() + "|" + result).increment();
    }

    private static long elapsedMs(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000;
    }

    private static String eventHash(String eventId, AdEventType type, UUID bidId, Instant occurredAt,
            String orderId, long valueMicros) {
        String payload = eventId + "|" + type.name() + "|" + bidId + "|" + occurredAt + "|"
                + (orderId == null ? "" : orderId);
        if (type == AdEventType.CONVERSION) payload += "|" + valueMicros;
        return sha256(payload);
    }

    private static String frequencyKey(UUID campaignId, String userId) {
        return "atlas:ad:freq:" + campaignId + ":" + sha256(campaignId + "|" + userId.trim());
    }

    private static String sha256(String value) {
        MessageDigest digest = SHA_256.get();
        digest.reset();
        return HEX.formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static String advertisementMarkup(AdCreative creative, UUID campaignId, UUID bidId,
            String attributionToken) {
        return "<div data-ad-campaign=\"" + escape(campaignId.toString()) + "\" data-ad-bid=\""
                + escape(bidId.toString()) + "\" data-ad-creative=\"" + escape(creative.creativeId()) + "\">"
                + "<a href=\"" + landingPath(creative)
                + "?ad_bid=" + escape(bidId.toString())
                + "&ad_click=" + escape(attributionToken) + "\">"
                + "<img src=\"" + escape(creative.imageUrl()) + "\" width=\"" + creative.width()
                + "\" height=\"" + creative.height() + "\" alt=\"" + escape(creative.headline()) + "\">"
                + "<span>" + escape(creative.headline()) + "</span></a></div>";
    }

    private static String landingPath(AdCreative creative) {
        if (creative.productId() != null) {
            return "/api/products/" + escape(creative.productId());
        }
        return "/api/products?query=" + escape(creative.landingSkuId());
    }

    private static String escape(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }
}
