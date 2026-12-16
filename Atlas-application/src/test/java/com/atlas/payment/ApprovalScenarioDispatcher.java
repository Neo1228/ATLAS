package com.atlas.payment;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 두 자식이 함께 쓰는 주문·효과 장부. 조회에 무조건 같은 상태를 주거나 호출을 키별로 먼저
 * 합산하면 중복 호출과 중복 효과를 구별할 수 없다. 원문과 외부 식별자는 파일에 남기지 않는다.
 */
final class ApprovalScenarioDispatcher extends Dispatcher {
    static final long AUTHORIZE_MS = 50;
    static final long CAPTURE_MS = 80;
    private static final String AMOUNT = "{\"currency_code\":\"USD\",\"value\":\"12.91\"}";
    private static final String ORDERS = "/v2/checkout/orders";
    private static final String AUTHORIZATIONS = "/v2/payments/authorizations/";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    enum Fault { NONE, BEFORE_AUTHORIZE, AFTER_AUTHORIZE, AFTER_CAPTURE, DISCONNECT, HIDE_ONCE }

    /** 한 주문 안의 동일 키는 효과 하나, 다른 키나 본문은 흡수하지 않고 위반으로 센다. */
    static final class Effects {
        private final Map<String, String> payloadByKey = new HashMap<>();
        private final Map<String, Set<String>> receivedKeys = new HashMap<>();
        private final Map<String, Set<String>> effectKeys = new HashMap<>();
        private final Map<String, Integer> calls = new HashMap<>();
        private int violations;

        synchronized void received(String operation) {
            calls.merge(operation, 1, Integer::sum);
        }

        synchronized boolean apply(String operation, String expected, String key, String payload) {
            if (key == null || key.isBlank()) {
                violations++;
                return false;
            }
            receivedKeys.computeIfAbsent(operation, ignored -> new HashSet<>()).add(key);
            String stored = payloadByKey.get(operation + ":" + key);
            if (!key.equals(expected) || (stored != null && !payload.equals(stored))) {
                violations++;
                return false;
            }
            payloadByKey.putIfAbsent(operation + ":" + key, payload);
            effectKeys.computeIfAbsent(operation, ignored -> new HashSet<>()).add(key);
            return true;
        }

        synchronized int calls(String operation) { return calls.getOrDefault(operation, 0); }
        synchronized int count(String operation) { return effectKeys.getOrDefault(operation, Set.of()).size(); }
        synchronized int requestKeys(String operation) { return receivedKeys.getOrDefault(operation, Set.of()).size(); }
        synchronized int violations() { return violations; }
    }

    static final class Trial {
        final int sequence;
        final Fault fault;
        final Effects book = new Effects();
        final CountDownLatch stopped = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);
        final AtomicLong firstAuthorizeEnd = new AtomicLong(Long.MAX_VALUE);
        final AtomicInteger hidden = new AtomicInteger();
        volatile UUID attempt;
        volatile UUID owner;
        volatile String createKey;
        volatile boolean approved;

        Trial(int sequence, Fault fault) {
            this.sequence = sequence;
            this.fault = fault;
        }

        String order() { return "ORDER-" + sequence; }
        String authorization() { return "AUTH-" + sequence; }
        String capture() { return "CAP-" + sequence; }

        String key(String operation) {
            return UUID.nameUUIDFromBytes((attempt + ":" + operation).getBytes(StandardCharsets.UTF_8)).toString();
        }

        void approve(UUID checkout, UUID attemptId, String orderId) {
            attempt = attemptId;
            if (!checkout.equals(owner) || !order().equals(orderId) || !key("create-order").equals(createKey)) {
                throw new IllegalStateException("Order did not match its expected identity");
            }
            approved = true;
        }

        void hold(Fault point) throws InterruptedException {
            if (point != fault || stopped.getCount() == 0) return;
            stopped.countDown();
            if (!resume.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("Missing trial release");
        }

        String snapshot() {
            boolean captured = book.count("capture") > 0;
            boolean authorized = book.count("authorize") > 0;
            if (authorized && fault == Fault.HIDE_ONCE && hidden.getAndIncrement() == 0) authorized = false;
            boolean voided = book.count("void") > 0;
            String resources = "";
            if (captured) {
                resources = ",\"payments\":{\"captures\":[{\"id\":\"" + capture()
                        + "\",\"status\":\"COMPLETED\",\"amount\":" + AMOUNT + "}]}";
            } else if (authorized) {
                resources = ",\"payments\":{\"authorizations\":[{\"id\":\"" + authorization()
                        + "\",\"status\":\"" + (voided ? "VOIDED" : "CREATED") + "\"}]}";
            }
            String status = captured || authorized ? "COMPLETED" : approved ? "APPROVED" : "PAYER_ACTION_REQUIRED";
            return "{\"id\":\"" + order() + "\",\"status\":\"" + status
                    + "\",\"purchase_units\":[{\"amount\":" + AMOUNT + resources + "}]}";
        }
    }

    private final Map<String, Trial> orders = new ConcurrentHashMap<>();
    private final Map<String, Trial> authorizations = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Map<String, Object>> events = new ConcurrentLinkedQueue<>();
    private final AtomicInteger unexpected = new AtomicInteger();
    private volatile Trial seeding;

    Trial begin(int sequence, Fault fault) {
        Trial trial = new Trial(sequence, fault);
        if (orders.putIfAbsent(trial.order(), trial) != null) throw new IllegalArgumentException("Duplicate trial");
        authorizations.put(trial.authorization(), trial);
        seeding = trial;
        return trial;
    }

