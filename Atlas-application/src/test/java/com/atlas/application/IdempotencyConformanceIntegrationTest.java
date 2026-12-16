package com.atlas.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.atlas.account.dto.request.AccountRequest;
import com.atlas.account.repository.AccountRepository;
import com.atlas.account.service.AccountService;
import com.atlas.admission.dto.request.AdmissionRequest;
import com.atlas.admission.service.AdmissionService;
import com.atlas.admission.service.CampaignService;
import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.inventory.service.InventoryService;
import com.atlas.order.dto.request.OrderRequest;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.dto.response.OrderViewResponse;
import com.atlas.order.service.CartCheckoutService;
import com.atlas.order.service.CartService;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.order.service.OrderFulfillmentService;
import com.atlas.order.service.OrderShipmentService;
import com.atlas.order.subscription.SubscriptionRows;
import com.atlas.payment.PayPalIntegrationTestSupport;
import com.atlas.settlement.dto.request.SettlementPostingRequest;
import com.atlas.settlement.service.SettlementService;
import com.atlas.support.SharedPostgresContainer;
import com.jayway.jsonpath.JsonPath;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Idempotency-Key 계약 차등 검증(EXP-185). 같은 시나리오 행렬(R1~R7)을 endpoint마다 구동하고 관측값을 한 줄씩 남긴다.
 *
 * <p>endpoint가 "하나의 계약"을 따르는지 보는 시험이라 시나리오 코드는 endpoint와 무관하고, endpoint별 차이는 {@link Spec}에
 * 담는다. 실제 JWT와 소유 검증 interceptor를 켠 채 PostgreSQL에서 돈다. PayPal은 기존 MockWebServer를 쓴다.
 */
