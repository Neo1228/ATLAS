package com.atlas.order.service.impl;

import com.atlas.order.dto.request.LocationReservationItemRequest;
import com.atlas.order.dto.request.LocationReservationRequest;
import com.atlas.order.dto.request.StockClaimRequest;
import com.atlas.order.dto.response.ReservationWorkflowResponse;
import com.atlas.order.dto.response.ReservationWorkflowResponse.LocationReservation.LocationResult;
import com.atlas.order.exception.LocationClientException;
import com.atlas.order.exception.OrderException;
import com.atlas.order.model.LocationReservationState;
import com.atlas.order.model.LocationReservationWorkflowState;
import com.atlas.order.model.RemoteReservationStatus;
import com.atlas.order.persistence.projection.ReservationWorkflowLease;
import com.atlas.order.persistence.projection.ReservationWorkflowLocationPlan;
import com.atlas.order.persistence.projection.ReservationWorkflowLocationSnapshot;
import com.atlas.order.persistence.projection.ReservationWorkflowSnapshot;
import com.atlas.order.persistence.projection.ReservationWorkflowStatus;
import com.atlas.order.repository.LocationReservationRepository;
import com.atlas.order.service.LocationClient;
import com.atlas.order.service.LocationReservationService.ClaimOutcome;
import com.atlas.order.service.LocationReservationService;
import com.atlas.order.service.ReservationStatusReader;
import com.atlas.order.service.StockAdmissionControl;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.function.DoubleSupplier;
import java.util.Comparator;
import java.util.regex.Pattern;
import com.atlas.order.dto.request.LocationReservationRequest.LocationAllocation;
import java.util.TreeMap;
import com.atlas.order.dto.request.LocationReservationRequest.Item;
import com.atlas.order.persistence.projection.ReservationWorkflowItemRecord;

public class LocationReservationServiceImpl implements LocationReservationService {
    /**
     * 이 서비스가 workflow 의 {@code last_error_code} 에 직접 기록하는 코드. 원격이 돌려주는 코드
     * ({@link LocationClientException#RESERVATION_EXPIRED} 등)와 이름이 겹치지만 의미가 다르다: 원격 만료는
     * 원격이 알려 준 사실이고 여기 코드는 이 서비스가 deadline 으로 판단한 결과다.
     */
    private static final Duration ADMISSION_GRACE = Duration.ofSeconds(10);

    private final LocationReservationRepository repository;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final Duration leaseDuration;
    private final ReservationTransitions transitions;
    private final MetricsSnapshot needsReviewSnapshot = new MetricsSnapshot(Duration.ofSeconds(5));
    private final MetricsSnapshot needsReviewClaimedSnapshot = new MetricsSnapshot(Duration.ofSeconds(5));
    private final MetricsSnapshot oldestDueSnapshot = new MetricsSnapshot(Duration.ofSeconds(5));

    public LocationReservationServiceImpl(LocationReservationRepository repository,
            LocationClient inventory,
            Clock clock,
            PlatformTransactionManager transactionManager,
            Duration leaseDuration,
            Duration baseRetryDelay,
            Duration maxRetryDelay,
            Duration minimumReservationRemaining,
            int maxAttempts,
            Optional<StockAdmissionControl> stockAdmission) {
        this(repository, inventory, clock, transactionManager, leaseDuration, baseRetryDelay, maxRetryDelay,
                minimumReservationRemaining, maxAttempts, stockAdmission, false);
    }

    public LocationReservationServiceImpl(LocationReservationRepository repository,
            LocationClient inventory,
            Clock clock,
            PlatformTransactionManager transactionManager,
            Duration leaseDuration,
            Duration baseRetryDelay,
            Duration maxRetryDelay,
            Duration minimumReservationRemaining,
            int maxAttempts,
            Optional<StockAdmissionControl> stockAdmission,
            boolean asyncSubmit) {
        this.stockAdmission = stockAdmission;
        this.asyncSubmit = asyncSubmit;
        this.repository = repository;
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.clock = clock;
        this.leaseDuration = leaseDuration;
        this.transitions = new ReservationTransitions(repository, inventory, clock, transactionManager,
                leaseDuration, baseRetryDelay, maxRetryDelay, minimumReservationRemaining, maxAttempts, stockAdmission);
        if (leaseDuration.isNegative() || leaseDuration.isZero()
                || baseRetryDelay.isNegative() || baseRetryDelay.isZero()
                || maxRetryDelay.compareTo(baseRetryDelay) < 0
                || minimumReservationRemaining.isNegative() || minimumReservationRemaining.isZero()
                || maxAttempts < 1) {
            throw new IllegalArgumentException("Invalid inventory reservation recovery policy");
        }
    }

