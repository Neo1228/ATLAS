package com.atlas.crash;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import com.atlas.application.service.PayPalReconciliationScheduler;
import com.atlas.application.service.PaymentRecoveryScheduler;
import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.crash.CrashSwitch.Boundary;
import com.atlas.crash.CrashSwitch.Point;
import com.atlas.crash.CrashSwitch.Side;
import com.atlas.inventory.service.InventoryCapacityAdjustmentService;
import com.atlas.inventory.service.InventoryService;
import com.atlas.order.dto.request.OrderRequest;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.exception.OrderException;
import com.atlas.order.model.BuyerCheckoutState;
import com.atlas.order.service.CartCheckoutService;
import com.atlas.order.service.CartService;
import com.atlas.order.service.CheckoutFinalizationService;
import com.atlas.order.service.CheckoutPaymentProcessService;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.order.service.LocationReservationService;
import com.atlas.order.service.LocationRestockService;
import com.atlas.order.service.OrderPaymentProcessService;
import com.atlas.order.service.OrderRefundService;
import com.atlas.order.service.RefundPaymentProcessService;
import com.atlas.order.service.OrderService;
import com.atlas.payment.PayPalIntegrationTestSupport;
import com.atlas.payment.dto.response.PaymentResponse;
import com.atlas.payment.exception.PaymentException;
import com.atlas.payment.model.PaymentState;
import com.atlas.payment.service.PaymentRecoveryService;
import com.atlas.payment.service.PaymentService;
import com.atlas.support.AppendOnlyTestReset;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * checkout, 결제, 예약, 환불, 재입고 saga의 모든 durable 경계(DB commit, 외부 호출)에서 프로세스가 죽는 실행을
 * 재생하고, 실제 복구 worker를 동기 호출해 종료 상태와 불변식을 단정한다(EXP-186).
 *
 * <p>경계는 골든 실행이 코드에서 기계적으로 뽑는다. 각 경계의 앞과 뒤에서 {@link SimulatedCrash}를 던지고,
 * lease와 backoff 컬럼을 되감아 재시작을 흉내 낸 뒤 복구한다. 실제 PostgreSQL을 쓰고 PayPal과 location은
 * 프로토콜 수준 MockWebServer다.
 */
abstract class SagaCrashEnumerationBase extends PayPalIntegrationTestSupport {
    protected static final int LOCATION_POOL = 6_000;
    private static final UUID[] LOCATIONS = IntStream.range(0, LOCATION_POOL)
            .mapToObj(index -> new UUID(0x7200L, index)).toArray(UUID[]::new);
    private static final String SERVICE_TOKEN = "crash-enumeration-service-token-32bytes";
    protected static final StatefulLocationServer LOCATION = new StatefulLocationServer();
    private static final AtomicInteger NEXT_LOCATION = new AtomicInteger();
    private static final int MAX_ROUNDS = 15;
    private static final int MAX_REPLAYS = 3;
    private static final boolean DEBUG = System.getenv("ATLAS_CRASH_DEBUG") != null;
    private static final long CAMPAIGN_SEED = Long.parseLong(System.getenv().getOrDefault("ATLAS_CRASH_SEED", "20261210"));
    private static final int CAMPAIGN_PAIRS = Integer.parseInt(System.getenv().getOrDefault("ATLAS_CRASH_PAIRS", "2"));
    private static final int INITIAL_STOCK = 3;
    private static final String REWIND = "3 hours";
    private static final long UNIT_PRICE_WON = 17_200;

    /** 두 구체 시험 클래스가 같은 구성을 쓰도록 공통 속성을 등록한다. 재고 위치 모드는 각 클래스가 정한다. */
    protected static void commonProperties(DynamicPropertyRegistry properties, PostgreSQLContainer postgres,
            boolean remoteLocations) {
        properties.add("spring.datasource.url", postgres::getJdbcUrl);
        properties.add("spring.datasource.username", postgres::getUsername);
        properties.add("spring.datasource.password", postgres::getPassword);
        paypalTestProperties(properties);
        properties.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.payment.paypal.webhook-retry.worker.enabled", () -> "false");
        properties.add("atlas.payment.recovery.worker.enabled", () -> "false");
        // 대조 worker는 컨텍스트가 뜬 60초·90초 뒤 PayPal을 한 번씩 부른다. 그 호출이 I8의 provider 호출 집계에 섞이지 않게 끈다.
        properties.add("atlas.payment.paypal.reconciliation.worker.enabled", () -> "false");
        properties.add("atlas.payment.recovery.initial-delay", () -> "PT0S");
        properties.add("atlas.order-inventory-reservation.enabled", () -> String.valueOf(remoteLocations));
        if (remoteLocations) {
            properties.add("atlas.order-inventory-reservation.recovery.worker-enabled", () -> "false");
            properties.add("atlas.order-inventory-reservation.api-token", () -> SERVICE_TOKEN);
            properties.add("atlas.order-inventory-reservation.service-token", () -> SERVICE_TOKEN);
            properties.add("atlas.order-inventory-reservation.location-endpoints", () -> endpointConfiguration());
            properties.add("atlas.order-inventory-reservation.read-timeout", () -> "PT6S");
            properties.add("atlas.order-inventory-reservation.split-allocation-enabled", () -> "true");
        }
    }

    @Autowired private JdbcTemplate jdbc;
    @Autowired private CrashSwitch crash;
    @Autowired private SellerService sellers;
    @Autowired private ProductService products;
    @Autowired private CartService carts;
    @Autowired private InventoryService inventory;
    @Autowired private InventoryCapacityAdjustmentService adjustments;
    @Autowired private CartCheckoutService cartCheckouts;
    @Autowired private CheckoutPaymentService checkouts;
    @Autowired(required = false) private CheckoutFinalizationService finalizer;
    @Autowired(required = false) private LocationReservationService coordinator;
    @Autowired(required = false) private LocationRestockService restocks;
    @Autowired private OrderRefundService refunds;
    @Autowired private CheckoutPaymentProcessService checkoutProcesses;
    @Autowired private OrderPaymentProcessService orderProcesses;
    @Autowired private RefundPaymentProcessService refundProcesses;
    @Autowired private OrderService orders;
    @Autowired private PaymentService payments;
    @Autowired private PaymentRecoveryService recovery;
    /** 복구 경로와 무관한 PayPal 대조 worker. 이 하네스의 provider 호출 집계에 섞이면 안 되므로 컨텍스트에 없어야 한다. */
    @Autowired private ObjectProvider<PayPalReconciliationScheduler> backgroundReconciliation;

