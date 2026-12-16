package com.atlas.payment;

import com.atlas.AtlasApplication;
import com.atlas.application.service.PaymentRecoveryScheduler;
import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.service.CartCheckoutService;
import com.atlas.order.service.CartService;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.payment.model.PaymentState;
import com.atlas.payment.provider.paypal.PayPalPaymentProvider;
import com.atlas.payment.repository.PaymentRecoveryRepository;
import com.atlas.payment.service.PaymentService;
import com.atlas.payment.service.impl.PaymentServiceImpl;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** #1342 전용 자식. 별도 HTTP 관리 API 없이 부모가 소유한 stdin/stdout으로만 제어한다. */
public final class ApprovalReentryNode {
    static final String PREFIX = "AUTH1342> ";
    private UUID seller;
    private String sku;
    private int remaining;

    public static void main(String[] args) throws IOException {
        if (!"1".equals(System.getenv("ATLAS_AUTH_1342_CHILD")) || args.length != 0) {
            throw new IllegalStateException("Run only from the approval contract test");
        }
        SpringApplication app = new SpringApplication(AtlasApplication.class, ApprovalReentryNode.class);
        app.addInitializers(application -> validate(application.getEnvironment()));
        try (var context = app.run();
                var commands = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            boolean poller = !context.getBeansOfType(PaymentRecoveryScheduler.class).isEmpty();
            report("READY " + ProcessHandle.current().pid() + " "
                    + context.getEnvironment().getRequiredProperty("local.server.port") + " "
                    + fingerprint() + " " + poller);
            String input;
            while ((input = commands.readLine()) != null) {
                if ("STOP".equals(input)) return;
                String[] command = input.split(" ");
                switch (command[0]) {
                    case "SEED" -> context.getBean(ApprovalReentryNode.class)
                            .seed(context, Integer.parseInt(command[1]));
                    case "CAPTURE" -> {
                        // owner 반영 전 결제 커밋 경계. 응답 후 다음 명령이 오기 전에는 아무 일도 하지 않는다.
                        UUID checkout = UUID.fromString(command[1]);
                        PaymentService payments = context.getBean(PaymentService.class);
                        payments.completeCheckoutApproval(checkout, payments.findCheckout(checkout).providerOrderId());
                        report("CAPTURE " + payments.reconcileCheckout(checkout, "test-capture").state());
                    }
                    case "POLL" -> {
                        context.getBean(PaymentRecoveryScheduler.class).poll();
                        report("POLLED");
                    }
                    case "METRICS" -> report(metrics(context.getBean(MeterRegistry.class)));
                    default -> throw new IllegalArgumentException("Unexpected parent command");
                }
            }
        }
    }

    private static void validate(Environment env) {
        String base = env.getRequiredProperty("PAYPAL_BASE_URL");
        URI target = URI.create(base);
        if (!"http".equals(target.getScheme()) || !"127.0.0.1".equals(target.getHost())
                || target.getPort() < 1 || !base.equals("http://127.0.0.1:" + target.getPort())) {
            throw new IllegalStateException("A loopback fixture is mandatory");
        }
        for (String key : List.of("atlas.payment.paypal.base-url", "atlas.payment.paypal.capture-base-url",
                "atlas.payment.bok-ecos.base-url", "ATLAS_PUBLIC_BASE_URL")) {
            if (!base.equals(env.getRequiredProperty(key))) throw new IllegalStateException("Unexpected endpoint");
        }
        if (!env.getRequiredProperty("spring.datasource.url")
                .matches("jdbc:postgresql://(?:localhost|127\\.0\\.0\\.1):\\d+/atlas_auth1342_\\d+(?:\\?.*)?")
                || !"paypal".equals(env.getRequiredProperty("atlas.payment.provider"))
                || !"bok-ecos".equals(env.getRequiredProperty("atlas.payment.exchange-rate.provider"))
                || !"false".equals(env.getRequiredProperty("atlas.scheduling.enabled"))
                || !"true".equals(env.getRequiredProperty("atlas.load-shedding.dry-run"))
                || !"true".equals(env.getRequiredProperty("atlas.payment.paypal.local-proxy-enabled"))
                || !"false".equals(env.getRequiredProperty("atlas.payment.paypal.webhook-retry.worker.enabled"))
                || !"false".equals(env.getRequiredProperty("atlas.order-inventory-reservation.enabled"))
                || !"127.0.0.1".equals(env.getRequiredProperty("server.address"))
                || !"0".equals(env.getRequiredProperty("server.port"))) {
            throw new IllegalStateException("Unexpected approval node configuration");
        }
    }

    @Bean
    WebMvcConfigurer arrivalProbe() {
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(new HandlerInterceptor() {
                    @Override
                    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                        String ordinal = request.getHeader("X-Atlas-Trial");
                        if (ordinal == null || !ordinal.matches("[0-9]+:[0-9]+")) return false;
                        report("ENTER " + ordinal);
                        return true;
                    }
                }).addPathPatterns("/api/checkouts/*/payment/return");
            }
        };
    }

    private void seed(ConfigurableApplicationContext context, int sequence) {
        if (remaining == 0) {
            seller = context.getBean(SellerService.class).createSeller().sellerId();
            ProductService products = context.getBean(ProductService.class);
            UUID product = products.createProduct(seller, new ProductRequest.CreateProduct("Approval", null)).productId();
            sku = "approval-" + sequence;
            products.registerSku(seller, product, new ProductRequest.RegisterSellerSku(sku, 17_200, 120));
            remaining = 120;
        }
        remaining--;
        String buyer = "approval-buyer-" + sequence;
        context.getBean(CartService.class).setItemQuantity(seller, buyer, sku, 1);
        CheckoutResponse reserved = context.getBean(CartCheckoutService.class).checkout(buyer, "approval-" + sequence);
        context.getBean(CheckoutPaymentService.class).submit(reserved.checkoutId());
        var attempt = context.getBean(PaymentService.class).findCheckout(reserved.checkoutId());
        if (attempt.state() != PaymentState.AUTHORIZATION_PENDING) {
            throw new IllegalStateException("Seed did not wait for approval");
        }
        report("SEEDED " + reserved.checkoutId() + " " + attempt.attemptId() + " " + attempt.providerOrderId());
    }

    private static String metrics(MeterRegistry registry) {
        var wait = registry.find("hikaricp.connections.acquire").timer();
        long pauses = ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(gc -> Math.max(0, gc.getCollectionTime())).sum();
        return "METRICS " + ManagementFactory.getThreadMXBean().getThreadCount() + " " + pauses + " "
                + (wait == null ? -1 : wait.count()) + " "
                + (wait == null ? -1 : wait.totalTime(TimeUnit.MICROSECONDS));
    }

    static String fingerprint() throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (Class<?> type : List.of(ApprovalReentryNode.class, PaymentServiceImpl.class, PayPalPaymentProvider.class,
                    PaymentRecoveryRepository.class, PaymentRecoveryScheduler.class)) {
                try (InputStream bytes = Objects.requireNonNull(type.getResourceAsStream(type.getSimpleName() + ".class"))) {
                    digest.update(bytes.readAllBytes());
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static void report(String line) {
        System.out.println(PREFIX + line);
        System.out.flush();
    }
}