    @Autowired(required = false)
    void setStatusReader(ReservationStatusReader statusReader) {
        this.statusReader = statusReader;
    }

    @Override
    public ReservationWorkflowResponse.LocationReservation stage(String idempotencyKey,
            LocationReservationRequest request) {
        return stage(idempotencyKey, request, null);
    }

    @Override
    public ReservationWorkflowResponse.LocationReservation stage(String idempotencyKey,
            LocationReservationRequest request, String callbackUrl) {
        validateCallbackUrl(callbackUrl);
        // webhook은 terminal 전환을 알리는 경로다. 재고가 소진된 뒤의 요청까지 workflow 행과
        // outbox를 만들면 flash sale에서 gate가 거절할 요청이 DB를 덮는다. callback이 있는
        // 경로만 원격 호출 전에 gate로 먼저 거른다. gate가 없으면 기존 stage 동작 그대로다.
        if (callbackUrl != null && !hasExistingWorkflow(idempotencyKey)) {
            rejectIfAdmissionExhausted(idempotencyKey, request);
        }
        UUID candidateId = UUID.randomUUID();
        ReservationWorkflowSnapshot workflow = persistIntent(candidateId, idempotencyKey, request, callbackUrl);
        boolean created = workflow.workflowId().equals(candidateId);
        if (created && workflow.state() == LocationReservationWorkflowState.PENDING) {
            Instant now = clock.instant();
            repository.postponeAdmission(workflow.workflowId(), now.plus(ADMISSION_GRACE), now);
        }
        return response(workflow, !created);
    }

    @Override
    public ReservationWorkflowResponse.LocationReservation submit(String idempotencyKey,
            LocationReservationRequest request) {
        if (!hasExistingWorkflow(idempotencyKey)) rejectIfAdmissionExhausted(idempotencyKey, request);
        UUID candidateId = UUID.randomUUID();
        SubmissionAttempt attempt = transactions.execute(status -> {
            ReservationWorkflowSnapshot workflow = persistIntent(candidateId, idempotencyKey, request);
            boolean replayed = !workflow.workflowId().equals(candidateId);
            if (ReservationTransitions.Rules.terminal(workflow.state())) return new SubmissionAttempt(workflow, null, replayed);
            Instant now = clock.instant();
            Instant leaseUntil = now.plus(leaseDuration);
            UUID leaseToken = repository.claimWorkflow(workflow.workflowId(), now, leaseUntil);
            ReservationWorkflowLease lease = leaseToken == null ? null
                    : new ReservationWorkflowLease(workflow.workflowId(), leaseToken, leaseUntil);
            return new SubmissionAttempt(workflow, lease, replayed);
        });
        ReservationWorkflowSnapshot workflow = attempt.workflow();
        if (ReservationTransitions.Rules.terminal(workflow.state())) return response(workflow, true);
        ReservationWorkflowLease lease = attempt.lease();
        if (lease == null) return response(repository.findByWorkflowId(workflow.workflowId()), true);
        if (asyncSubmit) {
            Instant now = clock.instant();
            repository.finishWorkflow(workflow.workflowId(), lease.leaseToken(),
                    LocationReservationWorkflowState.PENDING, null, now, now);
            return response(repository.findByWorkflowId(workflow.workflowId()), attempt.replayed());
        }
        transitions.process(lease);
        return response(repository.findByWorkflowId(workflow.workflowId()), attempt.replayed());
    }

    private ReservationWorkflowSnapshot persistIntent(UUID candidateId, String idempotencyKey,
            LocationReservationRequest request) {
        return persistIntent(candidateId, idempotencyKey, request, null);
    }

    private ReservationWorkflowSnapshot persistIntent(UUID candidateId, String idempotencyKey,
            LocationReservationRequest request, String callbackUrl) {
        RequestNormalizer.validateIdempotencyKey(idempotencyKey);
        if (request == null || request.orderId() == null) throw invalid("Order id is required");
        List<ReservationWorkflowLocationPlan> plans = RequestNormalizer.normalize(request.allocations());
        if (plans.isEmpty()) throw invalid("At least one fulfillment location is required");

        ReservationWorkflowSnapshot workflow = repository.save(
                candidateId, request.orderId(), idempotencyKey, callbackUrl, plans, clock.instant());
        if (workflow == null) throw new IllegalStateException("Inventory reservation workflow disappeared");
        if (!workflow.orderId().equals(request.orderId()) || !ReservationTransitions.Rules.samePlans(workflow, plans)) {
            throw conflict("Idempotency key was used for different inventory reservation facts");
        }
        return workflow;
    }

