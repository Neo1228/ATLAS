package com.atlas.crash;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * inventory-location 계약의 상태 모델(프로토콜 수준 MockWebServer). 예약 멱등 key, 주문 단위 취소 tombstone,
 * claim 뒤 취소 거절(INVALID_STATE), restore, restock key 멱등을 실제 서비스 규칙대로 따르고, crash 열거가 재고
 * 보존과 이중 반영을 확인할 수 있도록 상태와 호출 이력을 노출한다.
 */
final class StatefulLocationServer {
    /** 한 예약. {@code restocked}는 환불로 되돌린 누적 수량이다. */
    private static final class Reservation {
        final UUID id = UUID.randomUUID();
        final UUID orderId;
        final String stockKey;
        final int quantity;
        String status = "RESERVED";
        int restocked;

        Reservation(UUID orderId, String stockKey, int quantity) {
            this.orderId = orderId;
            this.stockKey = stockKey;
            this.quantity = quantity;
        }

        int held() {
            return status.equals("RESERVED") ? quantity : status.equals("CLAIMED") ? quantity - restocked : 0;
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private final MockWebServer server = new MockWebServer();
    private final Map<String, Integer> initial = new HashMap<>();
    private final Map<String, Integer> available = new HashMap<>();
    private final Set<String> rejectedClaims = new HashSet<>();
    private final Map<UUID, Reservation> byId = new HashMap<>();
    private final Map<String, Reservation> byKey = new HashMap<>();
    private final Set<String> tombstones = new HashSet<>();
    private final Map<String, UUID> restockKeys = new HashMap<>();
    private final List<String> history = new ArrayList<>();

    StatefulLocationServer() {
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                return handle(request);
            }
        });
        try {
            server.start();
        } catch (IOException exception) {
            throw new IllegalStateException(exception);
        }
    }

    String baseUrl() {
        return server.url("/").toString().replaceAll("/$", "");
    }

    void shutdown() throws IOException {
        server.shutdown();
    }

    /** location 하나의 SKU 재고를 심는다. 같은 SKU를 여러 location에 심으면 location별로 따로 센다. */
    synchronized void seed(UUID locationId, UUID sellerId, String sku, int quantity) {
        String key = stockKey(locationId, sellerId, sku);
        initial.put(key, quantity);
        available.put(key, quantity);
    }

    /** 이 SKU의 claim 요청을 만료 거절(RESERVATION_EXPIRED)로 답한다(예약 TTL이 지난 location을 흉내 낸다). */
    synchronized void rejectClaims(UUID sellerId, String sku) {
        rejectedClaims.add(sellerId + "/" + sku);
    }

    /** 재고 보존 위반 수. location 하나라도 {@code available + 보유 = 초기값}이 깨지면 위반으로 센다. */
    synchronized int conservationViolations(UUID sellerId, String sku) {
        int violations = 0;
        for (String key : initial.keySet()) {
            if (!key.endsWith("/" + sellerId + "/" + sku)) continue;
            int held = byId.values().stream().filter(r -> r.stockKey.equals(key)).mapToInt(Reservation::held).sum();
            if (available.get(key) < 0 || available.get(key) + held != initial.get(key)) violations++;
        }
        return violations;
    }

    /** 모든 location의 판매 가능 수량 합. */
    synchronized int availableOf(UUID sellerId, String sku) {
        return available.entrySet().stream().filter(e -> e.getKey().endsWith("/" + sellerId + "/" + sku))
                .mapToInt(Map.Entry::getValue).sum();
    }

    /** 모든 location에서 이 SKU를 쥐고 있는 수량(RESERVED + CLAIMED 중 환불로 돌려주지 않은 것). */
    synchronized int heldOf(UUID sellerId, String sku) {
        return byId.values().stream().filter(r -> r.stockKey.endsWith("/" + sellerId + "/" + sku))
                .mapToInt(Reservation::held).sum();
    }

    /** 이 주문의 예약 상태 목록(정렬). 예약이 없으면 빈 목록. */
    synchronized List<String> statusesOf(UUID orderId) {
        return byId.values().stream().filter(r -> r.orderId.equals(orderId)).map(r -> r.status).sorted().toList();
    }

    synchronized int historySize() {
        return history.size();
    }

    synchronized List<String> historyFrom(int from) {
        return List.copyOf(history.subList(from, history.size()));
    }

    private synchronized MockResponse handle(RecordedRequest request) {
        String path = request.getPath() == null ? "" : request.getPath();
        String[] parts = path.split("/");
        String last = parts[parts.length - 1];
        UUID locationId = locationOf(parts);
        if (request.getMethod().equals("GET") && path.contains("/availability/")) {
            String key = stockKey(locationId, UUID.fromString(parts[parts.length - 2]), last);
            return json(200, "{\"available\":" + available.getOrDefault(key, 0) + "}");
        }
        MockResponse response;
        if (last.equals("reservations")) {
            response = reserve(request, locationId);
        } else if (last.equals("cancel") && parts[parts.length - 2].equals("reservations")) {
            response = cancel(request, locationId);
        } else if (last.equals("restock")) {
            response = restock(request, UUID.fromString(parts[parts.length - 2]));
        } else {
            response = transition(UUID.fromString(parts[parts.length - 2]), last);
        }
        history.add(last + " -> " + response.getStatus());
        return response;
    }

    private static UUID locationOf(String[] parts) {
        for (int index = 0; index < parts.length - 1; index++) {
            if (parts[index].equals("fulfillment-locations")) return UUID.fromString(parts[index + 1]);
        }
        throw new IllegalStateException("location id missing in path");
    }

    private MockResponse reserve(RecordedRequest request, UUID locationId) {
        String key = request.getHeader("Idempotency-Key");
        JsonNode body = JSON.readTree(request.getBody().readUtf8());
        UUID orderId = UUID.fromString(body.get("orderId").asString());
        JsonNode item = body.get("items").get(0);
        String stockKey = stockKey(locationId, UUID.fromString(item.get("sellerId").asString()),
                item.get("skuId").asString());
        int quantity = item.get("quantity").asInt();
        Reservation prior = byKey.get(key);
        if (prior != null) {
            if (!prior.orderId.equals(orderId)) return error(409, "IDEMPOTENCY_CONFLICT");
            if (prior.status.equals("CANCELLED")) return error(409, "RESERVATION_CANCELLED");
            return reservation(200, prior);
        }
        if (tombstones.contains(locationId + ":" + orderId)) return error(409, "RESERVATION_CANCELLED");
        if (available.getOrDefault(stockKey, 0) < quantity) return error(409, "INSUFFICIENT_STOCK");
        available.merge(stockKey, -quantity, Integer::sum);
        Reservation created = new Reservation(orderId, stockKey, quantity);
        byKey.put(key, created);
        byId.put(created.id, created);
        return reservation(201, created);
    }

    /** 주문 단위 취소. location 서비스는 각자 자기 location의 예약만 보므로 이 location의 예약과 tombstone만 다룬다. */
    private MockResponse cancel(RecordedRequest request, UUID locationId) {
        UUID orderId = UUID.fromString(JSON.readTree(request.getBody().readUtf8()).get("orderId").asString());
        Reservation found = byId.values().stream()
                .filter(r -> r.orderId.equals(orderId) && r.stockKey.startsWith(locationId + "/"))
                .findFirst().orElse(null);
        if (found == null) {
            tombstones.add(locationId + ":" + orderId);
            return json(200, "{\"reservationId\":\"" + UUID.randomUUID() + "\",\"status\":\"CANCELLED\"}");
        }
        if (found.status.equals("RESERVED")) {
            available.merge(found.stockKey, found.quantity, Integer::sum);
            found.status = "CANCELLED";
        } else if (found.status.equals("CLAIMED")) {
            return error(409, "INVALID_STATE");
        }
        return reservation(200, found);
    }

    private MockResponse transition(UUID reservationId, String operation) {
        Reservation reservation = byId.get(reservationId);
        if (reservation == null) return error(404, "NOT_FOUND");
        switch (operation) {
            case "claim" -> {
                if (reservation.status.equals("CANCELLED")) return error(409, "RESERVATION_CANCELLED");
                if (reservation.status.equals("RESERVED") && rejectedClaims.stream().anyMatch(
                        key -> reservation.stockKey.endsWith("/" + key))) {
                    return error(409, "RESERVATION_EXPIRED");
                }
                if (reservation.status.equals("RESERVED")) reservation.status = "CLAIMED";
                else if (!reservation.status.equals("CLAIMED")) return error(409, "INVALID_STATE");
            }
            case "release" -> {
                if (reservation.status.equals("RESERVED")) {
                    available.merge(reservation.stockKey, reservation.quantity, Integer::sum);
                    reservation.status = "RELEASED";
                } else if (reservation.status.equals("CLAIMED")) {
                    return error(409, "INVALID_STATE");
                }
            }
            case "restore" -> {
                if (reservation.status.equals("CLAIMED")) {
                    available.merge(reservation.stockKey, reservation.quantity - reservation.restocked,
                            Integer::sum);
                    reservation.status = "RELEASED";
                } else if (!reservation.status.equals("RELEASED")) {
                    return error(409, "INVALID_STATE");
                }
            }
            default -> {
                return error(404, "NOT_FOUND");
            }
        }
        return reservation(200, reservation);
    }

    private MockResponse restock(RecordedRequest request, UUID reservationId) {
        String key = request.getHeader("Idempotency-Key");
        Reservation reservation = byId.get(reservationId);
        if (reservation == null) return error(404, "NOT_FOUND");
        if (restockKeys.containsKey(key)) return reservation(200, reservation);
        if (!reservation.status.equals("CLAIMED")) return error(409, "INVALID_STATE");
        int quantity = JSON.readTree(request.getBody().readUtf8()).get("items").get(0).get("quantity").asInt();
        if (reservation.restocked + quantity > reservation.quantity) return error(409, "RESTOCK_EXCEEDS_CLAIMED");
        reservation.restocked += quantity;
        available.merge(reservation.stockKey, quantity, Integer::sum);
        restockKeys.put(key, reservationId);
        return reservation(200, reservation);
    }

    private static String stockKey(UUID locationId, UUID sellerId, String sku) {
        return locationId + "/" + sellerId + "/" + sku;
    }

    private static MockResponse reservation(int code, Reservation reservation) {
        return json(code, "{\"reservationId\":\"" + reservation.id + "\",\"status\":\"" + reservation.status
                + "\",\"expiresAt\":\"" + Instant.now().plusSeconds(600) + "\"}");
    }

    private static MockResponse error(int code, String errorCode) {
        return json(code, "{\"code\":\"" + errorCode + "\",\"message\":\"" + errorCode + "\"}");
    }

    private static MockResponse json(int code, String body) {
        return new MockResponse().setResponseCode(code).addHeader("Content-Type", "application/json").setBody(body);
    }
}
