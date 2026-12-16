package com.atlas.payment;

import com.atlas.AtlasApplication;
import com.atlas.account.repository.AccountRepository;
import com.atlas.account.service.AccountService;
import com.atlas.account.service.impl.AccessTokenService;
import com.atlas.application.filter.RequestCorrelationFilter;
import com.atlas.application.service.PaymentRecoveryScheduler;
import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.order.service.CartCheckoutService;
import com.atlas.order.service.CartService;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.order.service.OrderRefundService;
import com.atlas.order.service.OrderService;
import com.atlas.payment.dto.response.PaymentRecoveryResponse.Job;
import com.atlas.payment.service.PaymentRecoveryService;
import com.atlas.payment.service.PaymentService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.core.Ordered;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 로컬 시험 DB를 공유하는 자식 JVM. 제어는 표준 입출력으로만 처리한다. */
public final class PaymentDrainNode {
    private final ConfigurableApplicationContext app;
    private final JdbcTemplate jdbc;
    private final PaymentRecoveryService recovery;
    private final TransactionTemplate tx;
    private final boolean controlled;
    private final Fence fence = new Fence();
    private volatile CountDownLatch release;
    private volatile boolean releaseOnClose;
    private Job stale;

    private PaymentDrainNode(ConfigurableApplicationContext app, boolean controlled) {
        this.app = app;
        this.controlled = controlled;
        jdbc = app.getBean(JdbcTemplate.class);
        recovery = app.getBean(PaymentRecoveryService.class);
        tx = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
    }