@Testcontainers
@AutoConfigureMockMvc
@SpringBootTest
class IdempotencyConformanceIntegrationTest extends PayPalIntegrationTestSupport {
    private static final String PASSWORD = "long-enough-password-123";
    private static final String OPERATOR = "operator";
    private static final String OPERATOR_PASSWORD = "operator-password-at-least-32-chars-long";
    private static final String WEBHOOK_OPERATOR = "webhook-operator";
    private static final String RECOVERY_OPERATOR = "recovery-operator";
    private static final int CONCURRENCY = 16;
    private static final List<Integer> KEY_LENGTHS = List.of(128, 129, 221, 222, 256, 257, 1000);
    private static final AtomicInteger ORIGIN = new AtomicInteger();
    private static final AtomicInteger PERIODS = new AtomicInteger();

    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create()
            .withDatabaseName("atlas").withUsername("atlas").withPassword("atlas");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        registry.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
        // 부하 차단 계층과 커넥션 풀은 idempotency와 다른 변수다. 16-way 같은 key를 그대로 넣어
        // idempotency 동작만 보기 위해 둘을 키운다. 기본 구성에서 같은 부하가 어떻게 반감되는지는 EXP-185에 따로 적는다.
        registry.add("atlas.load-shedding.enabled", () -> "false");
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "32");
        // 구매자 보유 한도는 idempotency와 무관한 남용 방지다. 한 buyer가 시나리오마다 checkout을 여러 번 열 수 있게 푼다.
        registry.add("atlas.checkout-buyer-limit.open-checkouts", () -> "1000");
        registry.add("atlas.checkout-buyer-limit.reserved-units", () -> "100000");
        registry.add("atlas.checkout-buyer-limit.expired-hold-cooldown", () -> "PT0S");
        registry.add("atlas.checkout-buyer-limit.cancelled-hold-budget", () -> "PT0S");
        registry.add("atlas.checkout-buyer-limit.sku-hold-budget", () -> "PT0S");
        registry.add("atlas.subscription.strict-transitions", () -> "true");
        registry.add("atlas.subscription.billing.enabled", () -> "false");
        registry.add("atlas.payment.recovery.operator.enabled", () -> "true");
        registry.add("atlas.payment.recovery.operator.username", () -> RECOVERY_OPERATOR);
        registry.add("atlas.payment.recovery.operator.password", () -> OPERATOR_PASSWORD);
        registry.add("atlas.account.suspension.operator.enabled", () -> "true");
        registry.add("atlas.account.suspension.operator.username", () -> OPERATOR);
        registry.add("atlas.account.suspension.operator.password", () -> OPERATOR_PASSWORD);
        registry.add("atlas.payment.webhook-retry.operator.enabled", () -> "true");
        registry.add("atlas.payment.webhook-retry.operator.username", () -> WEBHOOK_OPERATOR);
        registry.add("atlas.payment.webhook-retry.operator.password", () -> OPERATOR_PASSWORD);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AccountRepository accounts;
    @Autowired private AccountService accountService;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private SellerService sellers;
    @Autowired private ProductService products;
    @Autowired private CartService carts;
    @Autowired private CartCheckoutService checkouts;
    @Autowired private CheckoutPaymentService checkoutPayments;
    @Autowired private OrderFulfillmentService fulfillments;
    @Autowired private OrderShipmentService shipments;
    @Autowired private InventoryService inventory;
    @Autowired private CampaignService campaigns;
    @Autowired private AdmissionService admission;
    @Autowired private SettlementService settlement;

    /** 한 계정과 그 계정의 buyer·seller. */
    private record Tenant(UUID accountId, String token, String buyerRef, UUID sellerId) { }

    /** 요청을 보내는 쪽. 사용자 JWT 또는 운영자 basic 인증. */
    private enum Auth { USER, OPERATOR, WEBHOOK_OPERATOR, RECOVERY_OPERATOR }

    /**
     * endpoint 하나를 한 자원에 묶은 것. {@code request}는 기준 요청, {@code changed}는 같은 key에 fact 하나만 바꾼 요청이다.
     * {@code requestAs}는 다른 tenant가 같은 자원에 같은 key로 보내는 요청(body로 신원을 받는 endpoint만 의미가 있다).
     */
    private record Spec(Function<String, MockHttpServletRequestBuilder> request,
            Function<String, MockHttpServletRequestBuilder> changed,
            BiFunction<Tenant, String, MockHttpServletRequestBuilder> requestAs,
            LongSupplier effects, long expectedEffects, int expectedForeignStatus, Runnable cure,
            Supplier<String> state) { }

    private record Endpoint(String name, Auth auth, boolean failable, BiFunction<Tenant, Boolean, Spec> make) { }

    private record Reply(int status, String body, String uri, String error) {
        String code() {
            try {
                return String.valueOf(JsonPath.<Object>read(body, "$.code"));
            } catch (RuntimeException ignored) {
                return "-";
            }
        }

        /** 응답에만 있는 식별자 값. 호출자가 요청에 실어 보낸 값은 아니다. */
        String identityValue() {
            String identity = identity();
            return identity.startsWith("body#") || "-".equals(identity) ? null
                    : identity.substring(identity.indexOf('=') + 1);
        }

        String identity() {
            for (String field : List.of("checkoutId", "refundId", "shipmentId", "returnId", "ticketId", "payoutId",
                    "eventId", "workflowId", "skuId", "buyerRef")) {
                try {
                    Object value = JsonPath.read(body, "$." + field);
                    return field + "=" + value;
                } catch (RuntimeException ignored) {
                    // 다음 후보
                }
            }
            return body == null || body.isBlank() ? "-" : "body#" + Integer.toHexString(body.hashCode());
        }
    }

    /** 계약 위반 수집기. 시나리오를 돌리며 위반을 모으고 마지막에 한 번에 단정한다. */
    private final List<String> violations = new CopyOnWriteArrayList<>();

    @Test
    void conformanceMatrix() {
        List<Endpoint> endpoints = endpoints();
        List<String> failures = new ArrayList<>();
        for (Endpoint endpoint : endpoints) {
            try {
                runEndpoint(endpoint);
            } catch (RuntimeException | AssertionError exception) {
                failures.add(endpoint.name() + ": " + exception);
                emit(endpoint, "HARNESS", "error=" + exception.getClass().getSimpleName() + ":" + exception.getMessage());
            }
        }
        assertThat(failures).as("하네스 구동 실패").isEmpty();
        assertThat(violations).as("EXP-185 계약 위반").isEmpty();
    }

    private void violate(Endpoint endpoint, String scenario, String detail) {
        violations.add(endpoint.name() + "/" + scenario + ": " + detail);
    }

    /** R8 DB가 실제로 가진 key 컬럼과 그 unique 범위. 문서의 인벤토리를 catalog에서 재집계. */
    @Test
    void schemaInventory() {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT c.table_name, c.column_name, c.character_maximum_length AS len,
                       (SELECT string_agg(pg_get_constraintdef(k.oid), ' | ' ORDER BY k.conname)
                          FROM pg_constraint k
                          WHERE k.conrelid = format('public.%I', c.table_name)::regclass AND k.contype IN ('u', 'p')
                            AND c.ordinal_position = ANY (k.conkey)) AS uniques,
                       (SELECT string_agg(indexdef, ' | ') FROM pg_indexes i
                          WHERE i.schemaname = 'public' AND i.tablename = c.table_name AND i.indexdef LIKE 'CREATE UNIQUE%'
                            AND i.indexdef LIKE '%' || c.column_name || '%'
                            AND i.indexname NOT IN (SELECT conname FROM pg_constraint)) AS unique_indexes
                FROM information_schema.columns c
                WHERE c.table_schema = 'public' AND (c.column_name LIKE '%idempotency_key%' OR c.column_name LIKE '%restock_key%'
                      OR c.column_name = 'checkout_key'
                      OR (c.table_name = 'subscription_invoice_attempt' AND c.column_name = 'request_key'))
                ORDER BY c.table_name, c.column_name
                """);
        for (var row : rows) {
            System.out.println("IDEM-SCHEMA|" + row.get("table_name") + "|" + row.get("column_name") + "|len=" + row.get("len")
                    + "|" + row.get("uniques") + "|" + row.get("unique_indexes"));
        }
        assertThat(rows).isNotEmpty();
    }

    private void runEndpoint(Endpoint endpoint) {
        Tenant owner = tenant();
        Tenant other = tenant();
        r1r2(endpoint, owner);
        r3(endpoint, owner);
        if (endpoint.failable()) r4(endpoint, owner);
        r5(endpoint, owner, other);
        r6(endpoint, owner);
        r7(endpoint, owner);
    }

    /** R1 순차 replay 3회, R2 같은 key에 fact 하나 변경. */
    private void r1r2(Endpoint endpoint, Tenant owner) {
        Spec spec = endpoint.make().apply(owner, false);
        String key = key();
        long before = spec.effects().getAsLong();
        List<Reply> replies = new ArrayList<>();
        for (int i = 0; i < 3; i++) replies.add(send(endpoint, owner, spec.request().apply(key)));
        long created = spec.effects().getAsLong() - before;
        emit(endpoint, "R1", "status=" + statuses(replies) + " identity=" + identities(replies) + " effects=" + created
                + state(spec));
        // R1: 순차 replay는 같은 결과를 돌려주고 side effect를 한 번만 만든다.
        if (created != spec.expectedEffects()) violate(endpoint, "R1", "effects=" + created + " (기대 " + spec.expectedEffects() + ")");
        if (replies.stream().anyMatch(reply -> reply.status() / 100 != 2)) {
            violate(endpoint, "R1", "status=" + statuses(replies) + " (전부 2xx 기대)");
        }
        if (!"same".equals(identities(replies))) violate(endpoint, "R1", "identity differs across replay");
        if (spec.changed() != null) {
            long beforeChanged = spec.effects().getAsLong();
            Reply changed = send(endpoint, owner, spec.changed().apply(key));
            long changedEffects = spec.effects().getAsLong() - beforeChanged;
            emit(endpoint, "R2", "status=" + changed.status() + " code=" + changed.code()
                    + " effects=" + changedEffects + state(spec));
            // R2: 같은 key에 다른 fact는 첫 결과를 돌려주지 않고 409로 거절하며 side effect 0.
            if (changed.status() != 409) violate(endpoint, "R2", "status=" + changed.status() + " (409 기대)");
            if (!"CONFLICT".equals(changed.code())) violate(endpoint, "R2", "code=" + changed.code());
            if (changedEffects != 0) violate(endpoint, "R2", "effects=" + changedEffects + " (기대 0)");
        } else {
            emit(endpoint, "R2", "n/a");
        }
    }

    /** R3 같은 key·같은 본문 16-way 동시. */
    private void r3(Endpoint endpoint, Tenant owner) {
        Spec spec = endpoint.make().apply(owner, false);
        String key = key();
        long before = spec.effects().getAsLong();
        List<Reply> replies = concurrently(CONCURRENCY, () -> send(endpoint, owner, spec.request().apply(key)));
        long created = spec.effects().getAsLong() - before;
        long successfulIdentities = replies.stream()
                .filter(reply -> reply.status() / 100 == 2).map(Reply::identity).distinct().count();
        emit(endpoint, "R3", "status=" + histogram(replies) + " identities=" + successfulIdentities
                + " effects=" + created);
        // R3: 동시 같은 key의 side effect는 정확히 1이고, 패자는 5xx가 아니라 재생 결과를 받는다.
        if (created != spec.expectedEffects()) violate(endpoint, "R3", "effects=" + created + " (기대 " + spec.expectedEffects() + ")");
        if (replies.stream().anyMatch(reply -> reply.status() >= 500)) {
            violate(endpoint, "R3", "5xx=" + histogram(replies));
        }
        if (successfulIdentities > 1) violate(endpoint, "R3", "distinct identities=" + successfulIdentities);
    }

    /** R4 첫 시도 거절 → 조건 해소 → 같은 key 재시도. */
    private void r4(Endpoint endpoint, Tenant owner) {
        Spec spec = endpoint.make().apply(owner, true);
        String key = key();
        long before = spec.effects().getAsLong();
        Reply first = send(endpoint, owner, spec.request().apply(key));
        long afterFirst = spec.effects().getAsLong() - before;
        spec.cure().run();
        Reply retry = send(endpoint, owner, spec.request().apply(key));
        long afterRetry = spec.effects().getAsLong() - before;
        emit(endpoint, "R4", "first=" + first.status() + "/" + first.code() + " effectsAfterFirst=" + afterFirst
                + " retry=" + retry.status() + "/" + retry.code() + " effectsAfterRetry=" + afterRetry);
    }

    /** R5 다른 tenant가 같은 key를 쓴다: 남의 자원, 자기 자원, 같은 자원 선점. */
    private void r5(Endpoint endpoint, Tenant owner, Tenant other) {
        Spec own = endpoint.make().apply(owner, false);
        String key = key();
        Reply first = send(endpoint, owner, own.request().apply(key));
        if (first.status() / 100 != 2) {
            emit(endpoint, "R5", "skipped: first=" + first.status());
            return;
        }
        if (endpoint.auth() != Auth.USER) {
            // 운영자 인증은 tenant가 아니라 운영자 한 명이므로 "다른 tenant"가 없다. key가 자원 범위인지만 본다.
            Spec theirs = endpoint.make().apply(other, false);
            Reply independent = send(endpoint, other, theirs.request().apply(key));
            emit(endpoint, "R5", "ownerFirst=" + first.status() + " tenant=n/a(operator) otherResourceSameKey="
                    + independent.status() + "/" + independent.code());
            return;
        }
        Reply foreign = send(endpoint, other, asActor(own).apply(other, key));
        // 호출자가 이미 경로에 넣은 값은 403 본문에 다시 나와도 유출이 아니다(ProblemDetail instance 등).
        String secret = first.identityValue();
        boolean leaked = secret != null && foreign.body() != null && !foreign.uri().contains(secret)
                && foreign.body().contains(secret);
        Spec theirs = endpoint.make().apply(other, false);
        Reply independent = send(endpoint, other, theirs.request().apply(key));
        // 선점: other가 새 key를 같은 자원에 먼저 쓰고, 그 뒤 owner가 같은 key를 쓴다.
        String squat = key();
        Spec shared = endpoint.make().apply(owner, false);
        Reply squatter = send(endpoint, other, asActor(shared).apply(other, squat));
        Reply victim = send(endpoint, owner, shared.request().apply(squat));
        emit(endpoint, "R5", "ownerFirst=" + first.status() + " foreignOnOwners=" + foreign.status() + "/"
                + foreign.code() + " leaked=" + leaked + " foreignOwnResource=" + independent.status() + "/"
                + independent.code() + " squatter=" + squatter.status() + " victimAfterSquat=" + victim.status()
                + "/" + victim.code());
        // R5: 남의 자원 경로에 같은 key를 쓰면 소유 검증이 먼저 거절하고, 응답에 내부 식별자를 남기지 않는다.
        if (foreign.status() != own.expectedForeignStatus()) {
            violate(endpoint, "R5", "foreign status=" + foreign.status() + " (기대 " + own.expectedForeignStatus() + ")");
        }
        if (leaked) violate(endpoint, "R5", "foreign response echoes an internal identifier");
    }

    private static String state(Spec spec) {
        return spec.state() == null ? "" : " state=" + spec.state().get();
    }

    private static BiFunction<Tenant, String, MockHttpServletRequestBuilder> asActor(Spec spec) {
        return spec.requestAs() != null ? spec.requestAs() : (actor, key) -> spec.request().apply(key);
    }

    /** R6 key 길이 경계와 header 누락. 자원마다 새로 만들어 길이만 다르게 한다. */
    private void r6(Endpoint endpoint, Tenant owner) {
        StringBuilder accepted = new StringBuilder();
        StringBuilder rejected = new StringBuilder();
        for (int length : KEY_LENGTHS) {
            Spec spec = endpoint.make().apply(owner, false);
            Reply reply = send(endpoint, owner, spec.request().apply("k".repeat(length)));
            (reply.status() / 100 == 2 ? accepted : rejected).append(length).append(':').append(reply.status())
                    .append('/').append(reply.code()).append(' ');
        }
        Spec spec = endpoint.make().apply(owner, false);
        Reply blank = send(endpoint, owner, spec.request().apply(" "));
        Reply missing = send(endpoint, owner, spec.request().apply("MISSING"));
        emit(endpoint, "R6", "accepted=[" + accepted.toString().trim() + "] rejected=[" + rejected.toString().trim()
                + "] blank=" + blank.status() + "/" + blank.code() + " missing=" + missing.status() + "/"
                + missing.code());
        // R6: 길이 초과는 4xx여야 한다. DB 컬럼 초과가 5xx로 새면 클라이언트 오류가 서버 오류로 보고된다.
        if (rejected.indexOf(":5") >= 0) violate(endpoint, "R6", "5xx on over-long key: " + rejected);
        if (blank.status() != 400) violate(endpoint, "R6", "blank key status=" + blank.status() + " (400 기대)");
        if (missing.status() != 400) violate(endpoint, "R6", "missing key status=" + missing.status() + " (400 기대)");
    }

    /** R7 같은 tenant가 같은 key를 같은 endpoint의 다른 자원에 쓴다. */
    private void r7(Endpoint endpoint, Tenant owner) {
        Spec first = endpoint.make().apply(owner, false);
        String key = key();
        Reply one = send(endpoint, owner, first.request().apply(key));
        // 같은 buyer cart를 쓰는 endpoint가 있으므로 두 번째 자원은 첫 요청을 보낸 뒤에 만든다.
        Spec second = endpoint.make().apply(owner, false);
        long before = second.effects().getAsLong();
        Reply two = send(endpoint, owner, second.request().apply(key));
        emit(endpoint, "R7", "first=" + one.status() + " second=" + two.status() + "/" + two.code()
                + " secondEffects=" + (second.effects().getAsLong() - before)
                + " sameIdentity=" + one.identity().equals(two.identity()));
    }

    // ------------------------------------------------------------------ endpoint 목록

    private List<Endpoint> endpoints() {
        List<Endpoint> list = new ArrayList<>();
        list.add(new Endpoint("cart-checkout", Auth.USER, true, this::cartCheckout));
        list.add(new Endpoint("checkout-cancel", Auth.USER, false, this::checkoutCancel));
        list.add(new Endpoint("order-refund", Auth.USER, true, this::orderRefund));
        list.add(new Endpoint("order-return", Auth.USER, true, this::orderReturn));
        list.add(new Endpoint("order-shipment", Auth.USER, true, this::orderShipment));
        list.add(new Endpoint("order-reorder", Auth.USER, true, this::orderReorder));
        list.add(new Endpoint("campaign-join", Auth.USER, true, this::campaignJoin));
        list.add(new Endpoint("hot-sku-join", Auth.USER, false, this::hotSkuJoin));
        list.add(new Endpoint("capacity-adjustment", Auth.USER, true, this::capacityAdjustment));
        list.add(new Endpoint("seller-payout-request", Auth.USER, true, this::payoutRequest));
        list.add(new Endpoint("account-suspension", Auth.OPERATOR, false, this::accountSuspension));
        list.add(new Endpoint("webhook-requeue", Auth.WEBHOOK_OPERATOR, false, this::webhookRequeue));
        list.add(new Endpoint("subscription-paid", Auth.RECOVERY_OPERATOR, false,
                (tenant, broken) -> invoiceResult(tenant, true)));
        list.add(new Endpoint("subscription-failed", Auth.RECOVERY_OPERATOR, false,
                (tenant, broken) -> invoiceResult(tenant, false)));
        return list;
    }

    private Spec cartCheckout(Tenant tenant, boolean broken) {
        String skuId = sku(tenant.sellerId(), 100, 50);
        carts.clearItems(tenant.buyerRef());
        if (!broken) carts.setItemQuantity(tenant.sellerId(), tenant.buyerRef(), skuId, 1);
        String path = "/api/buyers/" + tenant.buyerRef() + "/cart/checkout";
        return new Spec(
                key -> withKey(post(path), key).contentType(MediaType.APPLICATION_JSON).content("{}"),
                key -> withKey(post(path), key).header("X-Atlas-Queue-Ticket", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"),
                null,
                () -> count("SELECT count(*) FROM buyer_checkout WHERE buyer_ref = ?", tenant.buyerRef()),
                1, 403,
                () -> carts.setItemQuantity(tenant.sellerId(), tenant.buyerRef(), skuId, 1),
                null);
    }

    private Spec checkoutCancel(Tenant tenant, boolean broken) {
        Placed placed = place(tenant, 2, 5, 100);
        return new Spec(
                key -> withKey(post("/api/checkouts/{id}/cancel", placed.checkoutId()), key),
                null, null,
                // 이 endpoint의 side effect는 취소 1회가 푸는 예약 수량이다(2수량 예약 → 2단위 방출).
                () -> inventory.find(tenant.sellerId(), placed.skuId()).available() - 3,
                2, 403,
                () -> { },
                null);
    }

    private Spec orderRefund(Tenant tenant, boolean broken) {
        Placed placed = pay(place(tenant, 3, 5, 100));
        String path = "/api/sellers/" + tenant.sellerId() + "/orders/" + placed.orderId() + "/refund-records";
        if (broken) queueRefundStatus("FAILED");
        return new Spec(
                key -> withKey(post(path), key).contentType(MediaType.APPLICATION_JSON)
                        .content(refundBody(placed.orderItemId(), 1)),
                key -> withKey(post(path), key).contentType(MediaType.APPLICATION_JSON)
                        .content(refundBody(placed.orderItemId(), 2)),
                null,
                () -> count("SELECT count(*) FROM order_refund_request WHERE order_id = ?", placed.orderId()),
                1, 403,
                () -> { },
                null);
    }

    private Spec orderReturn(Tenant tenant, boolean broken) {
        Placed placed = pay(place(tenant, 3, 5, 100));
        UUID shipmentId = null;
        if (!broken) shipmentId = deliver(tenant, placed);
        UUID shipment = shipmentId;
        String path = "/api/buyers/" + tenant.buyerRef() + "/orders/" + placed.orderId() + "/returns";
        Runnable cure = () -> {
            if (broken) deliver(tenant, placed);
        };
        return new Spec(
                key -> withKey(post(path), key).contentType(MediaType.APPLICATION_JSON)
                        .content(returnBody(placed.orderItemId(), 1, shipment == null ? latestShipment(placed) : shipment)),
                key -> withKey(post(path), key).contentType(MediaType.APPLICATION_JSON)
                        .content(returnBody(placed.orderItemId(), 2, shipment == null ? latestShipment(placed) : shipment)),
                null,
                () -> count("SELECT count(*) FROM order_return WHERE order_id = ?", placed.orderId()),
                1, 403, cure,
                null);
    }

    private Spec orderShipment(Tenant tenant, boolean broken) {
        Placed placed = pay(place(tenant, 3, 5, 100));
        if (!broken) fulfillments.start(tenant.sellerId(), placed.orderId());
        String path = "/api/sellers/" + tenant.sellerId() + "/orders/" + placed.orderId() + "/shipments";
        return new Spec(
                key -> withKey(post(path), key).contentType(MediaType.APPLICATION_JSON)
                        .content(shipmentBody(placed.orderItemId(), 1)),
                key -> withKey(post(path), key).contentType(MediaType.APPLICATION_JSON)
                        .content(shipmentBody(placed.orderItemId(), 2)),
                null,
                () -> count("SELECT count(*) FROM order_shipment WHERE order_id = ?", placed.orderId()),
                1, 403,
                () -> {
                    if (broken) fulfillments.start(tenant.sellerId(), placed.orderId());
                },
                null);
    }

    private Spec orderReorder(Tenant tenant, boolean broken) {
        Placed placed = place(tenant, 1, 50, 100);
        if (!broken) pay(placed);
        String path = "/api/orders/" + placed.orderId() + "/reorder";
        return new Spec(
                key -> withKey(post(path), key).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"confirmExistingCartMerge\":false}"),
                key -> withKey(post(path), key).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"confirmExistingCartMerge\":true}"),
                null,
                // 합산은 멱등이 아니므로 cart 수량이 곧 side effect다.
                () -> count("SELECT COALESCE(sum(quantity), 0) FROM shopping_cart_item WHERE sku_id = ?", placed.skuId()),
                1, 403,
                () -> {
                    if (broken) pay(placed);
                },
                null);
    }

    private Spec campaignJoin(Tenant tenant, boolean broken) {
        String skuId = sku(tenant.sellerId(), 100, 5);
        admission.configureSellerSkuPolicy(new AdmissionRequest.ConfigureSellerSkuPolicy(tenant.sellerId(), skuId, 50));
        var campaign = campaigns.create(new AdmissionRequest.CreateCampaign(tenant.sellerId(), skuId,
                Duration.ofMinutes(5)));
        if (!broken) campaigns.open(campaign.campaignId());
        String path = "/api/campaigns/" + campaign.campaignId() + "/tickets";
        BiFunction<Tenant, String, MockHttpServletRequestBuilder> as = (actor, key) -> withKey(post(path), key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"skuId\":\"" + skuId + "\",\"buyerRef\":\"" + actor.buyerRef() + "\"}");
        return new Spec(
                key -> as.apply(tenant, key),
                key -> withKey(post(path), key).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"skuId\":\"" + skuId + "-other\",\"buyerRef\":\"" + tenant.buyerRef() + "\"}"),
                as,
                () -> count("SELECT count(*) FROM admission_ticket WHERE campaign_id = ?", campaign.campaignId()),
                1, 409,
                () -> {
                    if (broken) campaigns.open(campaign.campaignId());
                },
                null);
    }

    private Spec hotSkuJoin(Tenant tenant, boolean broken) {
        String skuId = sku(tenant.sellerId(), 100, 5);
        admission.configureSellerSkuPolicy(new AdmissionRequest.ConfigureSellerSkuPolicy(tenant.sellerId(), skuId, 50));
        admission.markHotSku(tenant.sellerId(), skuId, true);
        String path = "/api/skus/" + tenant.sellerId() + "/" + skuId + "/queue-tickets";
        BiFunction<Tenant, String, MockHttpServletRequestBuilder> as = (actor, key) -> withKey(post(path), key)
                .contentType(MediaType.APPLICATION_JSON).content("{\"buyerRef\":\"" + actor.buyerRef() + "\"}");
        return new Spec(
                key -> as.apply(tenant, key), null, as,
                () -> count("SELECT count(*) FROM admission_ticket WHERE seller_id = ? AND sku_id = ?",
                        tenant.sellerId(), skuId),
                1, 409,
                () -> { },
                null);
    }

    private Spec capacityAdjustment(Tenant tenant, boolean broken) {
        String skuId = sku(tenant.sellerId(), 100, 5);
        String path = "/api/sellers/" + tenant.sellerId() + "/inventory/" + skuId + "/capacity-adjustments";
        int[] delta = {broken ? -1000 : 1};
        return new Spec(
                key -> withKey(post(path), key).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"delta\":" + delta[0] + ",\"reason\":\"idempotency harness\"}"),
                key -> withKey(post(path), key).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"delta\":2,\"reason\":\"idempotency harness\"}"),
                null,
                () -> inventory.find(tenant.sellerId(), skuId).available() - 5,
                1, 403,
                () -> delta[0] = 1,
                null);
    }

    private Spec payoutRequest(Tenant tenant, boolean broken) {
        if (!broken) {
            settlement.recordCapture(new SettlementPostingRequest.Capture(
                    UUID.randomUUID(), UUID.randomUUID(), tenant.sellerId(), 10_000));
        }
        // 같은 기간 요청은 key와 무관하게 기존 지급을 돌려주므로 호출마다 기간을 달리한다.
        Instant start = Instant.now().minus(3 + PERIODS.incrementAndGet(), ChronoUnit.DAYS)
                .truncatedTo(ChronoUnit.SECONDS);
        Instant end = start.plus(1, ChronoUnit.DAYS);
        String path = "/api/sellers/" + tenant.sellerId() + "/payouts";
        return new Spec(
                key -> withKey(post(path), key).param("periodStart", start.toString()).param("periodEnd", end.toString()),
                key -> withKey(post(path), key).param("periodStart", start.plus(1, ChronoUnit.DAYS).toString())
                        .param("periodEnd", end.plus(2, ChronoUnit.DAYS).toString()),
                null,
                () -> count("SELECT count(*) FROM settlement_payout WHERE seller_id = ?", tenant.sellerId()),
                1, 403,
                () -> {
                    if (broken) settlement.recordCapture(new SettlementPostingRequest.Capture(
                            UUID.randomUUID(), UUID.randomUUID(), tenant.sellerId(), 10_000));
                },
                null);
    }

    private Spec accountSuspension(Tenant tenant, boolean broken) {
        UUID target = newAccount().accountId();
        String path = "/api/internal/accounts/" + target + "/suspension";
        return new Spec(
                key -> withKey(post(path), key).contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"harness\"}"),
                key -> withKey(delete(path), key).contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"harness\"}"),
                null,
                () -> count("SELECT count(*) FROM account_suspension_action WHERE account_id = ?", target),
                1, 409,
                () -> { },
                () -> jdbc.queryForObject("SELECT status FROM user_account WHERE account_id = ?", String.class, target));
    }

    private Spec invoiceResult(Tenant tenant, boolean paid) {
        UUID invoice = SubscriptionRows.openInvoice(jdbc, tenant.buyerRef());
        String path = "/api/internal/payment/recovery/subscription-invoices/" + invoice;
        Function<String, MockHttpServletRequestBuilder> success = key -> withKey(post(path + "/paid"), key);
        Function<String, MockHttpServletRequestBuilder> failure = key -> withKey(post(path + "/failed"), key)
                .contentType(MediaType.APPLICATION_JSON).content("{\"failureCode\":\"DECLINED\"}");
        return new Spec(paid ? success : failure, paid ? failure : success, null,
                () -> count("SELECT count(*) FROM subscription_invoice_attempt WHERE invoice_id = ?", invoice),
                1, 409, () -> { }, null);
    }

    private Spec webhookRequeue(Tenant tenant, boolean broken) {
        String eventId = "evt-" + UUID.randomUUID();
        jdbc.update("""
                INSERT INTO paypal_webhook_retry
                    (event_id, event_type, attempt_count, state, next_attempt_at, created_at, finished_at)
                VALUES (?, 'TEST.EVENT', 5, 'EXHAUSTED', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """, eventId);
        String path = "/api/internal/payment/paypal/webhook-retries/" + eventId + "/requeue";
        return new Spec(
                key -> withKey(post(path), key).contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"harness\"}"),
                key -> withKey(post(path), key).contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"other\"}"),
                null,
                () -> count("SELECT count(*) FROM paypal_webhook_retry_operator_audit WHERE event_id = ?", eventId),
                1, 409,
                () -> { },
                null);
    }

    // ------------------------------------------------------------------ fixture

    private record Placed(UUID checkoutId, UUID orderId, UUID orderItemId, String skuId) { }

    private Placed place(Tenant tenant, int quantity, int stock, long price) {
        String skuId = sku(tenant.sellerId(), price, stock);
        carts.clearItems(tenant.buyerRef());
        carts.setItemQuantity(tenant.sellerId(), tenant.buyerRef(), skuId, quantity);
        CheckoutResponse checkout = checkouts.checkout(tenant.buyerRef(), "idem-setup-" + UUID.randomUUID());
        OrderViewResponse.Order order = checkout.orders().get(0);
        UUID itemId = jdbc.queryForObject("SELECT order_item_id FROM order_item WHERE order_id = ?",
                UUID.class, order.orderId());
        return new Placed(checkout.checkoutId(), order.orderId(), itemId, skuId);
    }

    private Placed pay(Placed placed) {
        CheckoutResponse pending = checkoutPayments.submit(placed.checkoutId());
        checkoutPayments.completeApproval(placed.checkoutId(), approvalToken(pending.paymentApprovalUrl()));
        return placed;
    }

    private UUID deliver(Tenant tenant, Placed placed) {
        fulfillments.start(tenant.sellerId(), placed.orderId());
        var shipment = shipments.create(new OrderRequest.Shipment(tenant.sellerId(), placed.orderId(),
                "idem-ship-" + UUID.randomUUID(), null, null,
                List.of(new OrderRequest.Shipment.Item(placed.orderItemId(), 3))));
        shipments.deliver(tenant.sellerId(), placed.orderId(), shipment.shipmentId());
        return shipment.shipmentId();
    }

    private UUID latestShipment(Placed placed) {
        List<UUID> found = jdbc.queryForList("SELECT shipment_id FROM order_shipment WHERE order_id = ? LIMIT 1",
                UUID.class, placed.orderId());
        return found.isEmpty() ? UUID.randomUUID() : found.getFirst();
    }

    private String sku(UUID sellerId, long price, int stock) {
        var product = products.createProduct(sellerId, new ProductRequest.CreateProduct("Idempotency product", null));
        String skuId = "idem-" + UUID.randomUUID();
        products.registerSku(sellerId, product.productId(), new ProductRequest.RegisterSellerSku(skuId, price, stock));
        return skuId;
    }

    private Tenant tenant() {
        Tenant account = newAccount();
        UUID sellerId = sellers.createSeller().sellerId();
        accountService.linkSeller(account.accountId(), sellerId);
        return new Tenant(account.accountId(), account.token(), account.buyerRef(), sellerId);
    }

    private Tenant newAccount() {
        String email = "idem-" + UUID.randomUUID() + "@example.com";
        UUID accountId = accounts.createAccount(email, passwordEncoder.encode(PASSWORD)).orElseThrow();
        accounts.createBuyer(accountId);
        accounts.verifyEmail(accountId, Instant.now());
        String token = accountService.login(new AccountRequest.Login(email, PASSWORD),
                "198.51.100." + (ORIGIN.incrementAndGet() % 250 + 1)).tokens().accessToken();
        return new Tenant(accountId, token, accountService.buyerRef(accountId), null);
    }

    // ------------------------------------------------------------------ 전송과 기록

    private MockHttpServletRequestBuilder withKey(MockHttpServletRequestBuilder builder, String key) {
        return "MISSING".equals(key) ? builder : builder.header("Idempotency-Key", key);
    }

    private Reply send(Endpoint endpoint, Tenant actor, MockHttpServletRequestBuilder builder) {
        try {
            switch (endpoint.auth()) {
                case USER -> builder.header("Authorization", "Bearer " + actor.token());
                case OPERATOR -> builder.with(httpBasic(OPERATOR, OPERATOR_PASSWORD));
                case WEBHOOK_OPERATOR -> builder.with(httpBasic(WEBHOOK_OPERATOR, OPERATOR_PASSWORD));
                case RECOVERY_OPERATOR -> builder.with(httpBasic(RECOVERY_OPERATOR, OPERATOR_PASSWORD));
            }
            MvcResult result = mockMvc.perform(builder).andReturn();
            return new Reply(result.getResponse().getStatus(), result.getResponse().getContentAsString(),
                    result.getRequest().getRequestURI(), null);
        } catch (Exception exception) {
            return new Reply(-1, "", "", exception.getClass().getSimpleName());
        }
    }

    private List<Reply> concurrently(int threads, Callable<Reply> task) {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        try {
            List<Future<Reply>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(30, TimeUnit.SECONDS);
                    return task.call();
                }));
            }
            List<Reply> replies = new ArrayList<>();
            for (Future<Reply> future : futures) replies.add(future.get(120, TimeUnit.SECONDS));
            return replies;
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        } finally {
            pool.shutdownNow();
        }
    }

    private long count(String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, Long.class, args);
        return value == null ? 0 : value;
    }

    private static String key() {
        return "idem-" + UUID.randomUUID();
    }

    private static String statuses(List<Reply> replies) {
        return replies.stream().map(reply -> String.valueOf(reply.status())).collect(Collectors.joining(","));
    }

    private static String identities(List<Reply> replies) {
        return replies.stream().map(Reply::identity).distinct().count() == 1 ? "same" : "differ";
    }

    private static String histogram(List<Reply> replies) {
        return replies.stream().collect(Collectors.groupingBy(
                reply -> reply.status() + "/" + reply.code(), TreeMap::new, Collectors.counting())).toString();
    }

    private static String refundBody(UUID itemId, int quantity) {
        return "{\"items\":[{\"orderItemId\":\"" + itemId + "\",\"quantity\":" + quantity + "}]}";
    }

    private static String returnBody(UUID itemId, int quantity, UUID shipmentId) {
        return "{\"items\":[{\"orderItemId\":\"" + itemId + "\",\"quantity\":" + quantity + ",\"shipmentId\":\""
                + shipmentId + "\"}]}";
    }

    private static String shipmentBody(UUID itemId, int quantity) {
        return "{\"items\":[{\"orderItemId\":\"" + itemId + "\",\"quantity\":" + quantity + "}]}";
    }

    private void emit(Endpoint endpoint, String scenario, String observation) {
        System.out.println("IDEM-MATRIX|" + endpoint.name() + "|" + scenario + "|" + observation);
    }
}
