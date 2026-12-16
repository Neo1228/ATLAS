package com.atlas.application.provider.location;

import com.atlas.order.dto.request.LocationReservationRequest.Item;
import com.atlas.order.dto.response.ReservationWorkflowResponse;
import com.atlas.order.exception.LocationClientException;
import com.atlas.order.model.RemoteReservationStatus;
import com.atlas.order.service.LocationClient;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Semaphore;

@Component
@ConditionalOnProperty(name = "atlas.order-inventory-reservation.enabled", havingValue = "true")
public class RemoteLocationClient implements LocationClient {
    private final Map<UUID, URI> endpoints;
    private final Map<UUID, RestClient> clients = new ConcurrentHashMap<>();
    private final RestClient.Builder builder;
    private final String serviceToken;
    private final Duration connectTimeout;
    private final Duration readTimeout;
    private final String httpClient;
    private final ClientHttpRequestFactory requestFactory;
    private final CellGuard cellGuard;

    public RemoteLocationClient(RestClient.Builder builder,
            @Value("${atlas.order-inventory-reservation.location-endpoints:}") String endpointConfiguration,
            @Value("${atlas.order-inventory-reservation.service-token:}") String serviceToken,
            @Value("${atlas.order-inventory-reservation.connect-timeout:250ms}") Duration connectTimeout,
            @Value("${atlas.order-inventory-reservation.read-timeout:PT2S}") Duration readTimeout,
            @Value("${atlas.order-inventory-reservation.location.http-client:simple}") String httpClient,
            @Value("${atlas.order-inventory-reservation.bulkhead.max-concurrent-calls:0}") int maxConcurrentCalls,
            @Value("${atlas.order-inventory-reservation.circuit-breaker.enabled:false}") boolean circuitEnabled,
            @Value("${atlas.order-inventory-reservation.circuit-breaker.failure-threshold:3}") int failureThreshold,
            @Value("${atlas.order-inventory-reservation.circuit-breaker.open-duration:PT10S}") Duration openDuration,
            Clock clock,
            MeterRegistry meters) {
        this.cellGuard = new CellGuard(maxConcurrentCalls, circuitEnabled, failureThreshold, openDuration,
                clock, meters);
        this.builder = builder;
        this.endpoints = parseEndpoints(endpointConfiguration);
        this.serviceToken = serviceToken;
        this.connectTimeout = connectTimeout;
        this.readTimeout = readTimeout;
        this.httpClient = httpClient == null ? "simple" : httpClient.trim().toLowerCase(Locale.ROOT);
        if (!this.httpClient.equals("simple") && !this.httpClient.equals("jdk")) {
            throw new IllegalArgumentException("Inventory location HTTP client must be simple or jdk");
        }
        this.requestFactory = requestFactory(this.httpClient, connectTimeout, readTimeout);
        if (serviceToken == null || serviceToken.length() < 32) {
            throw new IllegalStateException("Inventory service token must contain at least 32 characters");
        }
        if (endpoints.isEmpty()) throw new IllegalStateException("Inventory location endpoints are required");
    }

    @Override
    public ReservationWorkflowResponse.RemoteReservation reserve(UUID fulfillmentLocationId, UUID orderId, String idempotencyKey,
            List<Item> items) {
        ReserveRequest request = new ReserveRequest(orderId,
                items.stream().map(item -> new RequestItem(item.sellerId(), item.skuId(), item.quantity())).toList());
        try {
            InventoryResponse response = guarded(fulfillmentLocationId, () -> client(fulfillmentLocationId).post()
                    .uri("/internal/v1/fulfillment-locations/{locationId}/reservations", fulfillmentLocationId)
                    .header("Idempotency-Key", idempotencyKey)
                    .body(request)
                    .retrieve()
                    .body(InventoryResponse.class));
            if (response == null || response.reservationId() == null || response.expiresAt() == null) {
                throw new LocationClientException(LocationClientException.Failure.RETRYABLE_UNKNOWN,
                        "EMPTY_RESPONSE", "Inventory service returned no reservation identity or expiry");
            }
            return new ReservationWorkflowResponse.RemoteReservation(response.reservationId(), status(response),
                    response.expiresAt());
        } catch (RestClientResponseException exception) {
            throw clientFailure(exception);
        } catch (ResourceAccessException exception) {
            throw new LocationClientException(LocationClientException.Failure.RETRYABLE_UNKNOWN,
                    "INVENTORY_UNAVAILABLE", "Inventory service result is unknown");
        } catch (RestClientException exception) {
            throw new LocationClientException(LocationClientException.Failure.RETRYABLE_UNKNOWN,
                    "INVENTORY_UNAVAILABLE", "Inventory service result is unknown");
        }
    }