    private PaymentRecoveryScheduler worker;

    /** 이 구성(로컬 재고 또는 원격 location)에서 열거할 시나리오. */
    protected abstract List<Scenario> scenarios();

    @BeforeEach
    void freshRecoveryWorker() {
        requireBuyerApproval();
        worker = new PaymentRecoveryScheduler(recovery, payments, orders, checkouts, refunds,
                new SimpleMeterRegistry(), 10, Duration.ofSeconds(60), 50, 8, Duration.ofHours(24),
                Duration.ofSeconds(1), Duration.ofMinutes(15));
    }

    protected enum Kind { PAY, CANCEL, CANCEL_AFTER_APPROVAL, REFUND }

    /**
     * 시나리오. {@code locations}는 재고를 나눠 가진 원격 location 수(0이면 로컬 재고), {@code quantity}는 구매 수량이다.
     * {@code claimRejected}는 location이 claim을 만료로 거절하는 구성이다.
     */
    protected enum Scenario {
        PAY_LOCAL(Kind.PAY, 0, 1, false), PAY_REMOTE(Kind.PAY, 1, 1, false), PAY_SPLIT(Kind.PAY, 2, 2, false),
        PAY_CLAIM_REJECTED(Kind.PAY, 1, 1, true),
        CANCEL_LOCAL(Kind.CANCEL, 0, 1, false), CANCEL_REMOTE(Kind.CANCEL, 1, 1, false),
        CANCEL_AFTER_APPROVAL_LOCAL(Kind.CANCEL_AFTER_APPROVAL, 0, 1, false),
        CANCEL_AFTER_APPROVAL_REMOTE(Kind.CANCEL_AFTER_APPROVAL, 1, 1, false),
        REFUND_LOCAL(Kind.REFUND, 0, 1, false), REFUND_REMOTE(Kind.REFUND, 1, 1, false),
        REFUND_SPLIT(Kind.REFUND, 2, 2, false);

        final Kind kind;
        final int locations;
        final int quantity;
        final boolean claimRejected;
        final boolean remote;

        Scenario(Kind kind, int locations, int quantity, boolean claimRejected) {
            this.kind = kind;
            this.locations = locations;
            this.quantity = quantity;
            this.claimRejected = claimRejected;
            this.remote = locations > 0;
        }
    }

    /** V1은 구매자가 돌아오지 않는 경우(worker만), V2는 구매자가 같은 요청을 다시 보내는 경우다. */
    protected enum Variant { V1_WORKERS_ONLY, V2_BUYER_RETRIES }

    protected static final class Run {
        final Scenario scenario;
        final String buyer = "crash-buyer-" + UUID.randomUUID();
        final String checkoutKey = "crash-checkout-" + UUID.randomUUID();
        final String cancelKey = "crash-cancel-" + UUID.randomUUID();
        final String refundKey = "crash-refund-" + UUID.randomUUID();
        UUID sellerId;
        String sku;
        List<UUID> locationIds = new ArrayList<>();
        UUID checkoutId;
        UUID orderId;
        UUID orderItemId;
        int locationHistoryFrom;
        int replays;
        Map<String, Integer> providerCallsBefore;
        int refundIdsBefore;

        Run(Scenario scenario) {
            this.scenario = scenario;
        }
    }