    /** 선택 구성요소다. 없으면 모든 요청이 기존 경로를 그대로 탄다. */
    private final Optional<StockAdmissionControl> stockAdmission;
    private final boolean asyncSubmit;
    private ReservationStatusReader statusReader;

    /** idempotency replay는 gate 판정보다 먼저 기존 workflow를 찾는다. 재시도가 409로 뒤집히면 안 된다. */
    private boolean hasExistingWorkflow(String idempotencyKey) {
        return idempotencyKey != null && repository.findByIdempotencyKey(idempotencyKey) != null;
    }

    private void rejectIfAdmissionExhausted(String idempotencyKey, LocationReservationRequest request) {
        if (stockAdmission.isEmpty() || idempotencyKey == null || request == null || request.allocations() == null) {
            return;
        }
        List<StockClaimRequest> claims = request.allocations().stream()
                .flatMap(allocation -> allocation.items().stream().map(item -> new StockClaimRequest(
                        allocation.fulfillmentLocationId(), item.sellerId(), item.skuId(), item.quantity())))
                .toList();
        if (!claims.isEmpty() && !stockAdmission.get().admit(idempotencyKey, claims)) {
            // 확실히 소진된 SKU다. workflow 행도 원격 호출도 만들지 않고 즉시 재고 부족으로 답한다.
            throw OrderException.conflictWithoutStackTrace(
                    "Inventory appears exhausted at the admission gate; the reservation was not attempted");
        }
    }

    @Override
    public ReservationWorkflowResponse.LocationReservation find(UUID workflowId) {
        ReservationWorkflowSnapshot workflow = repository.findByWorkflowId(workflowId);
        if (workflow == null) throw new OrderException(OrderException.Code.NOT_FOUND,
                "Inventory reservation workflow not found");
        return response(workflow, true);
    }

    @Override
    public void admit(UUID workflowId) {
        ReservationWorkflowSnapshot workflow = repository.findByWorkflowId(workflowId);
        if (workflow == null || ReservationTransitions.Rules.terminal(workflow.state())) return;
        boolean admitted = true;
        if (stockAdmission.isPresent()) {
            List<StockClaimRequest> claims = workflow.locations().stream()
                    .flatMap(location -> location.items().stream().map(item -> new StockClaimRequest(
                            location.fulfillmentLocationId(), item.sellerId(), item.skuId(), item.quantity())))
                    .toList();
            admitted = claims.isEmpty() || stockAdmission.get().admit(workflow.idempotencyKey(), claims);
        }
        Instant now = clock.instant();
        if (admitted) {
            repository.releaseAdmissionHold(workflowId, now);
        } else {
            repository.failUnadmitted(workflowId, now);
        }
    }

    @Override
    public List<ReservationWorkflowResponse.ReservationStatus> statuses(List<UUID> workflowIds) {
        if (workflowIds == null || workflowIds.isEmpty()) throw invalid("At least one workflow id is required");
        if (workflowIds.size() > 100) throw invalid("At most 100 workflow ids are allowed");
        List<ReservationWorkflowStatus> statuses = statusReader == null
                ? repository.findStatuses(workflowIds)
                : statusReader.findAll(workflowIds).stream().map(LocationReservationServiceImpl::mapStatus).toList();
        return statuses.stream()
                .map(workflow -> new ReservationWorkflowResponse.ReservationStatus(workflow.workflowId(),
                        workflow.status(), workflow.updatedAt(), workflow.lastErrorCode()))
                .toList();
    }

    @Override
    public ReservationWorkflowResponse.ReservationStatus status(UUID workflowId) {
        ReservationWorkflowStatus workflow = statusReader == null
                ? repository.findStatus(workflowId)
                : mapStatus(statusReader.find(workflowId));
        if (workflow == null) throw new OrderException(OrderException.Code.NOT_FOUND,
                "Inventory reservation workflow not found");
        return new ReservationWorkflowResponse.ReservationStatus(workflow.workflowId(), workflow.status(),
                workflow.updatedAt(), workflow.lastErrorCode());
    }