    @Override
    public void cancel(UUID fulfillmentLocationId, UUID orderId, String idempotencyKey) {
        try {
            guarded(fulfillmentLocationId, () -> client(fulfillmentLocationId).post()
                    .uri("/internal/v1/fulfillment-locations/{locationId}/reservations/cancel", fulfillmentLocationId)
                    .header("Idempotency-Key", idempotencyKey)
                    .body(new CancellationRequest(orderId))
                    .retrieve()
                    .toBodilessEntity());
        } catch (RestClientResponseException exception) {
            throw clientFailure(exception);
        } catch (ResourceAccessException exception) {
            throw new LocationClientException(LocationClientException.Failure.RETRYABLE_UNKNOWN,
                    "INVENTORY_UNAVAILABLE", "Inventory cancellation result is unknown");
        } catch (RestClientException exception) {
            throw new LocationClientException(LocationClientException.Failure.RETRYABLE_UNKNOWN,
                    "INVENTORY_UNAVAILABLE", "Inventory cancellation result is unknown");
        }
    }

    @Override
    public ReservationWorkflowResponse.RemoteReservation claim(UUID fulfillmentLocationId, UUID reservationId) {
        return transition(fulfillmentLocationId, reservationId, "claim", Set.of(RemoteReservationStatus.CLAIMED));
    }

    @Override
    public ReservationWorkflowResponse.RemoteReservation release(UUID fulfillmentLocationId, UUID reservationId) {
        return transition(fulfillmentLocationId, reservationId, "release",
                Set.of(RemoteReservationStatus.RELEASED, RemoteReservationStatus.EXPIRED,
                        RemoteReservationStatus.CANCELLED));
    }

    @Override
    public ReservationWorkflowResponse.RemoteReservation restore(UUID fulfillmentLocationId, UUID reservationId) {
        return transition(fulfillmentLocationId, reservationId, "restore", Set.of(RemoteReservationStatus.RELEASED));
    }

    @Override
    public ReservationWorkflowResponse.RemoteReservation restock(UUID fulfillmentLocationId, UUID reservationId, String restockKey,
            List<Item> items) {
        RestockRequest request = new RestockRequest(
                items.stream().map(item -> new RequestItem(item.sellerId(), item.skuId(), item.quantity())).toList());
        try {
            InventoryResponse response = guarded(fulfillmentLocationId, () -> client(fulfillmentLocationId).post()
                    .uri("/internal/v1/fulfillment-locations/{locationId}/reservations/{reservationId}/restock",
                            fulfillmentLocationId, reservationId)
                    .header("Idempotency-Key", restockKey)
                    .body(request)
                    .retrieve()
                    .body(InventoryResponse.class));
            if (response == null || !reservationId.equals(response.reservationId())) {
                throw new LocationClientException(LocationClientException.Failure.RETRYABLE_UNKNOWN,
                        "EMPTY_OR_UNEXPECTED_RESPONSE", "Inventory restock result is unknown");
            }
            return new ReservationWorkflowResponse.RemoteReservation(response.reservationId(), status(response),
                    response.expiresAt());
        } catch (RestClientResponseException exception) {
            throw clientFailure(exception);
        } catch (RestClientException exception) {
            throw new LocationClientException(LocationClientException.Failure.RETRYABLE_UNKNOWN,
                    "INVENTORY_UNAVAILABLE", "Inventory restock result is unknown");
        }
    }

    @Override
    public long availableStock(UUID fulfillmentLocationId, UUID sellerId, String skuId) {
        try {
            StockResponse response = guarded(fulfillmentLocationId, () -> client(fulfillmentLocationId).get()
                    .uri("/internal/v1/fulfillment-locations/{locationId}/availability/{sellerId}/{skuId}",
                            fulfillmentLocationId, sellerId, skuId)
                    .retrieve()
                    .body(StockResponse.class));
            if (response == null) {
                throw new LocationClientException(LocationClientException.Failure.RETRYABLE_UNKNOWN,
                        "EMPTY_RESPONSE", "Inventory stock is unknown");
            }
            return response.available();
        } catch (RestClientResponseException exception) {
            if (exception.getStatusCode().value() == 404) return 0;
            throw clientFailure(exception);
        } catch (RestClientException exception) {
            throw new LocationClientException(LocationClientException.Failure.RETRYABLE_UNKNOWN,
                    "INVENTORY_UNAVAILABLE", "Inventory stock is unknown");
        }
    }