    /** 한 지점의 실행 결과. */
    private record Result(Scenario scenario, Variant variant, Point first, String firstLabel, boolean firstFired,
            Point second, boolean secondFired, int rounds, int replays, int recoveryBoundaries, long millis,
            List<String> violations) {
        boolean ok() {
            return violations.isEmpty();
        }

        String line() {
            return scenario + "\t" + variant + "\t" + first + "\t" + firstLabel + "\t" + second + "\t"
                    + secondFired + "\t" + rounds + "\t" + replays + "\t" + recoveryBoundaries + "\t" + millis + "\t"
                    + (violations.isEmpty() ? "OK" : String.join(" | ", violations));
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 시험
    // ---------------------------------------------------------------------------------------------

    /**
     * PayPal 대조 worker는 컨텍스트가 뜬 60초와 90초 뒤에 PayPal 조회를 한 번씩 한다({@code @Scheduled initialDelay}).
     * 그 호출이 I8의 "복구를 다시 돌려도 provider 호출이 늘지 않는다" 구간에 떨어지면 복구와 무관한데도 실패한다
     * (CI 48441979515: {@code GET /v1/reporting/transactions x1}). 이 하네스에서 그 worker는 없어야 하고, 있다면
     * 호출 집계가 바뀌어 이 시험이 먼저 실패한다.
     */
    @Test
    void noBackgroundReconciliationCanTouchTheProviderCallCounts() {
        Map<String, Integer> before = providerCalls();

        backgroundReconciliation.ifAvailable(reconciliation -> {
            reconciliation.reconcileDailyTransactions();
            reconciliation.reconcileMissedDisputesAndRefunds();
        });

        assertThat(providerCalls()).isEqualTo(before);
        assertThat(backgroundReconciliation.getIfAvailable()).isNull();
    }

    @TestFactory
    Stream<DynamicTest> goldenRunConvergesAndEveryBoundaryIsListed() {
        return scenarios().stream().map(scenario -> dynamicTest(scenario.toString(), () -> golden(scenario)));
    }

    private record Golden(Result result, List<Boundary> boundaries) {
    }

    private static final Map<String, Golden> GOLDEN_CACHE = new ConcurrentHashMap<>();

    /** 시나리오별 골든 실행은 한 번만 돌리고 결과와 경계 목록을 세 variant와 pairs가 재사용한다. */
    private Golden goldenRun(Scenario scenario) {
        String key = getClass().getName() + ":" + scenario;
        return GOLDEN_CACHE.computeIfAbsent(key, ignored -> {
            Result result = execute(scenario, Variant.V2_BUYER_RETRIES, null, null);
            return new Golden(result, List.copyOf(lastDriveTrace));
        });
    }

    private void golden(Scenario scenario) throws IOException {
        Golden golden = goldenRun(scenario);
        write("golden-" + scenario + ".tsv", golden.boundaries().stream()
                .map(boundary -> boundary.ordinal() + "\t" + boundary.kind() + "\t" + boundary.label())
                .collect(Collectors.joining("\n")));
        assertThat(golden.result().violations()).isEmpty();
        assertThat(golden.boundaries()).isNotEmpty();
    }

    /** 구매자가 돌아오지 않을 때: 모든 경계의 앞과 뒤에서 죽어도 worker만으로 종료 상태에 수렴한다. */
    @TestFactory
    Stream<DynamicTest> everyBoundaryConvergesWhenOnlyWorkersRecover() {
        return scenarios().stream().map(scenario -> dynamicTest(scenario.toString(),
                () -> enumerate(scenario, Variant.V1_WORKERS_ONLY)));
    }

    /** 구매자가 같은 요청을 다시 보낼 때: 모든 경계에서 죽어도 최종 상태가 정상 완료와 같다. */
    @TestFactory
    Stream<DynamicTest> everyBoundaryConvergesWhenTheBuyerRetries() {
        return scenarios().stream().map(scenario -> dynamicTest(scenario.toString(),
                () -> enumerate(scenario, Variant.V2_BUYER_RETRIES)));
    }

    /** 복구 중에 한 번 더 죽어도 수렴한다. 쌍은 시드로 뽑으므로 같은 시드는 같은 쌍을 만든다. */
    @TestFactory
    Stream<DynamicTest> aSecondCrashDuringRecoveryStillConverges() {
        return scenarios().stream().map(scenario -> dynamicTest(scenario.toString(), () -> pairs(scenario)));
    }

    private void pairs(Scenario scenario) throws IOException {
        Variant variant = Variant.V1_WORKERS_ONLY;
        Golden golden = goldenRun(scenario);
        List<Boundary> boundaries = golden.boundaries();
        Random random = new Random(CAMPAIGN_SEED + scenario.ordinal());
        List<Result> results = new ArrayList<>();
        int sampled = 0;
        while (sampled < CAMPAIGN_PAIRS) {
            Boundary boundary = boundaries.get(random.nextInt(boundaries.size()));
            Point first = new Point(boundary.ordinal(), random.nextBoolean() ? Side.BEFORE : Side.AFTER);
            Result single = execute(scenario, variant, first, null);
            results.add(single);
            if (single.recoveryBoundaries() == 0) continue;
            Point second = new Point(1 + random.nextInt(single.recoveryBoundaries()),
                    random.nextBoolean() ? Side.BEFORE : Side.AFTER);
            results.add(execute(scenario, variant, first, second));
            sampled++;
        }
        write("pairs-" + scenario + ".tsv", "seed=" + (CAMPAIGN_SEED + scenario.ordinal()) + "\n"
                + results.stream().map(Result::line).collect(Collectors.joining("\n")));
        assertThat(golden.result().violations()).isEmpty();
        assertNoViolations(results);
    }

    /**
     * 구매자가 PayPal 화면에서 승인만 하고 ATLAS로 돌아오지 않는다(탭을 닫음). crash 없이도 일어나는 경로이고, 승인
     * deadline 뒤 worker가 provider 상태를 확인해 승인을 마무리한다. 구매자 기한을 되감고 worker만 돌려 수렴시킨다.
     */
    protected Run runAbandonedApproval(Scenario scenario) {
        Run run = new Run(scenario);
        setup(run);
        run.providerCallsBefore = providerCalls();
        run.refundIdsBefore = refundRequestIds().size();
        bind(run, cartCheckouts.checkout(run.buyer, run.checkoutKey));
        checkouts.submit(run.checkoutId);
        approveAtPayPal(payments.findCheckout(run.checkoutId).providerOrderId());
        assertThat(settle(run, true)).isGreaterThanOrEqualTo(0);
        return run;
    }

    protected List<String> auditOf(Run run, Variant variant) {
        return audit(run, variant);
    }

    private void enumerate(Scenario scenario, Variant variant) throws IOException {
        Golden golden = goldenRun(scenario);
        List<Boundary> boundaries = golden.boundaries();
        List<Result> results = new ArrayList<>();
        for (Boundary boundary : boundaries) {
            // 한 지점만 다시 재생해 볼 때 쓴다(예: ATLAS_CRASH_ONLY=REFUND_SPLIT:3).
            String only = System.getenv("ATLAS_CRASH_ONLY");
            if (only != null && !only.equals(scenario + ":" + boundary.ordinal())) continue;
            for (Side side : Side.values()) {
                results.add(execute(scenario, variant, new Point(boundary.ordinal(), side), null));
            }
        }
        write("enumeration-" + scenario + "-" + variant + ".tsv", results.stream().map(Result::line)
                .collect(Collectors.joining("\n")));
        assertThat(golden.result().violations()).isEmpty();
        assertThat(results.stream().filter(result -> !result.firstFired()).count())
                .as("crash points that never fired").isZero();
        assertNoViolations(results);
    }

    private static void assertNoViolations(List<Result> results) {
        List<String> failures = results.stream().filter(result -> !result.ok()).map(Result::line).toList();
        assertThat(failures).as("crash points that did not converge or broke an invariant").isEmpty();
    }

    // ---------------------------------------------------------------------------------------------
    // 실행
    // ---------------------------------------------------------------------------------------------

    private List<Boundary> lastDriveTrace = List.of();

    /** 시나리오를 한 번 실행한다. {@code first}가 null이면 crash 없이 경계만 기록한다(골든 실행). */
    private Result execute(Scenario scenario, Variant variant, Point first, Point second) {
        long started = System.nanoTime();
        quarantineLeftovers();
        Run run = new Run(scenario);
        setup(run);
        run.locationHistoryFrom = scenario.remote ? LOCATION.historySize() : 0;
        run.providerCallsBefore = providerCalls();
        run.refundIdsBefore = refundRequestIds().size();

        crash.begin(first);
        try {
            drive(run, false);
        } catch (SimulatedCrash simulated) {
            // 프로세스 즉사. 이후 상태는 durable 데이터만 남는다.
        }
        boolean firstFired = crash.fired();
        String firstLabel = crash.firedLabel();
        lastDriveTrace = crash.end();
        crash.restart();

        crash.begin(second);
        int rounds = recover(run, variant);
        List<Boundary> recoveryTrace = crash.end();
        boolean secondFired = second != null && crash.fired();
        crash.restart();

        List<String> violations = new ArrayList<>();
        if (rounds < 0) violations.add("not converged within " + MAX_ROUNDS + " rounds");
        violations.addAll(audit(run, variant));
        violations.addAll(replayIsNoOp(run, variant));
        return new Result(scenario, variant, first, firstLabel, firstFired, second, secondFired, rounds,
                run.replays, recoveryTrace.size(), (System.nanoTime() - started) / 1_000_000, violations);
    }

    private void setup(Run run) {
        run.sellerId = sellers.createSeller().sellerId();
        var product = products.createProduct(run.sellerId,
                new ProductRequest.CreateProduct("crash-" + run.scenario, null));
        run.sku = "crash-" + run.scenario + "-" + UUID.randomUUID();
        products.registerSku(run.sellerId, product.productId(),
                new ProductRequest.RegisterSellerSku(run.sku, UNIT_PRICE_WON, run.scenario.remote ? 0 : run.scenario.quantity));
        for (int index = 0; index < run.scenario.locations; index++) {
            UUID locationId = LOCATIONS[NEXT_LOCATION.getAndIncrement()];
            run.locationIds.add(locationId);
            jdbc.update("INSERT INTO inventory_location(location_id,seller_id,location_code,name,priority,active)"
                    + " VALUES (?,?,?,?,?,TRUE)", locationId, run.sellerId, "CRASH-" + UUID.randomUUID(), "crash", index);
            // 로컬 재고는 location 선택 근거로만 쓰인다. 원격 예약 경로는 location 서비스(모델)의 재고만 차감한다.
            adjustments.adjust(run.sellerId, run.sku, locationId, "seed-" + UUID.randomUUID(), 2, "seed");
            // 두 location이면 각자 1개씩만 있어 어느 한 곳이 구매 수량 전체를 채우지 못하게 한다(분할 예약).
            LOCATION.seed(locationId, run.sellerId, run.sku, run.scenario.locations == 1 ? INITIAL_STOCK : 1);
        }
        if (run.scenario.claimRejected) LOCATION.rejectClaims(run.sellerId, run.sku);
        carts.setItemQuantity(run.sellerId, run.buyer, run.sku, run.scenario.quantity);
        if (run.scenario.kind == Kind.CANCEL || run.scenario.kind == Kind.CANCEL_AFTER_APPROVAL) {
            bind(run, cartCheckouts.checkout(run.buyer, run.checkoutKey));
        } else if (run.scenario.kind == Kind.REFUND) {
            advancePay(run);
            assertThat(checkoutState(run.checkoutId)).isEqualTo(BuyerCheckoutState.PAID);
        }
    }

    /** 구매자 요청 흐름. 상태를 읽어 다음 단계만 수행하므로 같은 요청을 다시 보내는 것(V2)에도 그대로 쓴다. */
    private void drive(Run run, boolean replay) {
        try {
            switch (run.scenario.kind) {
                case PAY -> advancePay(run);
                case CANCEL -> advanceCancel(run, false);
                case CANCEL_AFTER_APPROVAL -> advanceCancel(run, true);
                case REFUND -> advanceRefund(run);
            }
        } catch (OrderException | PaymentException expectedAfterRestart) {
            if (!replay) throw expectedAfterRestart;
        }
    }

    private void advancePay(Run run) {
        bind(run, cartCheckouts.checkout(run.buyer, run.checkoutKey));
        BuyerCheckoutState state = checkoutState(run.checkoutId);
        if (state == BuyerCheckoutState.RESERVED || state == BuyerCheckoutState.PAYMENT_PENDING
                || state == BuyerCheckoutState.PAYMENT_UNKNOWN) {
            checkouts.submit(run.checkoutId);
        }
        PaymentResponse payment = payments.findCheckout(run.checkoutId);
        if (payment != null && payment.state() == PaymentState.AUTHORIZATION_PENDING
                && payment.providerOrderId() != null) {
            // 구매자가 PayPal 화면에서 승인한 뒤 ATLAS로 돌아온다. 돌아오기 전에 죽으면 승인은 PayPal에만 남는다.
            approveAtPayPal(payment.providerOrderId());
            checkouts.completeApproval(run.checkoutId, payment.providerOrderId());
        }
    }

    /**
     * 승인 대기 중 구매자가 취소한다. {@code approvesAfterCancel}이면 취소를 요청한 뒤에야 PayPal 화면에서 승인하고
     * 돌아온다(취소와 승인이 엇갈린 경우). 이때 authorization이 만들어져도 capture 없이 void되어야 한다.
     */
    private void advanceCancel(Run run, boolean approvesAfterCancel) {
        BuyerCheckoutState state = checkoutState(run.checkoutId);
        if (state == BuyerCheckoutState.RESERVED || state == BuyerCheckoutState.PAYMENT_PENDING
                || state == BuyerCheckoutState.PAYMENT_UNKNOWN) {
            checkouts.submit(run.checkoutId);
        }
        state = checkoutState(run.checkoutId);
        if (!isTerminal(state) && state != BuyerCheckoutState.CANCEL_PENDING) checkouts.cancel(run.checkoutId, run.cancelKey);
        if (approvesAfterCancel) {
            PaymentResponse payment = payments.findCheckout(run.checkoutId);
            if (payment != null && payment.state() == PaymentState.AUTHORIZATION_PENDING
                    && payment.providerOrderId() != null) {
                approveAtPayPal(payment.providerOrderId());
                checkouts.completeApproval(run.checkoutId, payment.providerOrderId());
            }
        }
        if (!isTerminal(checkoutState(run.checkoutId))) checkouts.cancel(run.checkoutId, run.cancelKey);
    }

    private void advanceRefund(Run run) {
        refunds.refund(new OrderRequest.Refund(run.sellerId, run.orderId, run.refundKey,
                List.of(new OrderRequest.Refund.Item(run.orderItemId, 1))));
    }

    private void bind(Run run, CheckoutResponse checkout) {
        run.checkoutId = checkout.checkoutId();
        run.orderId = checkout.orders().getFirst().orderId();
        run.orderItemId = jdbc.queryForObject(
                "SELECT order_item_id FROM order_item WHERE order_id = ? AND sku_id = ?",
                UUID.class, run.orderId, run.sku);
    }

    // ---------------------------------------------------------------------------------------------
    // 복구
    // ---------------------------------------------------------------------------------------------

    /**
     * 재시작과 복구. 먼저 lease와 backoff를 되감고 worker를 동기 호출해 더 할 일이 없을 때까지 돈다.
     * V1은 구매자가 돌아오지 않으므로 승인 deadline과 checkout 만료도 되감는다. V2는 구매자가 같은 요청을 다시 보내고
     * (최대 {@value #MAX_REPLAYS}회) 그 사이마다 worker가 돈다. 취소는 PayPal 승인 대기가 deadline로만 끝나므로 V2에서도
     * deadline을 되감는다. 수렴하지 못하면 -1, 수렴하면 상태나 외부 호출이 있었던 마지막 라운드 번호의 합을 돌려준다.
     */
    private int recover(Run run, Variant variant) {
        boolean rewindBuyerDeadlines = variant == Variant.V1_WORKERS_ONLY || run.scenario.kind == Kind.CANCEL;
        if (variant == Variant.V1_WORKERS_ONLY) return settle(run, true);
        int rounds = 0;
        int maxReplays = run.scenario.kind == Kind.PAY ? MAX_REPLAYS : 1;
        for (run.replays = 1; run.replays <= maxReplays; run.replays++) {
            // 구매자는 프로세스가 다시 뜬 뒤에 돌아온다. 죽은 프로세스의 lease가 풀린 뒤라는 뜻이다.
            rewind(false);
            try {
                drive(run, true);
            } catch (SimulatedCrash simulated) {
                crash.restart();
            }
            int settled = settle(run, rewindBuyerDeadlines);
            if (settled < 0) return -1;
            rounds += settled;
            if (run.checkoutId != null && isTerminal(checkoutState(run.checkoutId))) break;
        }
        return rounds;
    }

    private int settle(Run run, boolean rewindBuyerDeadlines) {
        String previous = fingerprint(run);
        int lastChange = 0;
        for (int round = 1; round <= MAX_ROUNDS; round++) {
            int callsBefore = crash.externalCalls();
            int firesBefore = crash.fires();
            rewind(rewindBuyerDeadlines);
            exposeRecoveryEvidence(run, rewindBuyerDeadlines);
            runWorkersOnce();
            String current = fingerprint(run);
            if (DEBUG) System.out.println("round " + round + " calls=" + (crash.externalCalls() - callsBefore) + " " + current);
            if (current.equals(previous) && crash.externalCalls() == callsBefore && crash.fires() == firesBefore) {
                // 되감기와 worker 한 바퀴로 상태도 외부 호출도 바뀌지 않았고 도중에 죽지도 않았다. 더 할 일이 없다.
                return lastChange;
            }
            lastChange = round;
            previous = current;
        }
        return -1;
    }

    private void exposeRecoveryEvidence(Run run, boolean expireUnapproved) {
        if (run.checkoutId == null) return;
        jdbc.queryForList("""
                SELECT provider_order_id FROM payment_attempt
                WHERE checkout_id = ? AND provider_order_id IS NOT NULL
                """, String.class, run.checkoutId)
                .forEach(orderId -> exposeProviderRecoveryEvidence(orderId, expireUnapproved));
    }

    private void runWorkersOnce() {
        guarded(worker::poll);
        // 결제 결과 process manager도 운영에서는 scheduler가 재개하는 worker다.
        guarded(() -> checkoutProcesses.resumePending(100));
        guarded(() -> orderProcesses.resumePending(100));
        guarded(() -> refundProcesses.resumePending(100));
        // 원격 location 예약을 켠 구성에서만 있는 worker다.
        if (coordinator != null) guarded(() -> coordinator.recoverDue(100));
        if (finalizer != null) guarded(() -> finalizer.finalizeDue(100));
        if (restocks != null) guarded(() -> restocks.recoverDue(100));
        guarded(() -> checkouts.expireDueCheckouts());
    }

    /** 복구 중 crash(2회 crash 표본)는 프로세스 재시작으로 보고 다음 worker부터 이어 간다. */
    private void guarded(Runnable work) {
        try {
            work.run();
        } catch (SimulatedCrash simulated) {
            crash.restart();
        }
    }

    /** lease, backoff, (선택) 구매자 기한을 3시간 되감는다. 금액, 상태, 요청 ID는 건드리지 않는다. */
    private void rewind(boolean buyerDeadlines) {
        jdbc.update("UPDATE payment_recovery_job SET available_at = available_at - interval '" + REWIND
                + "', lease_until = lease_until - interval '" + REWIND + "'");
        for (String table : List.of("checkout_payment_process", "order_payment_process", "refund_payment_process")) {
            jdbc.update("UPDATE " + table + " SET lease_until = lease_until - interval '" + REWIND
                    + "', next_attempt_at = next_attempt_at - interval '" + REWIND + "'");
        }
        jdbc.update("UPDATE payment_attempt SET provider_call_claim_until = provider_call_claim_until"
                + " - interval '" + REWIND + "'");
        jdbc.update("UPDATE payment_refund_operation SET provider_call_claim_until = provider_call_claim_until"
                + " - interval '" + REWIND + "'");
        jdbc.update("UPDATE order_inventory_reservation_workflow SET lease_until = lease_until - interval '"
                + REWIND + "', next_attempt_at = next_attempt_at - interval '" + REWIND + "'");
        jdbc.update("UPDATE order_inventory_restock SET next_attempt_at = next_attempt_at - interval '"
                + REWIND + "'");
        jdbc.update("UPDATE buyer_checkout SET finalizer_lease_until = finalizer_lease_until - interval '"
                + REWIND + "'");
        if (buyerDeadlines) {
            jdbc.update("UPDATE payment_attempt SET approval_expires_at = approval_expires_at - interval '"
                    + REWIND + "'");
            jdbc.update("UPDATE purchase_order SET checkout_expires_at = checkout_expires_at - interval '"
                    + REWIND + "'");
        }
    }

    /** 앞선 실행이 남긴 미완료 작업이 이번 복구에 섞이지 않게 정리한다. */
    private void quarantineLeftovers() {
        AppendOnlyTestReset.clear(jdbc, "payment_recovery_operator_action");
        jdbc.update("DELETE FROM payment_recovery_job");
        jdbc.update("UPDATE order_inventory_reservation_workflow SET next_attempt_at = now() + interval '1000 days'"
                + " WHERE workflow_state NOT IN ('CLAIMED','CANCELLED','FAILED','NEEDS_REVIEW')");
        jdbc.update("UPDATE order_inventory_restock SET next_attempt_at = now() + interval '1000 days'"
                + " WHERE restock_state = 'PENDING'");
        jdbc.update("UPDATE buyer_checkout SET state = 'FAILED' WHERE state IN"
                + " ('RESERVATION_PENDING','CANCEL_PENDING','INVENTORY_CLAIM_PENDING')");
    }

    // ---------------------------------------------------------------------------------------------
    // 감사
    // ---------------------------------------------------------------------------------------------

    private static boolean isTerminal(BuyerCheckoutState state) {
        return state == BuyerCheckoutState.PAID || state == BuyerCheckoutState.FAILED
                || state == BuyerCheckoutState.CANCELLED || state == BuyerCheckoutState.EXPIRED;
    }

    private BuyerCheckoutState checkoutState(UUID checkoutId) {
        return BuyerCheckoutState.valueOf(jdbc.queryForObject(
                "SELECT state FROM buyer_checkout WHERE checkout_id = ?", String.class, checkoutId));
    }

    /** 수렴 판정과 재실행 no-op 비교용 상태 지문. 시각과 횟수는 넣지 않는다. */
    private String fingerprint(Run run) {
        List<String> parts = new ArrayList<>();
        if (run.checkoutId == null) {
            run.checkoutId = jdbc.query("SELECT checkout_id FROM buyer_checkout WHERE buyer_ref = ?",
                    (rs, i) -> rs.getObject(1, UUID.class), run.buyer).stream().findFirst().orElse(null);
            if (run.checkoutId != null) {
                run.orderId = jdbc.queryForObject("SELECT order_id FROM purchase_order WHERE checkout_id = ?",
                        UUID.class, run.checkoutId);
                run.orderItemId = jdbc.queryForObject(
                        "SELECT order_item_id FROM order_item WHERE order_id = ?", UUID.class, run.orderId);
            }
        }
        if (run.checkoutId == null) return "no-checkout";
        parts.add(jdbc.queryForObject("SELECT state FROM buyer_checkout WHERE checkout_id = ?", String.class,
                run.checkoutId));
        parts.addAll(jdbc.queryForList("SELECT state FROM purchase_order WHERE checkout_id = ?", String.class,
                run.checkoutId));
        parts.addAll(jdbc.queryForList("""
                SELECT state || '/' || payment_phase || '/' || authorization_active || '/'
                       || COALESCE(provider_order_id IS NOT NULL, false) || '/'
                       || COALESCE(provider_capture_id IS NOT NULL, false)
                FROM payment_attempt WHERE checkout_id = ?""", String.class, run.checkoutId));
        parts.addAll(jdbc.queryForList("""
                SELECT job.work_stage || '/' || job.status
                FROM payment_recovery_job job
                LEFT JOIN payment_attempt attempt ON attempt.attempt_id = job.payment_attempt_id
                LEFT JOIN payment_refund_operation operation ON operation.refund_operation_id = job.payment_refund_operation_id
                LEFT JOIN payment_attempt refunded ON refunded.attempt_id = operation.attempt_id
                WHERE attempt.checkout_id = ? OR refunded.checkout_id = ?
                ORDER BY 1""", String.class, run.checkoutId, run.checkoutId));
        parts.addAll(jdbc.queryForList("""
                SELECT request.refund_status || '/' || request.payment_refund_status || '/' || operation.refund_state
                FROM order_refund_request request
                LEFT JOIN payment_refund_operation operation ON operation.refund_operation_id = request.payment_refund_operation_id
                WHERE request.order_id = ? ORDER BY 1""", String.class, run.orderId));
        parts.addAll(jdbc.queryForList("""
                SELECT workflow.workflow_state FROM order_inventory_reservation_workflow workflow
                JOIN purchase_order purchase ON purchase.reservation_workflow_id = workflow.workflow_id
                WHERE purchase.checkout_id = ?""", String.class, run.checkoutId));
        parts.addAll(jdbc.queryForList(
                "SELECT restock_state FROM order_inventory_restock WHERE order_id = ?", String.class, run.orderId));
        parts.add("pool=" + jdbc.queryForList("""
                SELECT available || '/' || reserved || '/' || claimed FROM inventory_pool
                WHERE seller_id = ? AND sku_id = ? ORDER BY location_id""", String.class, run.sellerId, run.sku));
        parts.add("journal=" + jdbc.queryForObject(
                "SELECT COUNT(*) FROM settlement_journal WHERE checkout_id = ? OR source_order_id = ?",
                Integer.class, run.checkoutId, run.orderId));
        if (run.scenario.remote) {
            parts.add("location=" + LOCATION.statusesOf(run.orderId) + "/" + LOCATION.availableOf(run.sellerId, run.sku));
        }
        return String.join("|", parts);
    }

    private List<String> audit(Run run, Variant variant) {
        List<String> violations = new ArrayList<>();
        if (run.checkoutId == null) {
            // checkout 자체가 만들어지지 않은 경계(첫 transaction 앞). 재고와 결제 흔적이 없어야 한다.
            if (run.scenario.kind != Kind.PAY) violations.add("checkout missing after setup");
            if (variant == Variant.V2_BUYER_RETRIES) violations.add("buyer retry did not create the checkout");
            return violations;
        }
        BuyerCheckoutState state = checkoutState(run.checkoutId);
        Map<String, Object> attempt = jdbc.queryForList("""
                SELECT attempt_id, state, authorization_active, provider_order_id, provider_capture_id, total_won
                FROM payment_attempt WHERE checkout_id = ?""", run.checkoutId).stream().findFirst().orElse(null);
        boolean paid = state == BuyerCheckoutState.PAID;
        String providerOrderId = attempt == null ? null : (String) attempt.get("provider_order_id");

        // I1 종료 상태
        if (!isTerminal(state)) violations.add("I1 checkout not terminal: " + state);
        jdbc.queryForList("SELECT state FROM purchase_order WHERE checkout_id = ?", String.class, run.checkoutId)
                .stream().filter(s -> !Set.of("PAID", "FAILED", "CANCELLED", "EXPIRED").contains(s))
                .forEach(s -> violations.add("I1 order not terminal: " + s));
        if (attempt != null) {
            String attemptState = (String) attempt.get("state");
            if (!Set.of("CAPTURED", "VOIDED", "DECLINED").contains(attemptState)
                    || Boolean.TRUE.equals(attempt.get("authorization_active"))) {
                violations.add("I1 attempt not terminal: " + attemptState + " active=" + attempt.get("authorization_active"));
            }
        }
        jdbc.queryForList("""
                SELECT job.work_stage || '/' || job.status FROM payment_recovery_job job
                LEFT JOIN payment_attempt attempt ON attempt.attempt_id = job.payment_attempt_id
                LEFT JOIN payment_refund_operation operation ON operation.refund_operation_id = job.payment_refund_operation_id
                LEFT JOIN payment_attempt refunded ON refunded.attempt_id = operation.attempt_id
                WHERE (attempt.checkout_id = ? OR refunded.checkout_id = ?) AND job.status <> 'COMPLETED'
                """, String.class, run.checkoutId, run.checkoutId).forEach(s -> violations.add("I1 job open: " + s));
        jdbc.queryForList("""
                SELECT workflow.workflow_state FROM order_inventory_reservation_workflow workflow
                JOIN purchase_order purchase ON purchase.reservation_workflow_id = workflow.workflow_id
                WHERE purchase.checkout_id = ?""", String.class, run.checkoutId).stream()
                .filter(s -> !Set.of("CLAIMED", "CANCELLED", "FAILED").contains(s))
                .forEach(s -> violations.add("I1 workflow not terminal: " + s));
        jdbc.queryForList("SELECT restock_state FROM order_inventory_restock WHERE order_id = ?", String.class,
                run.orderId).stream().filter(s -> !s.equals("COMPLETED"))
                .forEach(s -> violations.add("I1 restock not completed: " + s));

        // I3 I4 I9: PayPal 쪽 사실(stub)과 우리 기록의 일치
        Map<String, String> captures = captureIdsByAuthorization();
        List<String> authorizations = authorizationOrderIds().entrySet().stream()
                .filter(entry -> entry.getValue().equals(providerOrderId)).map(Map.Entry::getKey).toList();
        if (authorizations.size() > 1) violations.add("I3 authorizations for one order: " + authorizations.size());
        boolean captured = false;
        for (String authorization : authorizations) {
            boolean authCaptured = captures.containsKey(authorization);
            int voidCalls = callsSince(run, "POST /v2/payments/authorizations/" + authorization + "/void");
            if (authCaptured && voidCalls > 0) violations.add("I4 authorization captured and voided: " + authorization);
            if (!authCaptured && voidCalls == 0) violations.add("I4 authorization leaked (no capture, no void)");
            captured |= authCaptured;
            if (authCaptured && attempt != null
                    && !captures.get(authorization).equals(attempt.get("provider_capture_id"))) {
                violations.add("I3 capture id differs from the stored capture id");
            }
        }
        if (paid != captured) violations.add("I9 paid=" + paid + " but captured=" + captured);
        if (variant == Variant.V2_BUYER_RETRIES && run.scenario.kind == Kind.PAY && !run.scenario.claimRejected && !paid) {
            violations.add("V2 expected PAID, got " + state);
        }
        if ((run.scenario.kind == Kind.CANCEL || run.scenario.kind == Kind.CANCEL_AFTER_APPROVAL
                || run.scenario.claimRejected) && paid) {
            violations.add("checkout that must not be paid was paid");
        }

        // I6 정산 순액, I5 환불
        long totalWon = jdbc.queryForObject("SELECT total_won FROM buyer_checkout WHERE checkout_id = ?",
                Long.class, run.checkoutId);
        int captureJournals = jdbc.queryForObject("SELECT COUNT(*) FROM settlement_journal WHERE checkout_id = ?",
                Integer.class, run.checkoutId);
        if (captureJournals != (captured ? 1 : 0)) violations.add("I6 capture journals=" + captureJournals);
        List<Map<String, Object>> refundRows = jdbc.queryForList("""
                SELECT request.refund_id, request.amount_won, request.payment_refund_status, operation.refund_state,
                       operation.provider_amount_minor, operation.capture_id
                FROM order_refund_request request
                LEFT JOIN payment_refund_operation operation ON operation.refund_operation_id = request.payment_refund_operation_id
                WHERE request.order_id = ?""", run.orderId);
        long refundedWon = 0;
        long refundedMinor = 0;
        String captureId = null;
        for (Map<String, Object> row : refundRows) {
            if (!"COMPLETED".equals(row.get("payment_refund_status")) || !"COMPLETED".equals(row.get("refund_state"))) {
                violations.add("I1 refund not completed: " + row.get("payment_refund_status") + "/" + row.get("refund_state"));
                continue;
            }
            refundedWon += ((Number) row.get("amount_won")).longValue();
            refundedMinor += ((Number) row.get("provider_amount_minor")).longValue();
            captureId = (String) row.get("capture_id");
            int journals = jdbc.queryForObject("SELECT COUNT(*) FROM settlement_journal WHERE source_refund_id = ?",
                    Integer.class, row.get("refund_id"));
            if (journals != 1) violations.add("I6 refund journals=" + journals);
        }
        long net = jdbc.queryForObject("""
                SELECT COALESCE((SELECT SUM(gross_amount_won) FROM settlement_journal WHERE checkout_id = ?), 0)
                     - COALESCE((SELECT SUM(gross_amount_won) FROM settlement_journal WHERE source_refund_id IN
                         (SELECT refund_id FROM order_refund_request WHERE order_id = ?)), 0)""",
                Long.class, run.checkoutId, run.orderId);
        if (net != (captured ? totalWon : 0) - refundedWon) violations.add("I6 ledger net=" + net);
        if (captureId != null) {
            BigDecimal stubRefunded = refundedTotal(captureId);
            if (stubRefunded.movePointRight(2).compareTo(BigDecimal.valueOf(refundedMinor)) != 0) {
                violations.add("I5 PayPal refunded " + stubRefunded + " vs recorded minor " + refundedMinor);
            }
            List<String> requestIds = refundRequestIds().subList(run.refundIdsBefore, refundRequestIds().size());
            if (requestIds.stream().distinct().count() != refundRows.size()) {
                violations.add("I5 distinct refund request ids=" + requestIds.stream().distinct().count()
                        + " rows=" + refundRows.size());
            }
        }
        if (run.scenario.kind == Kind.REFUND && variant == Variant.V2_BUYER_RETRIES && refundRows.isEmpty()) {
            violations.add("V2 expected a refund");
        }

        // I2 재고 보존: 환불은 1개만 돌려주므로 결제가 끝난 주문이 쥐는 수량은 구매 수량 − 환불 수량이다.
        int refundedUnits = refundRows.isEmpty() ? 0 : 1;
        int expectedHeld = paid ? run.scenario.quantity - refundedUnits : 0;
        if (run.scenario.remote) {
            if (LOCATION.conservationViolations(run.sellerId, run.sku) != 0) violations.add("I2 location conservation broken");
            int held = LOCATION.heldOf(run.sellerId, run.sku);
            if (held != expectedHeld) violations.add("I2 location held=" + held + " expected " + expectedHeld);
            List<String> statuses = LOCATION.statusesOf(run.orderId);
            if (paid && statuses.stream().anyMatch(status -> !status.equals("CLAIMED"))) {
                violations.add("I2 paid order but location reservations are " + statuses);
            }
            if (!paid && statuses.stream().anyMatch(status -> status.equals("RESERVED") || status.equals("CLAIMED"))) {
                violations.add("I2 unpaid order still holds location stock " + statuses);
            }
        } else {
            var pool = inventory.find(run.sellerId, run.sku);
            long total = pool.available() + pool.reserved() + pool.claimed();
            if (total != run.scenario.quantity) violations.add("I2 pool conservation " + pool);
            if (pool.claimed() != expectedHeld || pool.reserved() != 0) violations.add("I2 pool " + pool);
        }

        // I7 풀리지 않은 lease
        int leases = jdbc.queryForObject("""
                SELECT (SELECT COUNT(*) FROM payment_attempt WHERE checkout_id = ? AND provider_call_claim_until > now())
                     + (SELECT COUNT(*) FROM payment_refund_operation r
                        JOIN payment_attempt a ON a.attempt_id = r.attempt_id
                        WHERE a.checkout_id = ? AND r.provider_call_claim_until > now())
                     + (SELECT COUNT(*) FROM buyer_checkout WHERE checkout_id = ? AND finalizer_lease_until > now())
                     + (SELECT COUNT(*) FROM order_inventory_reservation_workflow w
                        JOIN purchase_order p ON p.reservation_workflow_id = w.workflow_id
                        WHERE p.checkout_id = ? AND w.lease_until > now())
                     + (SELECT COUNT(*) FROM payment_recovery_job j JOIN payment_attempt a ON a.attempt_id = j.payment_attempt_id
                        WHERE a.checkout_id = ? AND j.lease_until > now())""",
                Integer.class, run.checkoutId, run.checkoutId, run.checkoutId, run.checkoutId, run.checkoutId);
        if (leases != 0) violations.add("I7 leases still held=" + leases);
        return violations;
    }

    private int callsSince(Run run, String key) {
        return providerCalls().getOrDefault(key, 0) - run.providerCallsBefore.getOrDefault(key, 0);
    }

    /** I8: 수렴한 뒤 복구를 다시 돌려도 DB 상태, provider 호출, location 이력이 바뀌지 않는다. */
    private List<String> replayIsNoOp(Run run, Variant variant) {
        if (run.checkoutId == null) return List.of();
        String before = fingerprint(run);
        Map<String, Integer> callsBefore = providerCalls();
        int historyBefore = LOCATION.historySize();
        rewind(variant == Variant.V1_WORKERS_ONLY);
        runWorkersOnce();
        List<String> violations = new ArrayList<>();
        if (!before.equals(fingerprint(run))) violations.add("I8 state changed on replay");
        Map<String, Integer> callsAfter = providerCalls();
        callsAfter.forEach((path, count) -> {
            int added = count - callsBefore.getOrDefault(path, 0);
            if (added != 0) violations.add("I8 provider call on replay: " + path + " x" + added);
        });
        if (LOCATION.historySize() != historyBefore) {
            violations.add("I8 location calls on replay: " + LOCATION.historyFrom(historyBefore));
        }
        return violations;
    }

    protected static String endpointConfiguration() {
        String baseUrl = LOCATION.baseUrl();
        return Set.of(LOCATIONS).stream().map(id -> id + "=" + baseUrl).collect(Collectors.joining(";"));
    }

    private static void write(String name, String content) throws IOException {
        Path directory = Path.of("build", "crash-enumeration");
        Files.createDirectories(directory);
        Files.writeString(directory.resolve(name), content + "\n");
    }
}