    public static void main(String[] args) throws Exception {
        String mode = System.getenv("DRAIN_MODE");
        String db = System.getenv("ATLAS_DB_URL");
        check(Set.of("manual", "normal", "reservation").contains(mode), "mode");
        check(db.matches("jdbc:postgresql://(localhost|127[.]0[.]0[.]1):[0-9]+/atlas_drain[a-zA-Z0-9_]*(\\?.*)?"),
                "isolated database required");
        if ("reservation".equals(mode)) {
            check("disabled".equals(System.getenv("ATLAS_PAYMENT_PROVIDER")), "payment provider");
            System.setProperty("atlas.payment.bok-ecos.base-url", "http://127.0.0.1:1/");
            System.setProperty("atlas.payment.paypal.base-url", "http://127.0.0.1:1/");
        } else {
            for (String name : List.of("PAYPAL_BASE_URL", "DRAIN_FX")) {
                URI uri = URI.create(System.getenv(name));
                check("http".equals(uri.getScheme()) && uri.getPort() > 0
                        && Set.of("127.0.0.1", "localhost").contains(uri.getHost()), "endpoint");
            }
            System.setProperty("atlas.payment.bok-ecos.base-url", System.getenv("DRAIN_FX"));
        }
        var application = new SpringApplication(AtlasApplication.class);
        application.addInitializers(context -> {
            if (!"reservation".equals(mode)) {
                var registry = (BeanDefinitionRegistry) context.getBeanFactory();
                registry.registerBeanDefinition("drainObserver", new RootBeanDefinition(RecoveryObserver.class));
            }
            FilterRegistrationBean<Filter> trace = new FilterRegistrationBean<>();
            trace.setOrder(Ordered.HIGHEST_PRECEDENCE + 1);
            trace.setFilter((req, res, chain) -> {
                var request = (HttpServletRequest) req;
                String sequence = request.getHeader("X-Drain-Seq");
                if (sequence != null && sequence.matches("[a-zA-Z0-9_-]{1,64}")) {
                    event("ENTER " + sequence + " " + request.getAttribute(RequestCorrelationFilter.REQUEST_ID_ATTRIBUTE));
                    if (sequence.matches("hold_(13|47)") && "reservation".equals(mode)) {
                        try {
                            TimeUnit.SECONDS.sleep(Integer.parseInt(sequence.substring(5)));
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(ex);
                        }
                    }
                }
                try {
                    chain.doFilter(req, res);
                } finally {
                    if (sequence != null && sequence.matches("[a-zA-Z0-9_-]{1,64}")) {
                        var response = (HttpServletResponse) res;
                        event("WRITE " + sequence + " " + response.getStatus() + " " + response.isCommitted());
                    }
                }
            });
            context.getBeanFactory().registerSingleton("drainTrace", trace);
        });
        application.addListeners(e -> {
            if (e instanceof AvailabilityChangeEvent<?> change) event("STATE " + change.getState());
            if (e instanceof ContextClosedEvent) event("CLOSING");
        });
        boolean manual = "manual".equals(mode);
        try (var context = application.run("--spring.config.location=" + System.getenv("DRAIN_CONFIG"),
                "--spring.profiles.active=observability", "--server.port=0", "--management.server.port=0",
                "--atlas.scheduling.enabled=" + !manual, "--atlas.account.notification.worker.enabled=false",
                "--atlas.payment.paypal.webhook-retry.worker.enabled=false",
                "--atlas.settlement.projection.enabled=false", "--spring.flyway.locations=classpath:db/migration",
                // 알림 작업은 껐지만 계정 서비스의 JavaMailSender 빈은 필요하다. 외부 송신 0건을 위해 loopback만 지정한다.
                "--spring.mail.host=127.0.0.1", "--spring.mail.port=1",
                "--spring.main.banner-mode=off", "--logging.level.root=WARN")) {
            var env = context.getEnvironment();
            var worker = context.getBean("paymentRecoveryTaskScheduler", ThreadPoolTaskScheduler.class);
            check("graceful".equals(env.getProperty("server.shutdown")), "shutdown");
            check("PT60S".equals(env.getProperty("atlas.payment.recovery.lease-duration")), "lease");
            check("PT30S".equals(env.getProperty("atlas.payment.recovery.initial-delay")), "delay");
            check("10".equals(env.getProperty("spring.datasource.hikari.maximum-pool-size")), "pool");
            check(worker.getScheduledThreadPoolExecutor().getCorePoolSize() == 1, "scheduler size");
            var node = new PaymentDrainNode(context, manual);
            var pools = context.getBeansOfType(ThreadPoolTaskScheduler.class);
            context.addApplicationListener(e -> {
                if (e instanceof ContextClosedEvent closing && closing.getApplicationContext() == context) {
                    pools.forEach((name, pool) -> {
                        ScheduledThreadPoolExecutor executor = pool.getScheduledThreadPoolExecutor();
                        event("POOL " + name + " active=" + executor.getActiveCount()
                                + " completed=" + executor.getCompletedTaskCount());
                    });
                    if (node.releaseOnClose) node.release.countDown();
                }
            });
            event("READY " + env.getRequiredProperty("local.server.port") + " "
                    + env.getRequiredProperty("local.management.port") + " " + ProcessHandle.current().pid());
            try (var in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    try {
                        event("OK " + node.command(line.split(" ")));
                    } catch (RuntimeException failure) {
                        event("ERROR " + failure.getClass().getSimpleName());
                    }
                }
            }
        }
    }

    private String command(String[] args) {
        return switch (args[0]) {
            case "buyer" -> buyer();
            case "sku" -> sku(Integer.parseInt(args[1]));
            case "fixture" -> {
                String[] who = buyer().split(" ");
                String[] item = sku(1).split(" ");
                app.getBean(CartService.class).setItemQuantity(UUID.fromString(item[0]), who[0], item[1], 1);
                var checkout = app.getBean(CartCheckoutService.class).checkout(who[0], "d-" + UUID.randomUUID());
                yield checkout.checkoutId() + " " + who[1] + " " + item[1];
            }
            case "capture" -> {
                UUID checkout = UUID.fromString(args[1]);
                var payments = app.getBean(PaymentService.class);
                payments.completeCheckoutApproval(checkout, payments.findCheckout(checkout).providerOrderId());
                yield payments.reconcileCheckout(checkout, "drain-" + checkout).state().name();
            }
            case "rollback" -> {
                UUID checkout = UUID.fromString(args[1]);
                tx.executeWithoutResult(status -> {
                    var result = app.getBean(CheckoutPaymentService.class).reconcile(checkout, "drain-" + checkout);
                    check(result.state().name().equals("PAID"), "application never reached");
                    status.setRollbackOnly();
                });
                yield "rolled_back";
            }
            case "poll" -> {
                check(controlled, "manual only");
                app.getBean(PaymentRecoveryScheduler.class).poll();
                yield "polled";
            }
            case "batch" -> {
                check(controlled && (release == null || release.getCount() == 0), "not controllable");
                release = new CountDownLatch(1);
                releaseOnClose = args[1].equals("baseline");
                startBatch(args[1], release);
                yield "started";
            }
            case "stop" -> { fence.stop(); yield "stopped"; }
            case "release" -> { release.countDown(); yield "released"; }
            case "claim" -> { stale = claim(); yield fingerprint(stale.leaseToken()); }
            case "lease" -> {
                UUID id = UUID.fromString(args[1]);
                yield leaseChecks(id);
            }
            case "stale" -> {
                check(!recovery.complete(stale), "stale complete");
                check(!recovery.reschedule(stale, Duration.ofSeconds(1), 202, Duration.ofDays(1), "STALE"),
                        "stale reschedule");
                yield "fenced";
            }
            case "expire" -> {
                approvalChecks(UUID.fromString(args[1]));
                yield "checked";
            }
            case "rollback-result" -> {
                tx.executeWithoutResult(status -> {
                    check(recovery.reschedule(stale, Duration.ofSeconds(1), 202, Duration.ofDays(1),
                            "WRITE_LOST"), "result not recorded");
                    status.setRollbackOnly();
                });
                yield "rolled_back";
            }
            default -> throw new IllegalArgumentException("command");
        };
    }

    private String buyer() {
        AccountRepository accounts = app.getBean(AccountRepository.class);
        Instant now = Instant.now();
        UUID family = UUID.randomUUID();
        UUID account = accounts.createAccount(UUID.randomUUID() + "@example.invalid", "!test-only").orElseThrow();
        accounts.createBuyer(account);
        accounts.verifyEmail(account, now);
        accounts.createRefreshFamily(family, account, now, now.plusSeconds(900), false);
        return app.getBean(AccountService.class).buyerRef(account) + " "
                + app.getBean(AccessTokenService.class).issue(account, family);
    }

    private String sku(int count) {
        check(count >= 1 && count <= 1000, "quantity");
        UUID seller = app.getBean(SellerService.class).createSeller().sellerId();
        ProductService products = app.getBean(ProductService.class);
        var product = products.createProduct(seller, new ProductRequest.CreateProduct("Drain fixture", null));
        String sku = "d-" + UUID.randomUUID();
        products.registerSku(seller, product.productId(), new ProductRequest.RegisterSellerSku(sku, 10000, count));
        return seller + " " + sku;
    }

    private Job claim() {
        check(controlled, "manual only");
        List<Job> jobs = recovery.claimNextDue(1, UUID.randomUUID(), Duration.ofSeconds(60), 202, Duration.ofDays(1));
        check(jobs.size() == 1, "missing claim");
        return jobs.getFirst();
    }

    private String leaseChecks(UUID attempt) {
        return tx.execute(status -> {
            for (int offset : new int[]{1, 0, -1}) {
                check(jdbc.update("""
                        UPDATE payment_recovery_job SET lease_until = CURRENT_TIMESTAMP + ? * INTERVAL '1 microsecond'
                        WHERE payment_attempt_id = ? AND status = 'PENDING' AND lease_token IS NOT NULL
                        """, offset, attempt) == 1, "boundary");
                List<Job> found = recovery.claimNextDue(1, UUID.randomUUID(), Duration.ofSeconds(60), 202,
                        Duration.ofDays(1));
                check(offset == 1 ? found.isEmpty() : found.size() == 1
                        && found.getFirst().operationId().equals(attempt), "lease mismatch");
            }
            status.setRollbackOnly();
            return "boundary";
        });
    }

    private void approvalChecks(UUID attempt) {
        // 같은 트랜잭션의 DB 시계에서 만료 직전(+1µs), 정각, 직후(-1µs)를 고정한다.
        for (int offset : new int[]{1, 0, -1}) {
            tx.executeWithoutResult(status -> {
                check(jdbc.update("""
                        UPDATE payment_attempt SET approval_expires_at = CURRENT_TIMESTAMP + ? * INTERVAL '1 microsecond'
                        WHERE attempt_id = ?
                        """, offset, attempt) == 1, "unknown approval");
                int count = recovery.resumeExpiredApprovalWaits(10);
                check(count == (offset > 0 ? 0 : 1), "approval mismatch");
                check(Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT CASE WHEN ? > 0 THEN status = 'WAITING_FOR_BUYER'
                                    ELSE status = 'PENDING'
                                        AND available_at = CURRENT_TIMESTAMP
                                        AND retry_window_started_at = CURRENT_TIMESTAMP
                                        AND last_error_code = 'APPROVAL_WINDOW_EXPIRED'
                               END
                        FROM payment_recovery_job WHERE payment_attempt_id = ?
                        """, Boolean.class, offset, attempt)), "approval persisted state");
                status.setRollbackOnly();
            });
        }
    }

    /** 첫 처리 후 다음 점유 진입 전, 트랜잭션 밖에서 순서를 고정한다. */
    private void startBatch(String mode, CountDownLatch barrier) {
        AtomicInteger index = new AtomicInteger();
        var instrumented = (PaymentRecoveryService) Proxy.newProxyInstance(
                PaymentRecoveryService.class.getClassLoader(), new Class<?>[]{PaymentRecoveryService.class},
                (proxy, method, args) -> {
                    if (!method.getName().equals("claimNextDue")) {
                        try {
                            return method.invoke(recovery, args);
                        } catch (InvocationTargetException ex) {
                            throw ex.getCause();
                        }
                    }
                    int position = index.getAndIncrement();
                    if ((position == 0 && mode.equals("survivor")) || (position == 1 && !mode.equals("survivor"))) {
                        event("BLOCKED " + position);
                        if (!barrier.await(5, TimeUnit.SECONDS)) {
                            event("INVALID barrier");
                            return List.of();
                        }
                    }
                    boolean guarded = mode.equals("guarded") || position == 0;
                    if (guarded && !fence.enter()) {
                        event("SKIPPED " + position);
                        return List.of();
                    }
                    try {
                        List<Job> jobs = recovery.claimNextDue((int) args[0], (UUID) args[1], (Duration) args[2],
                                (int) args[3], (Duration) args[4]);
                        if (!jobs.isEmpty()) {
                            Job job = jobs.getFirst();
                            event("CLAIM " + position + " " + fingerprint(job.operationId()) + " "
                                    + fingerprint(job.leaseToken()));
                        }
                        return jobs;
                    } finally {
                        if (guarded) fence.leave();
                    }
                });
        var scheduler = new PaymentRecoveryScheduler(instrumented, app.getBean(PaymentService.class),
                app.getBean(OrderService.class), app.getBean(CheckoutPaymentService.class),
                app.getBean(OrderRefundService.class), new SimpleMeterRegistry(), 10, Duration.ofSeconds(60),
                202, 8, Duration.ofDays(1), Duration.ofSeconds(1), Duration.ofMinutes(15));
        app.getBean("paymentRecoveryTaskScheduler", ThreadPoolTaskScheduler.class).execute(() -> {
            try {
                scheduler.poll();
                event("DONE");
            } catch (RuntimeException ex) {
                event("INVALID " + ex.getClass().getSimpleName());
            }
        });
    }

    /** 기존 CrashInjectionConfiguration 방식의 시험 전용 관측. 반환 자체는 별도 DB 대사의 대체물이 아니다. */
    static final class RecoveryObserver implements BeanPostProcessor {
        @Override
        public Object postProcessAfterInitialization(Object bean, String name) {
            if (!(bean instanceof PaymentRecoveryService service)) return bean;
            return Proxy.newProxyInstance(PaymentRecoveryService.class.getClassLoader(),
                    new Class<?>[]{PaymentRecoveryService.class}, (proxy, method, args) -> {
                        boolean claiming = method.getName().equals("claimNextDue");
                        if (claiming) event("CLAIM_BEGIN " + fingerprint((UUID) args[1]));
                        try {
                            Object result = method.invoke(service, args);
                            if (claiming && result instanceof List<?> jobs && !jobs.isEmpty()
                                    && jobs.getFirst() instanceof Job job) {
                                event("CLAIM_RETURN " + fingerprint(job.recoveryJobId()) + " "
                                        + fingerprint(job.operationId()) + " " + fingerprint(job.leaseToken()));
                            } else if (args != null && args.length > 0 && args[0] instanceof Job job) {
                                event("RESULT " + method.getName() + " " + fingerprint(job.recoveryJobId())
                                        + " " + result);
                            }
                            return result;
                        } catch (InvocationTargetException ex) {
                            throw ex.getCause();
                        }
                    });
        }
    }

    static final class Fence {
        private boolean stopping;
        private int entering;

        synchronized boolean enter() {
            if (stopping) return false;
            entering++;
            return true;
        }

        synchronized void leave() {
            check(entering > 0, "unmatched claim");
            if (--entering == 0) notifyAll();
        }

        synchronized void stop() {
            stopping = true;
            try {
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (entering != 0) {
                    long left = until - System.nanoTime();
                    check(left > 0, "claim timeout");
                    TimeUnit.NANOSECONDS.timedWait(this, left);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
        }
    }

    static String fingerprint(UUID id) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(id.toString().getBytes(StandardCharsets.UTF_8)), 0, 8);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static void check(boolean ok, String reason) {
        if (!ok) throw new IllegalStateException(reason);
    }

    private static void event(String event) {
        System.out.println("DRAIN " + event);
    }
}