    private ReservationWorkflowResponse.RemoteReservation transition(UUID fulfillmentLocationId, UUID reservationId,
            String operation, Set<RemoteReservationStatus> acceptedStates) {
        try {
            InventoryResponse response = guarded(fulfillmentLocationId, () -> client(fulfillmentLocationId).post()
                    .uri("/internal/v1/fulfillment-locations/{locationId}/reservations/{reservationId}/{operation}",
                            fulfillmentLocationId, reservationId, operation)
                    .retrieve()
                    .body(InventoryResponse.class));
            if (response == null || !reservationId.equals(response.reservationId())) {
                throw new LocationClientException(
                        LocationClientException.Failure.RETRYABLE_UNKNOWN,
                        "EMPTY_OR_UNEXPECTED_RESPONSE", "Inventory location transition result is unknown");
            }
            RemoteReservationStatus status = status(response);
            if (!acceptedStates.contains(status)) {
                throw new LocationClientException(
                        LocationClientException.Failure.RETRYABLE_UNKNOWN,
                        "EMPTY_OR_UNEXPECTED_RESPONSE", "Inventory location transition result is unknown");
            }
            return new ReservationWorkflowResponse.RemoteReservation(response.reservationId(), status, response.expiresAt());
        } catch (RestClientResponseException exception) {
            throw clientFailure(exception);
        } catch (ResourceAccessException exception) {
            throw new LocationClientException(LocationClientException.Failure.RETRYABLE_UNKNOWN,
                    "INVENTORY_UNAVAILABLE", "Inventory location transition result is unknown");
        } catch (RestClientException exception) {
            throw new LocationClientException(LocationClientException.Failure.RETRYABLE_UNKNOWN,
                    "INVENTORY_UNAVAILABLE", "Inventory location transition result is unknown");
        }
    }

    /** 요청 스레드의 동시 호출 상한 안에서 호출한다(기본은 상한 없음). */
    private <T> T guarded(UUID fulfillmentLocationId, Supplier<T> call) {
        if (!endpoints.containsKey(fulfillmentLocationId)) {
            throw new LocationClientException(LocationClientException.Failure.PERMANENT,
                    "LOCATION_ENDPOINT_MISSING", "No inventory service endpoint is configured for the location");
        }
        return cellGuard.call(fulfillmentLocationId, call);
    }

    private RestClient client(UUID fulfillmentLocationId) {
        URI endpoint = endpoints.get(fulfillmentLocationId);
        if (endpoint == null) {
            throw new LocationClientException(LocationClientException.Failure.PERMANENT,
                    "LOCATION_ENDPOINT_MISSING", "No inventory service endpoint is configured for the location");
        }
        return clients.computeIfAbsent(fulfillmentLocationId, ignored -> builder.clone()
                .baseUrl(endpoint.toString()).requestFactory(requestFactory)
                .defaultHeader("X-Atlas-Service-Token", serviceToken).build());
    }