    @Override
    public ReservationWorkflowResponse.LocationReservation retry(UUID workflowId) {
        ReservationWorkflowSnapshot workflow = repository.findByWorkflowId(workflowId);
        if (workflow == null) throw new OrderException(OrderException.Code.NOT_FOUND,
                "Inventory reservation workflow not found");
        if (ReservationTransitions.Rules.terminal(workflow.state())) return response(workflow, true);
        Instant now = clock.instant();
        Instant leaseUntil = now.plus(leaseDuration);
        UUID leaseToken = repository.claimWorkflowForRetry(workflowId, now, leaseUntil);
        if (leaseToken != null) transitions.process(new ReservationWorkflowLease(workflowId, leaseToken, leaseUntil));
        return response(repository.findByWorkflowId(workflowId), true);
    }

    @Override
    public List<ReservationWorkflowResponse.LocationReservation> needsReview(int limit) {
        if (limit < 1 || limit > 200) throw invalid("limit must be between 1 and 200");
        return repository.findNeedsReviewIds(limit).stream().map(this::find).toList();
    }

    @Override
    public ReservationWorkflowResponse.LocationReservation releaseNeedsReview(UUID workflowId) {
        ReservationWorkflowSnapshot workflow = repository.findByWorkflowId(workflowId);
        if (workflow == null) throw new OrderException(OrderException.Code.NOT_FOUND,
                "Inventory reservation workflow not found");
        Instant now = clock.instant();
        if (repository.requeueNeedsReviewForCompensation(workflowId, now)) {
            UUID leaseToken = repository.claimWorkflowForRetry(workflowId, now, now.plus(leaseDuration));
            if (leaseToken != null) transitions.process(new ReservationWorkflowLease(workflowId, leaseToken, now.plus(leaseDuration)));
        }
        return response(repository.findByWorkflowId(workflowId), true);
    }

    @Override
    public ReservationWorkflowResponse.LocationReservation cancel(UUID workflowId) {
        ReservationWorkflowSnapshot workflow = repository.findByWorkflowId(workflowId);
        if (workflow == null) throw new OrderException(OrderException.Code.NOT_FOUND,
                "Inventory reservation workflow not found");
        if (workflow.state() == LocationReservationWorkflowState.CANCELLED
                || workflow.state() == LocationReservationWorkflowState.FAILED
                || workflow.state() == LocationReservationWorkflowState.NEEDS_REVIEW
                || workflow.state() == LocationReservationWorkflowState.CANCEL_PENDING) {
            // 이미 요청된 취소는 recovery worker가 backoff에 따라 재시도하므로 반복 호출이 원격 호출을 늘리지 않는다.
            return response(workflow, true);
        }

        Instant now = clock.instant();
        repository.requestCancellation(workflowId, now);
        Instant leaseUntil = now.plus(leaseDuration);
        UUID leaseToken = repository.claimWorkflow(workflowId, now, leaseUntil);
        if (leaseToken != null) transitions.process(new ReservationWorkflowLease(workflowId, leaseToken, leaseUntil));
        return response(repository.findByWorkflowId(workflowId), true);
    }

    private record SubmissionAttempt(ReservationWorkflowSnapshot workflow, ReservationWorkflowLease lease, boolean replayed) {}
    @Override
    public ClaimOutcome claim(UUID workflowId) {
        return transitions.claim(workflowId);
    }

    @Override
    public int recoverDue(int batchSize) {
        return transitions.recoverDue(batchSize);
    }

    @Override
    public long needsReviewCount(boolean claimedResidual) {
        MetricsSnapshot snapshot = claimedResidual ? needsReviewClaimedSnapshot : needsReviewSnapshot;
        return (long) snapshot.get(() -> repository.countNeedsReview(claimedResidual));
    }

    @Override
    public double oldestDueAgeSeconds() {
        return oldestDueSnapshot.get(() -> repository.oldestDueAgeSeconds(clock.instant()));
    }

    private static ReservationWorkflowStatus mapStatus(ReservationStatusReader.Status status) {
        if (status == null) return null;
        return new ReservationWorkflowStatus(status.workflowId(), status.state(), status.updatedAt(),
                status.lastErrorCode());
    }

