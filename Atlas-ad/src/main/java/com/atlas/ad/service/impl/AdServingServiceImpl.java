package com.atlas.ad.service.impl;

import com.atlas.ad.config.AdProperties;
import com.atlas.ad.dto.request.AdRequest;
import com.atlas.ad.dto.response.AdResponse;
import com.atlas.ad.exception.AdException;
import com.atlas.ad.model.AdAttributionCheck;
import com.atlas.ad.model.AdCloseState.Reason;
import com.atlas.ad.model.AdEventType;
import com.atlas.ad.model.AdLedgerEntryType;
import com.atlas.ad.model.AdNoBidReason;
import com.atlas.ad.model.AdPacing;
import com.atlas.ad.model.AdReservationStatus;
import com.atlas.ad.model.Money;
import com.atlas.ad.persistence.projection.AdCloseRows.Adjustment;
import com.atlas.ad.persistence.projection.AdProjections.AdBidReservation;
import com.atlas.ad.persistence.projection.AdProjections.AdCampaign;
import com.atlas.ad.persistence.projection.AdProjections.AdConversionCandidate;
import com.atlas.ad.persistence.projection.AdProjections.AdConversionItem;
import com.atlas.ad.persistence.projection.AdProjections.AdConvertedCandidate;
import com.atlas.ad.persistence.projection.AdProjections.AdCreative;
import com.atlas.ad.persistence.projection.AdProjections.AdStoredEvent;
import com.atlas.ad.repository.AdBidRepository;
import com.atlas.ad.repository.AdBudgetRepository;
import com.atlas.ad.repository.AdCampaignRepository;
import com.atlas.ad.repository.AdConversionAdjustmentRepository;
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
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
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
        if (result != null && AdEventType.CONVERSION.name().equals(result.type()) && !result.duplicate()) {
            dailyClose.requestAudit(List.of(result.eventId()));
        }
        return result;
    }

    private AdResponse.EventResult collectEventInTransaction(AdRequest.Event request,
            List<FrequencyRelease> releases) {
        validateEvent(request);
        AdEventType type = parseEventType(request.type());
        UUID bidId = parseUuid(request.bidId());
        Instant receivedAt = clock.instant();
        Instant occurredAt = request.occurredAt() == null ? receivedAt : request.occurredAt();
        if (type == AdEventType.CONVERSION) {
            return collectConversion(request, bidId, occurredAt, receivedAt);
        }
        if (bids.findReservation(bidId).isEmpty()) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "Bid not found");
        }
        String hash = eventHash(request.eventId(), type, bidId, occurredAt, null, 0L);
        AdResponse.EventResult duplicate = duplicateOrConflict(request.eventId(), hash, type);
        if (duplicate != null) return duplicate;
        if (type == AdEventType.IMPRESSION) {
            return chargeImpression(request, bidId, occurredAt, receivedAt, hash, releases);
        }
        // 최신 클릭이 예약 잠금 아래에서 결정과 동시에 바뀌지 않도록 쓴다. 구버전과 섞어 쓰지 않는다.
        AdBidReservation locked = lockAttribution(bidId, "click");
        if (locked.conversionClosedAt() != null) attributionMetric("click", "late", true);
        if (!events.insertEvent(request.eventId(), type, bidId, occurredAt, receivedAt, hash, null, null)) {
            AdResponse.EventResult raced = duplicateOrConflict(request.eventId(), hash, type);
            if (raced != null) return raced;
            throw new AdException(AdException.Code.EVENT_CONFLICT, "Event id conflict");
        }
        eventMetric(type, "accepted");
        return new AdResponse.EventResult(request.eventId(), type.name(), false, false, 0);
    }

    private AdResponse.EventResult collectConversion(AdRequest.Event request, UUID bidId, Instant occurredAt,
            Instant receivedAt) {
        if (request.orderId() == null || request.orderId().isBlank()) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "orderId is required for CONVERSION");
        }
        UUID requestedOrder = parseUuid(request.orderId());
        AdResponse.EventResult duplicate = replayConversion(request, bidId, requestedOrder);
        if (duplicate != null) return duplicate;
        if (!requestedOrder.toString().equalsIgnoreCase(request.orderId())) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "Invalid order id");
        }
        AdBidReservation reservation = lockAttribution(bidId, "explicit");
        duplicate = replayConversion(request, bidId, requestedOrder);
        if (duplicate != null) return duplicate;
        if (properties.attributionPaused()) {
            attributionMetric("explicit", "paused", false);
            throw new AdException(AdException.Code.ATTRIBUTION_PAUSED, "Conversion attribution paused");
        }
        if (reservation.conversionClosedAt() != null) {
            attributionMetric("explicit", "late", false);
            throw new AdException(AdException.Code.EVENT_CONFLICT, "Attribution already closed");
        }
        if (reservation.status() != AdReservationStatus.CHARGED || events.hasEvent(bidId, AdEventType.CONVERSION)) {
            throw new AdException(AdException.Code.EVENT_CONFLICT, "Conversion unavailable for bid");
        }
        requirePaidOrder(requestedOrder);
        Instant decisionAt = clock.instant();
        boolean single = properties.singleOrder() && reservation.attributionToken() != null;
        Instant clickAt = (single ? events.findLatestClickAt(bidId, decisionAt) : events.findLatestClickAt(bidId))
                .orElseThrow(() -> new AdException(AdException.Code.EVENT_CONFLICT, "Prior click required"));
        Instant end = clickAt.plusMillis(properties.attributionWindowMillis());
        if (occurredAt.isBefore(clickAt) || occurredAt.isAfter(end)) {
            throw new AdException(AdException.Code.EVENT_CONFLICT, "Outside attribution window");
        }
        ConversionTarget target = conversionTarget(reservation);
        List<OrderViewResponse.PaidAttribution> paid = single
                ? orders.findPaidAttributions(List.of(target.token()))
                : orders.findPaidAttributionsForOrder(requestedOrder);
        ConversionAttribution selected;
        try {
            selected = selectAttribution(target, paid, single ? clickAt : null, end, decisionAt).orElse(null);
        } catch (ArithmeticException overflow) {
            attributionMetric("explicit", "overflow", false);
            throw new AdException(single ? AdException.Code.EVENT_CONFLICT : AdException.Code.INVALID_REQUEST,
                    "Conversion value overflow");
        } catch (IllegalArgumentException invalid) {
            attributionMetric("explicit", "drift", false);
            throw new AdException(AdException.Code.EVENT_CONFLICT, "Invalid attribution value");
        }
        if (selected == null || !selected.orderId().equals(requestedOrder)) {
            attributionMetric("explicit", "unmatched", false);
            throw new AdException(AdException.Code.EVENT_CONFLICT, "Order does not match attribution");
        }
        String hash = conversionHash(request, bidId, selected.valueMicros());
        if (!storeConversion(request.eventId(), bidId, single ? selected.paidAt() : occurredAt,
                receivedAt, hash, selected, "explicit")) {
            AdResponse.EventResult raced = replayConversion(request, bidId, requestedOrder);
            if (raced != null) return raced;
            throw new AdException(AdException.Code.EVENT_CONFLICT, "Event id conflict");
        }
        return new AdResponse.EventResult(request.eventId(), AdEventType.CONVERSION.name(), false, false, 0);
    }

    private AdResponse.EventResult replayConversion(AdRequest.Event request, UUID bidId, UUID requestedOrder) {
        AdStoredEvent stored = events.findStoredEvent(request.eventId()).orElse(null);
        if (stored == null) return null;
        if (stored.type() == AdEventType.CONVERSION && bidId.equals(stored.bidId())
                && requestedOrder.equals(stored.orderId()) && stored.valueMicros() != null) {
            boolean matches = stored.payloadHash().equals(conversionHash(request, bidId, stored.valueMicros()));
            // V1 생략 시각은 저장 정밀도가 원래 해시와 같을 때만 인정한다.
            if (!matches && request.occurredAt() == null) {
                matches = stored.payloadHash().equals(eventHash(request.eventId(), AdEventType.CONVERSION,
                        bidId, stored.receivedAt(), request.orderId(), stored.valueMicros()));
            }
            if (matches) {
                eventMetric(AdEventType.CONVERSION, "duplicate");
                attributionMetric("explicit", "duplicate", true);
                return new AdResponse.EventResult(request.eventId(), AdEventType.CONVERSION.name(), true, false, 0);
            }
        }
        throw new AdException(AdException.Code.EVENT_CONFLICT, "Event id already used with a different payload");
    }

    private static String conversionHash(AdRequest.Event request, UUID bidId, long valueMicros) {
        if (request.occurredAt() == null) {
            return sha256("v2|" + request.eventId() + "|CONVERSION|" + bidId + "|omitted|"
                    + request.orderId() + "|" + valueMicros);
        }
        return eventHash(request.eventId(), AdEventType.CONVERSION, bidId,
                request.occurredAt(), request.orderId(), valueMicros);
    }

    private boolean storeConversion(String eventId, UUID bidId, Instant occurredAt, Instant receivedAt,
            String hash, ConversionAttribution selected, String path) {
        if (!events.insertEvent(eventId, AdEventType.CONVERSION, bidId, occurredAt, receivedAt, hash,
                selected.orderId(), selected.valueMicros())) return false;
        for (MatchedItem item : selected.items()) {
            if (!adjustments.insertItem(eventId, item.orderItemId(), item.valueMicros())) {
                throw new IllegalStateException("Conversion item was not recorded");
            }
        }
        if ("explicit".equals(path)) {
            eventMetric(AdEventType.CONVERSION, "accepted");
            conversionValueCounter.increment(selected.valueMicros());
        }
        attributionMetric(path, "accepted", true);
        return true;
    }

    record ConversionAttribution(UUID orderId, Instant paidAt, long valueMicros, List<MatchedItem> items) {
    }

    record MatchedItem(UUID orderItemId, long valueMicros) {
    }

    record ConversionTarget(String token, String sellerId, String productId, String landingSkuId) {
        boolean matches(OrderViewResponse.PaidAttribution item) {
            return Objects.equals(token, item.attributionToken())
                    && item.sellerId() != null && item.sellerId().toString().equals(sellerId)
                    && ((productId != null && item.productId() != null && productId.equals(item.productId().toString()))
                    || (landingSkuId != null && landingSkuId.equals(item.skuId())));
        }
    }

    /** clickAt이 null이면 명시한 한 주문 안의 항목만 조회한 호환 경로다. */
    static Optional<ConversionAttribution> selectAttribution(ConversionTarget target,
            List<OrderViewResponse.PaidAttribution> paid, Instant clickAt, Instant end, Instant decisionAt) {
        List<OrderViewResponse.PaidAttribution> eligible = paid.stream()
                .filter(target::matches)
                .filter(item -> item.paidAt() != null && (clickAt == null
                        || (!item.paidAt().isBefore(clickAt) && !item.paidAt().isAfter(end)
                        && !item.paidAt().isAfter(decisionAt))))
                .toList();
        if (eligible.isEmpty()) return Optional.empty();
        OrderViewResponse.PaidAttribution first = eligible.stream()
                .min(Comparator.comparing(OrderViewResponse.PaidAttribution::paidAt)
                        .thenComparing(item -> item.orderId().toString())).orElseThrow();
        List<MatchedItem> items = new ArrayList<>();
        Set<UUID> seen = new HashSet<>();
        long total = 0;
        for (OrderViewResponse.PaidAttribution item : eligible) {
            if (item.orderItemId() == null || !seen.add(item.orderItemId())) {
                throw new IllegalArgumentException("Missing or duplicated order item");
            }
            if (!first.orderId().equals(item.orderId())) continue;
            if (!first.paidAt().equals(item.paidAt()) || item.lineTotalWon() <= 0) {
                throw new IllegalArgumentException("Inconsistent order snapshot");
            }
            long value = Math.multiplyExact(item.lineTotalWon(), 1_000_000L);
            total = Math.addExact(total, value);
            items.add(new MatchedItem(item.orderItemId(), value));
        }
        items.sort(Comparator.comparing(item -> item.orderItemId().toString()));
        return Optional.of(new ConversionAttribution(first.orderId(), first.paidAt(), total, List.copyOf(items)));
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

    private ConversionTarget conversionTarget(AdBidReservation reservation) {
        if (reservation.creativeId() == null) {
            throw new AdException(AdException.Code.EVENT_CONFLICT, "Bid has no creative attribution");
        }
        UUID campaignId = UUID.fromString(reservation.campaignId());
        AdCampaign campaign = campaigns.findCampaign(campaignId)
                .orElseThrow(() -> new AdException(AdException.Code.INVALID_REQUEST, "Campaign not found"));
        AdCreative creative = campaigns.findCreative(campaignId, UUID.fromString(reservation.creativeId()))
                .orElseThrow(() -> new AdException(AdException.Code.EVENT_CONFLICT, "Creative not found"));
        return new ConversionTarget(reservation.attributionToken(), campaign.sellerId(),
                creative.productId(), creative.landingSkuId());
    }

    private void requirePaidOrder(UUID orderId) {
        OrderViewResponse.Order order;
        try {
            order = orders.find(orderId);
        } catch (OrderException exception) {
            if (exception.code() != OrderException.Code.NOT_FOUND) throw exception;
            throw new AdException(AdException.Code.INVALID_REQUEST, "Order not found");
        }
        if (order == null) throw new AdException(AdException.Code.INVALID_REQUEST, "Order not found");
        if (order.state() != OrderState.PAID) {
            throw new AdException(AdException.Code.EVENT_CONFLICT, "Paid order required");
        }
    }

    private AdBidReservation lockAttribution(UUID bidId, String path) {
        long start = System.nanoTime();
        Optional<AdBidReservation> found;
        try {
            found = bids.findReservationForUpdate(bidId);
        } catch (RuntimeException failure) {
            observeLock(path, start, System.nanoTime(), false);
            attributionMetric(path, "lock_failed", false);
            throw failure;
        }
        AdBidReservation locked = found.orElseThrow(() ->
                new AdException(AdException.Code.INVALID_REQUEST, "Bid not found"));
        observeLock(path, start, System.nanoTime(), true);
        return locked;
    }

    private void observeLock(String path, long start, long finished, boolean acquired) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                long end = System.nanoTime();
                String outcome = status == STATUS_COMMITTED ? "committed" : "aborted";
                metrics.timer("atlas.ad.attribution.lock", "path", path, "phase", "wait", "outcome", outcome)
                        .record(Duration.ofNanos(finished - start));
                if (acquired) {
                    metrics.timer("atlas.ad.attribution.lock", "path", path, "phase", "held", "outcome", outcome)
                            .record(Duration.ofNanos(end - finished));
                }
                LOGGER.debug("ad_attribution_lock path={} outcome={} acquired={} waitNanos={} heldNanos={}",
                        path, outcome, acquired, finished - start, acquired ? end - finished : 0);
            }
        });
    }

    private void attributionMetric(String path, String decision, boolean requiresCommit) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                String outcome = requiresCommit && status != STATUS_COMMITTED ? "aborted" : decision;
                recordAttributionDecision(path, outcome);
            }
        });
    }

    private void recordAttributionDecision(String path, String outcome) {
        metrics.counter("atlas.ad.attribution.decision", "path", path, "outcome", outcome).increment();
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
        if (properties.attributionPaused()) {
            recordAttributionDecision("automatic", "paused");
            progress.blockStage(Reason.ATTRIBUTION_PAUSED);
            return 0;
        }
        Instant now = clock.instant();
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
            List<String> committedEvents = new ArrayList<>();
            for (AdConversionCandidate candidate : candidates) {
                progress.attempted++;
                afterClickAt = candidate.clickAt();
                afterBidId = UUID.fromString(candidate.bidId());
                ConversionResult result;
                try {
                    result = transactions.execute(status ->
                            reconcileConversionCandidate(candidate, now, byToken.get(candidate.attributionToken())));
                } catch (RuntimeException failure) {
                    recordAttributionDecision("automatic", "failed");
                    Instant end = candidate.clickAt().plusMillis(properties.attributionWindowMillis());
                    Instant failedAt = clock.instant();
                    Instant through = properties.singleOrder() && failedAt.isAfter(end) ? failedAt : end;
                    progress.block(candidate.campaignId(), candidate.clickAt(), through,
                            failure instanceof ArithmeticException ? Reason.OVERFLOW : Reason.CONVERSION_FAILED, true);
                    LOGGER.warn("광고 자동 전환 대조 실패 day={} failureType={}",
                            LocalDate.ofInstant(candidate.clickAt(), ZoneOffset.UTC),
                            failure.getClass().getSimpleName());
                    continue;
                }
                if (result.reason() != Reason.MATCHED) {
                    progress.block(candidate.campaignId(), result.from(), result.through(), result.reason(), false);
                }
                if (result.eventId() != null) {
                    if (result.valueMicros() > 0) conversionValueCounter.increment(result.valueMicros());
                    eventMetric(AdEventType.CONVERSION, "reconciled");
                    committedEvents.add(result.eventId());
                    converted++;
                }
            }
            dailyClose.requestAudit(committedEvents);
            if (candidates.size() < batchSize) break;
        }
        return converted;
    }

    private ConversionResult reconcileConversionCandidate(AdConversionCandidate candidate, Instant now,
            List<OrderViewResponse.PaidAttribution> hint) {
        if (candidate.clickAt().isAfter(now)) return ConversionResult.UNCHANGED;
        Instant end = candidate.clickAt().plusMillis(properties.attributionWindowMillis());
        if (properties.singleOrder()) {
            // 첫 조회는 존재 힌트다. 만료 직전에는 빈 후보도 락을 잡아 다시 읽는다.
            return hint != null || now.isAfter(end) ? reconcileSingleOrder(candidate) : ConversionResult.UNCHANGED;
        }
        List<OrderViewResponse.PaidAttribution> matched = hint == null ? List.of()
                : hint.stream()
                .filter(attribution -> attribution.sellerId() != null
                        && candidate.sellerId().equals(attribution.sellerId().toString()))
                .filter(attribution -> (candidate.productId() != null && attribution.productId() != null
                        && candidate.productId().equals(attribution.productId().toString()))
                        || (candidate.landingSkuId() != null
                        && candidate.landingSkuId().equals(attribution.skuId())))
                .filter(attribution -> attribution.paidAt() != null
                        && !attribution.paidAt().isBefore(candidate.clickAt())
                        && !attribution.paidAt().isAfter(end))
                .toList();
        UUID bidId = UUID.fromString(candidate.bidId());
        if (matched.isEmpty()) {
            if (now.isAfter(end)) bids.closeConversionCandidate(bidId, now);
            return ConversionResult.UNCHANGED;
        }
        long valueMicros = 0L;
        try {
            for (OrderViewResponse.PaidAttribution item : matched) {
                valueMicros = Math.addExact(valueMicros, Math.multiplyExact(item.lineTotalWon(), 1_000_000L));
            }
        } catch (ArithmeticException overflow) {
            attributionMetric("automatic", "overflow", false);
            return ConversionResult.block(candidate.clickAt(), end, Reason.OVERFLOW);
        }
        AdBidReservation reservation = lockAttribution(bidId, "automatic");
        if (reservation.status() != AdReservationStatus.CHARGED
                || !Objects.equals(candidate.attributionToken(), reservation.attributionToken())) {
            return ConversionResult.block(candidate.clickAt(), end, Reason.SOURCE_MISSING);
        }
        if (reservation.conversionClosedAt() != null || events.hasEvent(bidId, AdEventType.CONVERSION)) {
            return ConversionResult.UNCHANGED;
        }
        OrderViewResponse.PaidAttribution first = matched.getFirst();
        String eventId = "order-paid:" + bidId;
        String hash = eventHash(eventId, AdEventType.CONVERSION, bidId, first.paidAt(),
                first.orderId().toString(), valueMicros);
        if (!events.insertEvent(eventId, AdEventType.CONVERSION, bidId, first.paidAt(), now, hash,
                first.orderId(), valueMicros)) {
            return ConversionResult.block(first.paidAt(), first.paidAt(), Reason.CONVERSION_MISSING);
        }
        for (OrderViewResponse.PaidAttribution item : matched) {
            adjustments.insertItem(eventId, item.orderItemId(),
                    Math.multiplyExact(item.lineTotalWon(), 1_000_000L));
        }
        attributionMetric("automatic", "accepted", true);
        return ConversionResult.stored(eventId, valueMicros);
    }

    private ConversionResult reconcileSingleOrder(AdConversionCandidate candidate) {
        UUID bidId = UUID.fromString(candidate.bidId());
        AdBidReservation reservation = lockAttribution(bidId, "automatic");
        Instant scannedEnd = candidate.clickAt().plusMillis(properties.attributionWindowMillis());
        if (reservation.status() != AdReservationStatus.CHARGED
                || !candidate.attributionToken().equals(reservation.attributionToken())) {
            attributionMetric("automatic", "skipped", true);
            return ConversionResult.block(candidate.clickAt(), scannedEnd, Reason.SOURCE_MISSING);
        }
        if (reservation.conversionClosedAt() != null || events.hasEvent(bidId, AdEventType.CONVERSION)) {
            attributionMetric("automatic", "skipped", true);
            return ConversionResult.UNCHANGED;
        }
        Instant decisionAt = clock.instant();
        Instant click = events.findLatestClickAt(bidId, decisionAt).orElse(null);
        if (click == null) return ConversionResult.block(candidate.clickAt(), scannedEnd, Reason.SOURCE_MISSING);
        Instant end = click.plusMillis(properties.attributionWindowMillis());
        ConversionTarget target = conversionTarget(reservation);
        List<OrderViewResponse.PaidAttribution> current = orders.findPaidAttributions(List.of(target.token()));
        ConversionAttribution selected;
        try {
            selected = selectAttribution(target, current, click, end, decisionAt).orElse(null);
        } catch (ArithmeticException | IllegalArgumentException invalid) {
            // 잘못된 금액을 다른 주문으로 대체하거나, 미일치로 단정해 영구 종료하지 않는다.
            boolean overflow = invalid instanceof ArithmeticException;
            attributionMetric("automatic", overflow ? "overflow" : "drift", false);
            return ConversionResult.block(click, end, overflow ? Reason.OVERFLOW : Reason.ITEM_MISMATCH);
        }
        if (selected == null) {
            boolean closed = decisionAt.isAfter(end) && bids.closeConversionCandidate(bidId, decisionAt);
            attributionMetric("automatic", closed ? "expired" : "unmatched", true);
            return ConversionResult.UNCHANGED;
        }
        String eventId = "order-paid:" + bidId;
        String hash = eventHash(eventId, AdEventType.CONVERSION, bidId, selected.paidAt(),
                selected.orderId().toString(), selected.valueMicros());
        if (!storeConversion(eventId, bidId, selected.paidAt(), decisionAt, hash, selected, "automatic")) {
            attributionMetric("automatic", "id_conflict", true);
            return ConversionResult.block(selected.paidAt(), selected.paidAt(), Reason.CONVERSION_MISSING);
        }
        return ConversionResult.stored(eventId, selected.valueMicros());
    }

    private record ConversionResult(String eventId, long valueMicros, Instant from, Instant through, Reason reason) {
        static final ConversionResult UNCHANGED = new ConversionResult(null, 0, null, null, Reason.MATCHED);

        static ConversionResult stored(String eventId, long valueMicros) {
            return new ConversionResult(eventId, valueMicros, null, null, Reason.MATCHED);
        }

        static ConversionResult block(Instant from, Instant through, Reason reason) {
            return new ConversionResult(null, 0, from, through, reason);
        }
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
            List<String> committedEvents = new ArrayList<>();
            for (AdConvertedCandidate candidate : candidates) {
                progress.attempted++;
                afterConvertedAt = candidate.convertedAt();
                afterBidId = UUID.fromString(candidate.bidId());
                AdjustmentResult result;
                try {
                    result = transactions.execute(status -> reconcileAdjustmentsFor(candidate));
                } catch (RuntimeException failure) {
                    adjustmentFailedCounter.increment();
                    progress.block(candidate.campaignId(), candidate.convertedAt(), candidate.convertedAt(),
                            failure instanceof ArithmeticException ? Reason.OVERFLOW : Reason.ADJUSTMENT_FAILED, true);
                    LOGGER.warn("광고 전환 보정 실패 day={} failureType={}",
                            LocalDate.ofInstant(candidate.convertedAt(), ZoneOffset.UTC),
                            failure.getClass().getSimpleName());
                    continue;
                }
                if (result.reason() != Reason.MATCHED) {
                    progress.block(candidate.campaignId(), candidate.convertedAt(), candidate.convertedAt(),
                            result.reason(), false);
                }
                adjusted += result.inserted();
                if (result.inserted() > 0) {
                    adjustmentRetractCounter.increment(result.inserted());
                    committedEvents.add(candidate.conversionEventId());
                }
            }
            dailyClose.requestAudit(committedEvents);
            if (candidates.size() < batchSize) break;
        }
        return adjusted;
    }

    @Override
    public AdResponse.CloseReport reconcileForClose() {
        List<AdResponse.CloseStage> stages = new ArrayList<>();
        Progress conversion = new Progress("conversion");
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            conversion.blockStage(Reason.TRANSACTION_FAILED);
            conversion.record(stages);
            return new AdResponse.CloseReport(stages);
        }
        try {
            reconcileConversions(conversion);
        } catch (RuntimeException failure) {
            conversion.failStage(Reason.CONVERSION_FAILED, failure);
        }
        conversion.record(stages);

        Progress adjustment = new Progress("adjustment");
        try {
            reconcileConversionAdjustments(adjustment);
        } catch (RuntimeException failure) {
            adjustment.failStage(Reason.ADJUSTMENT_FAILED, failure);
        }
        adjustment.record(stages);
        return new AdResponse.CloseReport(stages);
    }

    @Override
    public int captureConversionDailySnapshot(LocalDate day) {
        return dailyClose.captureConversionDailySnapshot(day);
    }

    /** 성공 개수와 캠페인별 보류 범위를 분리한다. */
    private static final class Progress {
        private final String stage;
        private final List<AdResponse.CloseStage> problems = new ArrayList<>();
        private int attempted;
        private Reason stageFailure;

        private Progress(String stage) {
            this.stage = stage;
        }

        private void block(String campaignId, Instant from, Instant through, Reason reason, boolean failed) {
            problems.add(new AdResponse.CloseStage(stage, UUID.fromString(campaignId),
                    LocalDate.ofInstant(from, ZoneOffset.UTC), LocalDate.ofInstant(through, ZoneOffset.UTC),
                    1, 0, failed ? 1 : 0, failed ? 0 : 1, reason));
        }

        private void blockStage(Reason reason) {
            stageFailure = reason;
        }

        private void failStage(Reason reason, RuntimeException failure) {
            blockStage(reason);
            LOGGER.warn("광고 대조 전체 보류 stage={} attempted={} failureType={}", stage, attempted,
                    failure.getClass().getSimpleName());
        }

        private void record(List<AdResponse.CloseStage> stages) {
            int completed = attempted - problems.size();
            stages.add(new AdResponse.CloseStage(stage, null, null, null, completed, completed, 0, 0, Reason.MATCHED));
            stages.addAll(problems);
            if (stageFailure != null) {
                boolean paused = stageFailure == Reason.ATTRIBUTION_PAUSED;
                stages.add(new AdResponse.CloseStage(stage, null, null, null, 0, 0,
                        paused ? 0 : 1, paused ? 1 : 0, stageFailure));
            }
        }
    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Map<AdAttributionCheck, Long> auditConversionAttribution() {
        Map<AdAttributionCheck, Long> counts = new EnumMap<>(AdAttributionCheck.class);
        for (AdAttributionCheck check : AdAttributionCheck.values()) counts.put(check, 0L);
        counts.put(AdAttributionCheck.NO_SOURCE, bids.countUnresolvedConversions());
        Instant after = null;
        UUID bid = null;
        int limit = properties.conversionBatchSize();
        while (true) {
            List<AdConvertedCandidate> page = bids.findConvertedCandidates(after, bid, limit);
            for (AdConvertedCandidate candidate : page) {
                List<AdConversionItem> items = adjustments.findItems(candidate.conversionEventId());
                AdAttributionCheck result = inspectAttribution(candidate, items).check();
                counts.merge(result, 1L, Long::sum);
                after = candidate.convertedAt();
                bid = UUID.fromString(candidate.bidId());
            }
            if (page.size() < limit) return Map.copyOf(counts);
        }
    }

    private record AdjustmentFacts(AdAttributionCheck check, List<OrderViewResponse.AttributionRefund> refunds,
            List<OrderViewResponse.AttributionLoss> losses) {
        static AdjustmentFacts hold(AdAttributionCheck check) {
            return new AdjustmentFacts(check, List.of(), List.of());
        }
    }

    private AdjustmentFacts inspectAttribution(AdConvertedCandidate candidate, List<AdConversionItem> items) {
        if (items.isEmpty()) return AdjustmentFacts.hold(AdAttributionCheck.NO_ITEMS);
        UUID orderId = UUID.fromString(candidate.orderId());
        List<OrderViewResponse.PaidAttribution> source = orders.findPaidAttributionsForOrder(orderId);
        if (source.isEmpty()) return AdjustmentFacts.hold(AdAttributionCheck.NO_SOURCE);
        Set<UUID> sourceIds = source.stream().map(OrderViewResponse.PaidAttribution::orderItemId)
                .collect(Collectors.toSet());
        Set<UUID> storedIds = items.stream().map(AdConversionItem::orderItemId).collect(Collectors.toSet());
        if (!sourceIds.containsAll(storedIds)) {
            boolean foreignOrder = candidate.attributionToken() != null
                    && orders.findPaidAttributions(List.of(candidate.attributionToken())).stream()
                    .anyMatch(item -> !orderId.equals(item.orderId()) && storedIds.contains(item.orderItemId()));
            return AdjustmentFacts.hold(foreignOrder ? AdAttributionCheck.MIXED : AdAttributionCheck.NO_SOURCE);
        }
        ConversionTarget target = new ConversionTarget(candidate.attributionToken(), candidate.sellerId(),
                candidate.productId(), candidate.landingSkuId());
        try {
            Map<UUID, Long> expected = new HashMap<>();
            for (OrderViewResponse.PaidAttribution item : source) {
                if (target.matches(item)) {
                    expected.put(item.orderItemId(), Math.multiplyExact(item.lineTotalWon(), 1_000_000L));
                }
            }
            long total = 0;
            for (AdConversionItem item : items) {
                if (!Objects.equals(expected.remove(item.orderItemId()), item.valueMicros())) {
                    return AdjustmentFacts.hold(AdAttributionCheck.VALUE_MISMATCH);
                }
                total = Math.addExact(total, item.valueMicros());
            }
            if (!expected.isEmpty() || total != candidate.valueMicros()) {
                return AdjustmentFacts.hold(AdAttributionCheck.VALUE_MISMATCH);
            }
            List<OrderViewResponse.AttributionRefund> refunds = orders.findAttributionRefunds(orderId);
            List<OrderViewResponse.AttributionLoss> losses = orders.findAttributionLosses(orderId);
            // 조회 사이에 완료 환불이 생기면 서로 다른 기준으로 배분된 금액을 쓰지 않는다.
            if ((!losses.isEmpty() && !refunds.equals(orders.findAttributionRefunds(orderId)))
                    || allocationDrift(candidate, storedIds, refunds, losses)) {
                return AdjustmentFacts.hold(AdAttributionCheck.ALLOCATION_DRIFT);
            }
            return new AdjustmentFacts(AdAttributionCheck.CONSISTENT, refunds, losses);
        } catch (ArithmeticException | IllegalArgumentException invalid) {
            return AdjustmentFacts.hold(AdAttributionCheck.VALUE_MISMATCH);
        }
    }

    /** 이미 고정한 출처·항목·금액이 달라지면 재배분 승인 전까지 추가 보정도 보류한다. */
    private boolean allocationDrift(AdConvertedCandidate candidate, Set<UUID> items,
            List<OrderViewResponse.AttributionRefund> refunds, List<OrderViewResponse.AttributionLoss> losses) {
        Map<String, Long> expected = new HashMap<>();
        for (OrderViewResponse.AttributionRefund refund : refunds) {
            if (items.contains(refund.orderItemId())) {
                expected.put("ORDER_REFUND:" + refund.refundId() + ":" + refund.orderItemId(),
                        Math.multiplyExact(refund.amountWon(), -1_000_000L));
            }
        }
        for (OrderViewResponse.AttributionLoss loss : losses) {
            if (items.contains(loss.orderItemId())) {
                expected.put("PAYMENT_" + loss.kind() + ":" + loss.adjustmentId() + ":" + loss.orderItemId(),
                        Math.multiplyExact(loss.amountWon(), -1_000_000L));
            }
        }
        for (Adjustment posted : adjustments.findAdjustments(candidate.conversionEventId())) {
            if (!Objects.equals(expected.get(posted.sourceType() + ":" + posted.sourceId()), posted.delta())) {
                return true;
            }
        }
        return false;
    }

    private record AdjustmentResult(int inserted, Reason reason) {
    }

    private static Reason closeReason(AdAttributionCheck check) {
        return switch (check) {
            case CONSISTENT -> Reason.MATCHED;
            case NO_ITEMS -> Reason.BACKFILL_MISSING;
            case NO_SOURCE -> Reason.SOURCE_MISSING;
            case MIXED, VALUE_MISMATCH -> Reason.ITEM_MISMATCH;
            case ALLOCATION_DRIFT -> Reason.ADJUSTMENT_MISMATCH;
        };
    }

    private AdjustmentResult reconcileAdjustmentsFor(AdConvertedCandidate candidate) {
        UUID bidId = UUID.fromString(candidate.bidId());
        AdBidReservation reservation = bids.findReservationForUpdate(bidId).orElse(null);
        if (reservation == null || reservation.status() != AdReservationStatus.CHARGED) {
            return new AdjustmentResult(0, Reason.SOURCE_MISSING);
        }
        List<AdConversionItem> items = adjustments.findItems(candidate.conversionEventId());
        AdjustmentFacts facts = null;
        boolean backfill = false;
        if (properties.singleOrder() || properties.attributionPaused()) {
            facts = inspectAttribution(candidate, items);
            if (facts.check() != AdAttributionCheck.CONSISTENT) {
                attributionMetric("audit", facts.check().name().toLowerCase(Locale.ROOT), true);
                return new AdjustmentResult(0, closeReason(facts.check()));
            }
        } else if (items.isEmpty()) {
            items = deriveConversionItems(candidate);
            if (items.isEmpty()) return new AdjustmentResult(0, Reason.BACKFILL_MISSING);
            backfill = true;
        }
        long itemTotal = 0;
        for (AdConversionItem item : items) itemTotal = Math.addExact(itemTotal, item.valueMicros());
        if (itemTotal != candidate.valueMicros()) return new AdjustmentResult(0, Reason.ITEM_MISMATCH);
        Set<UUID> matchedItemIds = items.stream().map(AdConversionItem::orderItemId)
                .collect(Collectors.toSet());
        long remaining = Math.addExact(candidate.valueMicros(),
                adjustments.adjustedMicros(candidate.conversionEventId()));
        if (remaining < 0) return new AdjustmentResult(0, Reason.TOTAL_MISMATCH);
        if (backfill) {
            for (AdConversionItem item : items) {
                if (!adjustments.insertItem(candidate.conversionEventId(), item.orderItemId(), item.valueMicros())) {
                    throw new IllegalStateException("Conversion item was not backfilled");
                }
            }
        }
        if (remaining == 0) return new AdjustmentResult(0, Reason.MATCHED);
        List<OrderViewResponse.AttributionRefund> refunds = facts == null
                ? orders.findAttributionRefunds(UUID.fromString(candidate.orderId())) : facts.refunds();
        int inserted = 0;
        for (OrderViewResponse.AttributionRefund refund : refunds) {
            if (!matchedItemIds.contains(refund.orderItemId()) || remaining <= 0) continue;
            long refundMicros;
            try {
                refundMicros = Math.multiplyExact(refund.amountWon(), 1_000_000L);
            } catch (ArithmeticException overflow) {
                throw new AdException(AdException.Code.INVALID_REQUEST, "Conversion adjustment value overflow");
            }
            long delta = -Math.min(refundMicros, remaining);
            if (delta == 0) continue;
            String key = "ad-refund:" + candidate.bidId() + ":" + refund.refundId() + ":"
                    + refund.orderItemId();
            if (adjustments.insertAdjustment(candidate.conversionEventId(), bidId, "RETRACT", "REFUND", delta, key,
                    "ORDER_REFUND", refund.refundId() + ":" + refund.orderItemId(), refund.occurredAt())) {
                inserted++;
                remaining += delta;
            }
        }
        List<OrderViewResponse.AttributionLoss> losses = facts == null
                ? orders.findAttributionLosses(UUID.fromString(candidate.orderId())) : facts.losses();
        for (OrderViewResponse.AttributionLoss loss : losses) {
            if (!matchedItemIds.contains(loss.orderItemId()) || remaining <= 0) continue;
            long lossMicros;
            try {
                lossMicros = Math.multiplyExact(loss.amountWon(), 1_000_000L);
            } catch (ArithmeticException overflow) {
                throw new AdException(AdException.Code.INVALID_REQUEST, "Conversion adjustment value overflow");
            }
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
            }
        }
        return new AdjustmentResult(inserted, Reason.MATCHED);
    }

    /** 복원 가능한 과거 항목을 계산한다. 원 전환 합과 대조하기 전에는 쓰지 않는다. */
    private List<AdConversionItem> deriveConversionItems(AdConvertedCandidate candidate) {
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