    /**
     * location endpoint가 늘어도 selector와 connection pool을 endpoint마다 새로 만들지 않도록 factory를 공유한다.
     * HTTP/2 연결은 HttpClient 내부에서 origin별로 유지하고, 같은 endpoint 동시 호출은 stream으로 다중화된다.
     */
    private static ClientHttpRequestFactory requestFactory(String httpClient, Duration connectTimeout,
            Duration readTimeout) {
        if (httpClient.equals("jdk")) {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(connectTimeout)
                    .version(HttpClient.Version.HTTP_2)
                    .build();
            JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(client);
            factory.setReadTimeout(readTimeout);
            return factory;
        }
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeout);
        factory.setReadTimeout(readTimeout);
        return factory;
    }

    private LocationClientException clientFailure(RestClientResponseException exception) {
        String code = "INVENTORY_HTTP_" + exception.getStatusCode().value();
        try {
            Map<?, ?> body = exception.getResponseBodyAs(Map.class);
            Object bodyCode = body.get("code");
            if (bodyCode instanceof String value && !value.isBlank()) code = value;
        } catch (RuntimeException ignored) {
            // 계약 밖 응답은 업무 데이터로 해석하지 않고 HTTP status로만 분류한다.
        }
        int status = exception.getStatusCode().value();
        if (LocationClientException.isDefinitiveRejectionCode(code)) {
            return new LocationClientException(
                    LocationClientException.Failure.DEFINITIVE_REJECTION, code, "Inventory rejected the command");
        }
        if (status == 429 || status >= 500) {
            return new LocationClientException(
                    LocationClientException.Failure.RETRYABLE_UNKNOWN, code, "Inventory service is unavailable");
        }
        return new LocationClientException(
                LocationClientException.Failure.PERMANENT, code, "Inventory command was rejected");
    }

    /**
     * 응답의 예약 상태 문자열을 이 경계에서 한 번 enum 으로 바꾼다. 모르는 값(또는 빈 값)은 inventory-location 이
     * 따로 배포되어 이 서비스가 모르는 상태를 먼저 보낸 경우로 보고 재시도 가능한 unknown 으로 분류한다. 호출이 원격에서
     * 이미 반영됐을 수 있어 확정 거절로 보면 잡힌 재고를 놓치고, 모든 명령이 Idempotency-Key 나 reservationId 로
     * 멱등이라 같은 명령을 다시 보내는 것은 안전하다. transition 결과가 기대한 상태가 아닐 때의 기존 분류와도 같다.
     */
    private static RemoteReservationStatus status(InventoryResponse response) {
        String value = response.status();
        if (value != null) {
            for (RemoteReservationStatus candidate : RemoteReservationStatus.values()) {
                if (candidate.name().equals(value)) return candidate;
            }
        }
        throw new LocationClientException(LocationClientException.Failure.RETRYABLE_UNKNOWN,
                "UNKNOWN_RESERVATION_STATUS", "Inventory service returned an unknown reservation status");
    }

    private Map<UUID, URI> parseEndpoints(String configuration) {
        if (configuration == null || configuration.isBlank()) return Map.of();
        Map<UUID, URI> parsed = new HashMap<>();
        for (String entry : configuration.split(";")) {
            String[] parts = entry.split("=", 2);
            if (parts.length != 2 || parts[0].isBlank() || parts[1].isBlank()) {
                throw new IllegalStateException("Inventory endpoints must use locationId=url;locationId=url format");
            }
            URI previous = parsed.put(UUID.fromString(parts[0].trim()), URI.create(parts[1].trim()));
            if (previous != null) throw new IllegalStateException("Inventory location endpoint is duplicated");
        }
        return Map.copyOf(parsed);
    }

    private record ReserveRequest(UUID orderId, List<RequestItem> items) {
    }

    private record StockResponse(long available) {
    }

    private record RestockRequest(List<RequestItem> items) {
    }

    private record RequestItem(UUID sellerId, String skuId, int quantity) {
    }

    private record CancellationRequest(UUID orderId) {
    }

    /** {@code status} 는 {@link #status(InventoryResponse)} 에서 파싱하므로 역직렬화 단계에서는 문자열로 받는다. */
    private record InventoryResponse(UUID reservationId, String status, Instant expiresAt) {
    }

    static final class CellGuard {

    private final int maxConcurrentCalls;
    private final boolean circuitEnabled;
    private final int failureThreshold;
    private final Duration openDuration;
    private final Clock clock;
    private final MeterRegistry meters;
    private final ConcurrentMap<UUID, Cell> cells = new ConcurrentHashMap<>();

    CellGuard(int maxConcurrentCalls, boolean circuitEnabled, int failureThreshold, Duration openDuration,
            Clock clock, MeterRegistry meters) {
        if (circuitEnabled && failureThreshold < 1) {
            throw new IllegalArgumentException("Circuit failure threshold must be positive");
        }
        if (circuitEnabled && (openDuration == null || openDuration.isNegative() || openDuration.isZero())) {
            throw new IllegalArgumentException("Circuit open duration must be positive");
        }
        this.maxConcurrentCalls = maxConcurrentCalls;
        this.circuitEnabled = circuitEnabled;
        this.failureThreshold = failureThreshold;
        this.openDuration = openDuration;
        this.clock = clock;
        this.meters = meters;
    }

    <T> T call(UUID locationId, Supplier<T> action) {
        Cell cell = cells.computeIfAbsent(locationId, this::newCell);
        if (cell.permits != null && !cell.permits.tryAcquire()) {
            cell.bulkheadRejected.increment();
            throw new LocationClientException(LocationClientException.Failure.RETRYABLE_UNKNOWN,
                    "INVENTORY_BUSY", "Inventory in-flight call limit reached for this location");
        }
        try {
            if (!cell.allow(clock.instant())) {
                cell.circuitRejected.increment();
                throw new LocationClientException(LocationClientException.Failure.RETRYABLE_UNKNOWN,
                        "INVENTORY_CIRCUIT_OPEN", "Inventory location circuit is open");
            }
            try {
                T result = action.get();
                cell.success();
                cell.successCalls.increment();
                return result;
            } catch (LocationClientException exception) {
                if (exception.failure() == LocationClientException.Failure.RETRYABLE_UNKNOWN) {
                    cell.failure(clock.instant());
                    cell.failureCalls.increment();
                } else {
                    cell.success();
                    cell.rejectedCalls.increment();
                }
                throw exception;
            } catch (RuntimeException exception) {
                // 공급자 계약으로 분류되지 않은 예외가 probe를 영구 점유하지 않게 한다.
                cell.success();
                throw exception;
            }
        } finally {
            if (cell.permits != null) cell.permits.release();
        }
    }

    private Cell newCell(UUID locationId) {
        Cell cell = new Cell(maxConcurrentCalls > 0 ? new Semaphore(maxConcurrentCalls) : null,
                Counter.builder("atlas.inventory.location.calls")
                        .description("Inventory location calls by outcome")
                        .tag("location", locationId.toString()).tag("outcome", "success").register(meters),
                Counter.builder("atlas.inventory.location.calls")
                        .description("Inventory location calls by outcome")
                        .tag("location", locationId.toString()).tag("outcome", "failure").register(meters),
                Counter.builder("atlas.inventory.location.calls")
                        .description("Inventory location calls by outcome")
                        .tag("location", locationId.toString()).tag("outcome", "rejected").register(meters),
                Counter.builder("atlas.inventory.location.bulkhead.rejected")
                        .description("Inventory location calls rejected before sending")
                        .tag("location", locationId.toString()).tag("reason", "bulkhead").register(meters),
                Counter.builder("atlas.inventory.location.circuit.rejected")
                        .description("Inventory location calls rejected before sending")
                        .tag("location", locationId.toString()).tag("reason", "circuit").register(meters));
        Gauge.builder("atlas.inventory.location.circuit.open", cell,
                        value -> value.isOpen(clock.instant()) ? 1 : 0)
                .description("1 when the inventory location circuit is open")
                .tag("location", locationId.toString())
                .register(meters);
        return cell;
    }

    private final class Cell {
        private final Semaphore permits;
        private final Counter successCalls;
        private final Counter failureCalls;
        private final Counter rejectedCalls;
        private final Counter bulkheadRejected;
        private final Counter circuitRejected;
        private int failures;
        private Instant openUntil;
        private boolean probeInFlight;

        private Cell(Semaphore permits, Counter successCalls, Counter failureCalls, Counter rejectedCalls,
                Counter bulkheadRejected, Counter circuitRejected) {
            this.permits = permits;
            this.successCalls = successCalls;
            this.failureCalls = failureCalls;
            this.rejectedCalls = rejectedCalls;
            this.bulkheadRejected = bulkheadRejected;
            this.circuitRejected = circuitRejected;
        }

        private synchronized boolean allow(Instant now) {
            if (!circuitEnabled || openUntil == null) return true;
            if (now.isBefore(openUntil)) return false;
            if (probeInFlight) return false;
            probeInFlight = true;
            return true;
        }

        private synchronized boolean isOpen(Instant now) {
            return circuitEnabled && openUntil != null && now.isBefore(openUntil);
        }

        private synchronized void success() {
            failures = 0;
            openUntil = null;
            probeInFlight = false;
        }

        private synchronized void failure(Instant now) {
            if (!circuitEnabled) return;
            if (probeInFlight) {
                openUntil = now.plus(openDuration);
                probeInFlight = false;
                failures = 0;
                return;
            }
            if (++failures >= failureThreshold) {
                openUntil = now.plus(openDuration);
                failures = 0;
            }
        }
    }
    }


}