    int violations() { return unexpected.get(); }
    List<Map<String, Object>> events() { return List.copyOf(events); }

    void trace(int sequence, String role, String phase, long start, long end, int status) {
        events.add(Map.of("sample", sequence, "role", role, "phase", phase, "startNs", start,
                "endNs", end, "status", status));
    }

    @Override
    public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
        long start = System.nanoTime();
        String path = request.getPath();
        boolean post = "POST".equals(request.getMethod());
        Trial trial = seeding;
        String operation = "unknown";
        int status = 500;
        try {
            MockResponse reply;
            if (post && "/v1/oauth2/token".equals(path)) {
                operation = "oauth";
                reply = json("{\"access_token\":\"local\",\"token_type\":\"Bearer\",\"expires_in\":3600}");
            } else if ("GET".equals(request.getMethod()) && path != null
                    && path.matches("/api/StatisticSearch/local/json/kr/1/10/731Y001/D/[0-9]{8}/[0-9]{8}/0000001/")) {
                operation = "fx";
                String date = LocalDate.now(ZoneId.of("Asia/Seoul")).format(DateTimeFormatter.BASIC_ISO_DATE);
                reply = json("{\"StatisticSearch\":{\"row\":[{\"TIME\":\"" + date + "\",\"DATA_VALUE\":\"1332.4\"}]}}");
            } else if (post && ORDERS.equals(path)) {
                operation = "create-order";
                reply = create(trial, request);
            } else if (path != null && path.startsWith(ORDERS + "/")) {
                String[] parts = path.substring(ORDERS.length() + 1).split("/", -1);
                trial = orders.get(parts[0]);
                if (trial == null) return invalid();
                if (parts.length == 1 && "GET".equals(request.getMethod())) {
                    operation = "lookup";
                    trial.book.received(operation);
                    String snapshot = trial.snapshot();
                    trial.hold(Fault.BEFORE_AUTHORIZE);
                    reply = json(snapshot);
                } else if (post && parts.length == 2 && "authorize".equals(parts[1])) {
                    operation = "authorize";
                    reply = authorize(trial, request);
                } else return invalid();
            } else if (post && path != null && path.startsWith(AUTHORIZATIONS)) {
                String[] parts = path.substring(AUTHORIZATIONS.length()).split("/", -1);
                trial = authorizations.get(parts[0]);
                if (trial == null || parts.length != 2 || !Set.of("capture", "void").contains(parts[1])) return invalid();
                operation = parts[1];
                trial.book.received(operation);
                String payload = request.getBody().clone().readUtf8();
                if (trial.book.count("authorize") != 1 || !trial.book.apply(operation, trial.key(operation),
                        request.getHeader("PayPal-Request-Id"), payload)) return invalid();
                if ("void".equals(operation)) {
                    reply = new MockResponse().setResponseCode(204);
                } else {
                    if (!validAmount(JSON.readTree(payload).path("amount"))) return invalid();
                    Thread.sleep(CAPTURE_MS);
                    reply = json("{\"id\":\"" + trial.capture() + "\",\"status\":\"COMPLETED\",\"amount\":" + AMOUNT + "}");
                }
            } else return invalid();
            status = reply.getSocketPolicy() == SocketPolicy.DISCONNECT_AFTER_REQUEST ? 0 : 200;
            return reply;
        } catch (RuntimeException invalidRequest) {
            return invalid();
        } finally {
            long end = System.nanoTime();
            if (trial != null && operation.equals("authorize")) trial.firstAuthorizeEnd.accumulateAndGet(end, Math::min);
            trace(trial == null ? -1 : trial.sequence, "fixture", operation, start, end, status);
        }
    }

    private MockResponse create(Trial trial, RecordedRequest request) {
        if (trial == null || trial.approved) return invalid();
        trial.book.received("create-order");
        String body = request.getBody().clone().readUtf8();
        JsonNode unit = JSON.readTree(body).path("purchase_units").path(0);
        if (!validAmount(unit.path("amount"))) return invalid();
        trial.owner = UUID.fromString(unit.path("reference_id").asString());
        trial.createKey = request.getHeader("PayPal-Request-Id");
        if (!trial.book.apply("create-order", trial.createKey, trial.createKey, body)) return invalid();
        return json("{\"id\":\"" + trial.order() + "\",\"status\":\"PAYER_ACTION_REQUIRED\","
                + "\"links\":[{\"rel\":\"payer-action\",\"href\":\"http://127.0.0.1/approve/" + trial.order() + "\"}]}");
    }

    private MockResponse authorize(Trial trial, RecordedRequest request) throws InterruptedException {
        trial.book.received("authorize");
        Thread.sleep(AUTHORIZE_MS);
        if (!trial.approved || !trial.book.apply("authorize", trial.key("authorize"),
                request.getHeader("PayPal-Request-Id"), request.getBody().clone().readUtf8())) return invalid();
        trial.hold(Fault.AFTER_AUTHORIZE);
        if ((trial.fault == Fault.DISCONNECT || trial.fault == Fault.HIDE_ONCE)
                && trial.book.calls("authorize") == 1) {
            return new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST);
        }
        return json("{\"id\":\"" + trial.authorization() + "\",\"status\":\"CREATED\"}");
    }

    private static boolean validAmount(JsonNode amount) {
        return "USD".equals(amount.path("currency_code").asString())
                && "12.91".equals(amount.path("value").asString());
    }

    private MockResponse invalid() {
        unexpected.incrementAndGet();
        return new MockResponse().setResponseCode(422);
    }

    private static MockResponse json(String value) {
        return new MockResponse().setHeader("Content-Type", "application/json").setBody(value);
    }
}
