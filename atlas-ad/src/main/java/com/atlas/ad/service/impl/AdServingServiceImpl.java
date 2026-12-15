package com.atlas.ad.service.impl;

import com.atlas.ad.config.AdProperties;
import com.atlas.ad.dto.request.AdRequest;
import com.atlas.ad.dto.response.AdResponse;
import com.atlas.ad.exception.AdException;
import com.atlas.ad.model.AdEventType;
import com.atlas.ad.model.AdLedgerEntryType;
import com.atlas.ad.model.AdNoBidReason;
import com.atlas.ad.model.AdReservationStatus;
import com.atlas.ad.model.Money;
import com.atlas.ad.persistence.projection.AdCampaign;
import com.atlas.ad.persistence.projection.AdCreative;
import com.atlas.ad.persistence.projection.AdBidReservation;
import com.atlas.ad.repository.AdBidRepository;
import com.atlas.ad.repository.AdBudgetRepository;
import com.atlas.ad.repository.AdCampaignRepository;
import com.atlas.ad.repository.AdEventRepository;
import com.atlas.ad.repository.AdLedgerRepository;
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
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AdServingServiceImpl implements AdServingService {
    private final AdCampaignRepository campaigns;
    private final AdBudgetRepository budgets;
    private final AdBidRepository bids;
    private final AdEventRepository events;
    private final AdLedgerRepository ledger;
    private final AdProperties properties;
    private final OrderService orders;
    private final Clock clock;
    private final MeterRegistry metrics;

    public AdServingServiceImpl(AdCampaignRepository campaigns, AdBudgetRepository budgets,
            AdBidRepository bids, AdEventRepository events, AdLedgerRepository ledger,
            AdProperties properties, OrderService orders, Clock clock, MeterRegistry metrics) {
        this.campaigns = campaigns;
        this.budgets = budgets;
        this.bids = bids;
        this.events = events;
        this.ledger = ledger;
        this.properties = properties;
        this.orders = orders;
        this.clock = clock;
        this.metrics = metrics;
    }

    @Override
    @Transactional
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
            List<AdResponse.OpenRtbBid.SeatBid> seats = new ArrayList<>();
            for (AdRequest.OpenRtbBid.Imp imp : request.imp()) {
                if (elapsedMs(started) >= deadlineMs) {
                    noBid(AdNoBidReason.DEADLINE);
                    break;
                }
                AdResponse.OpenRtbBid.SeatBid seat = bidImp(request.id(), imp, siteId, started, deadlineMs);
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
            String siteId, long started, long deadlineMs) {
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
        List<AdCampaign> candidates = campaigns.findBiddableCampaigns(now, siteId, width, height);
        if (candidates.isEmpty()) {
            noBid(AdNoBidReason.NO_ACTIVE_CAMPAIGN);
            return null;
        }
        AdNoBidReason lastReason = AdNoBidReason.NO_ACTIVE_CAMPAIGN;
        for (AdCampaign campaign : candidates) {
            if (elapsedMs(started) >= deadlineMs) {
                noBid(AdNoBidReason.DEADLINE);
                return null;
            }
            UUID campaignId = UUID.fromString(campaign.campaignId());
            if (imp.bidfloor() != null && BigDecimal.valueOf(campaign.bidCpmMicros(), 6)
                    .compareTo(imp.bidfloor()) < 0) {
                lastReason = AdNoBidReason.FLOOR_ABOVE_BID;
                continue;
            }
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
            int shardCount = properties.budgetShards();
            int startShard = Math.floorMod((requestId + ":" + imp.id()).hashCode(), shardCount);
            int chosenShard = reserveAcrossShards(campaignId, budgetDate, startShard, shardCount, impressionCost);
            if (chosenShard < 0 && !budgets.hasDayBuckets(campaignId, budgetDate)) {
                // 날짜가 바뀐 첫 입찰이나 활성화 뒤 버킷이 없을 때만 만든다. 매 입찰 INSERT ON CONFLICT는
                // 예산 샤드 분산 효과를 덮는 추가 쓰기 경합이 된다.
                budgets.ensureBuckets(campaignId, budgetDate, shardCount, campaign.dailyBudgetWon());
                chosenShard = reserveAcrossShards(campaignId, budgetDate, startShard, shardCount, impressionCost);
            }
            if (chosenShard < 0) {
                lastReason = AdNoBidReason.BUDGET_EXHAUSTED;
                continue;
            }
            UUID bidId = UUID.randomUUID();
            Instant expiresAt = now.plusMillis(properties.reservationTtlMillis());
            try {
                if (!bids.insertReservation(bidId, requestId, imp.id(), campaignId,
                        UUID.fromString(creative.creativeId()), budgetDate, chosenShard,
                        impressionCost, expiresAt, now)) {
                    budgets.release(campaignId, budgetDate, chosenShard, impressionCost);
                    noBid(AdNoBidReason.DUPLICATE_REQUEST);
                    return null;
                }
            } catch (RuntimeException exception) {
                budgets.release(campaignId, budgetDate, chosenShard, impressionCost);
                throw exception;
            }
            BigDecimal price = BigDecimal.valueOf(campaign.bidCpmMicros(), 6).setScale(6, RoundingMode.UNNECESSARY);
            AdResponse.OpenRtbBid.Bid bid = new AdResponse.OpenRtbBid.Bid(bidId.toString(), imp.id(), price,
                    creative.creativeId(), creative.creativeId(), campaignId.toString(),
                    advertisementMarkup(creative, campaignId, bidId), width, height);
            return new AdResponse.OpenRtbBid.SeatBid(List.of(bid), campaignId.toString());
        }
        noBid(lastReason);
        return null;
    }

    private AdCreative matchingCreative(UUID campaignId, int width, int height) {
        return campaigns.findActiveCreatives(campaignId).stream()
                .filter(creative -> creative.width() == width && creative.height() == height)
                .findFirst().orElse(null);
    }

    private int reserveAcrossShards(UUID campaignId, LocalDate budgetDate, int startShard, int shardCount,
            long impressionCost) {
        for (int offset = 0; offset < shardCount; offset++) {
            int shard = (startShard + offset) % shardCount;
            if (budgets.reserve(campaignId, budgetDate, shard, impressionCost)) {
                return shard;
            }
        }
        return -1;
    }

    @Override
    @Transactional
    public List<AdResponse.BidOutcome> applyAuctionResults(AdRequest.AuctionResults request) {
        if (request == null || request.results() == null || request.results().isEmpty()) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "results are required");
        }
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
    @Transactional
    public AdResponse.EventResult collectEvent(AdRequest.Event request) {
        validateEvent(request);
        AdEventType type = parseEventType(request.type());
        UUID bidId = parseUuid(request.bidId());
        if (bids.findReservation(bidId).isEmpty()) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "Bid not found: " + bidId);
        }
        Instant receivedAt = Instant.now(clock);
        Instant occurredAt = request.occurredAt() == null ? receivedAt : request.occurredAt();
        String orderIdText = type == AdEventType.CONVERSION ? request.orderId() : null;
        String hash = eventHash(request.eventId(), type, bidId, occurredAt, orderIdText);
        AdResponse.EventResult duplicate = duplicateOrConflict(request.eventId(), hash, type);
        if (duplicate != null) {
            return duplicate;
        }
        if (type != AdEventType.IMPRESSION) {
            UUID orderId = type == AdEventType.CONVERSION
                    ? validateConversion(request, bidId, occurredAt) : null;
            if (!events.insertEvent(request.eventId(), type, bidId, occurredAt, receivedAt, hash, orderId)) {
                AdResponse.EventResult raced = duplicateOrConflict(request.eventId(), hash, type);
                if (raced != null) {
                    return raced;
                }
                throw new AdException(AdException.Code.EVENT_CONFLICT, "Event id conflict");
            }
            eventMetric(type, "accepted");
            return new AdResponse.EventResult(request.eventId(), type.name(), false, false, 0);
        }
        return chargeImpression(request, bidId, occurredAt, receivedAt, hash);
    }

    /**
     * 전환을 실제 광고주 주문에 연결한다. 예약 행 잠금으로 같은 bid의 전환을 직렬화하고, PAID 주문의
     * 항목이 캠페인 판매자와 소재 상품에 일치하며 최근 클릭(귀속 창)이 있을 때만 수용한다.
     */
    private UUID validateConversion(AdRequest.Event request, UUID bidId, Instant occurredAt) {
        if (request.orderId() == null || request.orderId().isBlank()) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "orderId is required for CONVERSION");
        }
        UUID orderId = parseUuid(request.orderId());
        AdBidReservation reservation = bids.findReservationForUpdate(bidId)
                .orElseThrow(() -> new AdException(AdException.Code.INVALID_REQUEST, "Bid not found: " + bidId));
        if (events.hasEvent(bidId, AdEventType.CONVERSION)) {
            throw new AdException(AdException.Code.EVENT_CONFLICT, "Conversion already recorded for bid");
        }
        if (reservation.status() != AdReservationStatus.CHARGED) {
            throw new AdException(AdException.Code.EVENT_CONFLICT,
                    "Conversion requires a charged impression, bid status=" + reservation.status());
        }
        if (reservation.creativeId() == null) {
            throw new AdException(AdException.Code.EVENT_CONFLICT, "Bid has no creative attribution");
        }
        UUID campaignId = UUID.fromString(reservation.campaignId());
        AdCampaign campaign = campaigns.findCampaign(campaignId)
                .orElseThrow(() -> new AdException(AdException.Code.INVALID_REQUEST, "Campaign not found"));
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
        boolean matches = order.items().stream().anyMatch(item ->
                item.sellerId() != null && item.sellerId().toString().equals(campaign.sellerId())
                        && ((creative.productId() != null && item.productId() != null
                        && item.productId().toString().equals(creative.productId()))
                        || (creative.landingSkuId() != null && creative.landingSkuId().equals(item.skuId()))));
        if (!matches) {
            throw new AdException(AdException.Code.EVENT_CONFLICT,
                    "Order item does not match advertised product or seller");
        }
        Optional<Instant> latestClick = events.findLatestClickAt(bidId);
        if (latestClick.isEmpty()) {
            throw new AdException(AdException.Code.EVENT_CONFLICT, "Conversion requires a prior click");
        }
        if (occurredAt.isBefore(latestClick.get())
                || occurredAt.isAfter(latestClick.get().plusMillis(properties.attributionWindowMillis()))) {
            throw new AdException(AdException.Code.EVENT_CONFLICT,
                    "Conversion is outside the last-click attribution window");
        }
        return orderId;
    }

    private AdResponse.EventResult chargeImpression(AdRequest.Event request, UUID bidId, Instant occurredAt,
            Instant receivedAt, String hash) {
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
            eventMetric(AdEventType.IMPRESSION, "expired");
            return new AdResponse.EventResult(request.eventId(), AdEventType.IMPRESSION.name(), false, false, 0);
        }
        if (!events.insertEvent(request.eventId(), AdEventType.IMPRESSION, bidId, occurredAt, receivedAt,
                hash, null)) {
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
    @Transactional
    public int expireDue() {
        Instant now = Instant.now(clock);
        int expired = 0;
        for (AdBidReservation reservation : bids.findExpiredActive(now, properties.expiryBatchSize())) {
            Optional<AdBidReservation> claimed = bids.expireReservation(UUID.fromString(reservation.bidId()), now);
            if (claimed.isPresent()) {
                budgets.release(UUID.fromString(reservation.campaignId()),
                        LocalDate.parse(reservation.budgetDate()), reservation.shardNo(),
                        reservation.amountMicros());
                expired++;
            }
        }
        if (expired > 0) {
            Counter.builder("atlas.ad.expired").register(metrics).increment(expired);
        }
        return expired;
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

    private void noBid(AdNoBidReason reason) {
        Counter.builder("atlas.ad.no_bid").tag("reason", reason.name()).register(metrics).increment();
    }

    private void recordBid(long startedNanos, String outcome) {
        Counter.builder("atlas.ad.bid.outcome").tag("result", outcome).register(metrics).increment();
        Timer.builder("atlas.ad.bid").tag("result", outcome).publishPercentileHistogram().register(metrics)
                .record(Duration.ofNanos(System.nanoTime() - startedNanos));
    }

    private void eventMetric(AdEventType type, String result) {
        Counter.builder("atlas.ad.event").tag("type", type.name()).tag("result", result)
                .register(metrics).increment();
    }

    private static long elapsedMs(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000;
    }

    private static String eventHash(String eventId, AdEventType type, UUID bidId, Instant occurredAt,
            String orderId) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String payload = eventId + "|" + type.name() + "|" + bidId + "|" + occurredAt + "|"
                    + (orderId == null ? "" : orderId);
            return HexFormat.of().formatHex(digest.digest(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private static String advertisementMarkup(AdCreative creative, UUID campaignId, UUID bidId) {
        return "<div data-ad-campaign=\"" + escape(campaignId.toString()) + "\" data-ad-bid=\""
                + escape(bidId.toString()) + "\" data-ad-creative=\"" + escape(creative.creativeId()) + "\">"
                + "<a href=\"" + landingPath(creative)
                + "?ad_bid=" + escape(bidId.toString()) + "\">"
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