    private void validateCallbackUrl(String callbackUrl) {
        if (callbackUrl == null || callbackUrl.isBlank()) return;
        if (callbackUrl.length() > 2048) throw invalid("Callback URL is too long");
        try {
            URI uri = URI.create(callbackUrl);
            if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) {
                throw invalid("Callback URL must use http or https");
            }
            if (uri.getHost() == null) throw invalid("Callback URL must contain a host");
            if (uri.getUserInfo() != null) throw invalid("Callback URL must not contain user info");
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
            if (host.equals("localhost") || host.endsWith(".localhost")
                    || host.endsWith(".local") || host.endsWith(".internal")) {
                throw invalid("Callback URL must not target a local host");
            }
            for (InetAddress address : InetAddress.getAllByName(host)) {
                if (isPrivateAddress(address)) throw invalid("Callback URL must not target a private address");
            }
        } catch (UnknownHostException exception) {
            // DNS 미해석 호스트는 worker 전송 시 다시 해석된다. 사설 IP literal과 local 이름은 위에서 먼저 차단한다.
        } catch (IllegalArgumentException exception) {
            throw invalid("Callback URL is invalid");
        }
    }

    private static boolean isPrivateAddress(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return true;
        }
        if (address instanceof Inet6Address) {
            byte[] bytes = address.getAddress();
            return (bytes[0] & 0xfe) == 0xfc; // fc00::/7 unique local
        }
        return false;
    }

    private OrderException invalid(String message) {
        return new OrderException(OrderException.Code.INVALID_REQUEST, message);
    }

    private OrderException conflict(String message) {
        return new OrderException(OrderException.Code.CONFLICT, message);
    }

    private static ReservationWorkflowResponse.LocationReservation response(
            ReservationWorkflowSnapshot workflow, boolean replayed) {
        List<LocationResult> locations = workflow.locations().stream()
                .map(location -> new LocationResult(location.fulfillmentLocationId(), location.state(),
                        location.reservationId(), location.remoteExpiresAt(), location.lastErrorCode(),
                        location.items().stream().map(item -> new ReservationWorkflowResponse.LocationReservation.Item(
                                item.sellerId(), item.skuId(), item.quantity())).toList()))
                .toList();
        return new ReservationWorkflowResponse.LocationReservation(workflow.workflowId(), workflow.orderId(),
                workflow.idempotencyKey(), workflow.state(), locations, workflow.createdAt(),
                workflow.updatedAt(), replayed);
    }

    static final class MetricsSnapshot {

    private final long ttlNanos;
    private long refreshedAt;
    private double value;

    MetricsSnapshot(Duration ttl) {
        this.ttlNanos = ttl.toNanos();
    }

    synchronized double get(DoubleSupplier loader) {
        long now = System.nanoTime();
        if (refreshedAt != 0 && now - refreshedAt < ttlNanos) return value;
        value = loader.getAsDouble();
        refreshedAt = now;
        return value;
    }
    }


    static final class RequestNormalizer {

    private static final Pattern SKU_IDENTIFIER = Pattern.compile("[A-Za-z0-9._-]{1,96}");

    private RequestNormalizer() {
    }

    static void validateIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 128) {
            throw invalid("Idempotency-Key must contain between 1 and 128 characters");
        }
    }

    static List<ReservationWorkflowLocationPlan> normalize(List<LocationAllocation> allocations) {
        if (allocations == null || allocations.isEmpty()) {
            throw invalid("At least one fulfillment location is required");
        }
        Map<UUID, TreeMap<UUID, TreeMap<String, Integer>>> grouped = new TreeMap<>();
        for (LocationAllocation allocation : allocations) {
            if (allocation == null || allocation.fulfillmentLocationId() == null
                    || allocation.items() == null || allocation.items().isEmpty()) {
                throw invalid("Each fulfillment location allocation must contain items");
            }
            for (Item item : allocation.items()) {
                if (item == null || item.sellerId() == null || item.skuId() == null
                        || !SKU_IDENTIFIER.matcher(item.skuId()).matches() || item.quantity() < 1) {
                    throw invalid("Seller, SKU, and positive quantity are required");
                }
                try {
                    grouped.computeIfAbsent(allocation.fulfillmentLocationId(), ignored -> new TreeMap<>())
                            .computeIfAbsent(item.sellerId(), ignored -> new TreeMap<>())
                            .merge(item.skuId(), item.quantity(), Math::addExact);
                } catch (ArithmeticException exception) {
                    throw invalid("Aggregated inventory quantity is out of range");
                }
            }
        }
        List<ReservationWorkflowLocationPlan> plans = new ArrayList<>(grouped.size());
        grouped.forEach((locationId, sellerItems) -> {
            List<ReservationWorkflowItemRecord> items = new ArrayList<>();
            sellerItems.forEach((sellerId, skuItems) -> skuItems.forEach((skuId, quantity) ->
                    items.add(new ReservationWorkflowItemRecord(sellerId, skuId, quantity))));
            plans.add(new ReservationWorkflowLocationPlan(locationId, List.copyOf(items)));
        });
        return List.copyOf(plans);
    }

    private static OrderException invalid(String message) {
        return new OrderException(OrderException.Code.INVALID_REQUEST, message);
    }
    }


}
