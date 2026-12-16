package com.atlas.order.subscription;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.order.dto.request.SubscriptionRequest;
import com.atlas.order.dto.response.SubscriptionResponse;
import com.atlas.order.service.SubscriptionService;
import com.atlas.support.SharedPostgresContainer;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@Testcontainers
@SpringBootTest(properties = "atlas.subscription.strict-transitions=true")
class SubscriptionIntegrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        registry.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
    }

    @Autowired private SellerService sellers;
    @Autowired private ProductService products;
    @Autowired private SubscriptionService subscriptions;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void clearSubscriptions() {
        jdbc.update("DELETE FROM subscription_invoice_attempt");
        jdbc.update("DELETE FROM subscription_invoice");
        jdbc.update("DELETE FROM subscription");
        jdbc.update("DELETE FROM subscription_plan");
    }

    @Test
    void billingIsIdempotentAndThreeFailuresMoveSubscriptionToPastDue() {
        SubscriptionResponse.Plan plan = plan();
        SubscriptionResponse.SubscriptionView subscription = subscriptions.subscribe("buyer-" + UUID.randomUUID(),
                new SubscriptionRequest.Subscribe(plan.planId(), 2));
        jdbc.update("""
                UPDATE subscription SET current_period_start = now() - interval '30 days 1 second',
                    current_period_end = now() - interval '1 second', next_billing_at = now() - interval '1 second'
                WHERE subscription_id = ?
                """, subscription.subscriptionId());

        assertThat(subscriptions.generateDueInvoices(10)).isEqualTo(1);
        assertThat(subscriptions.generateDueInvoices(10)).isZero();
        SubscriptionResponse.InvoiceList invoices = subscriptions.listInvoices(
                subscription.buyerRef(), subscription.subscriptionId());
        assertThat(invoices.items()).hasSize(1);
        assertThat(invoices.items().getFirst().amountWon()).isEqualTo(plan.amountWon() * 2);

        UUID invoiceId = invoices.items().getFirst().invoiceId();
        subscriptions.recordInvoiceFailure(invoiceId, "DECLINED", "attempt-1");
        subscriptions.recordInvoiceFailure(invoiceId, "DECLINED", "attempt-2");
        subscriptions.recordInvoiceFailure(invoiceId, "DECLINED", "attempt-3");

        assertThat(subscriptions.listInvoices(subscription.buyerRef(), subscription.subscriptionId())
                .items().getFirst().status().name()).isEqualTo("FAILED");
        assertThat(subscriptions.listBuyerSubscriptions(subscription.buyerRef()).getFirst().status().name())
                .isEqualTo("PAST_DUE");
    }

    @Test
    void pauseResumeSkipAndCancelKeepTheNextBillingWindow() {
        SubscriptionResponse.Plan plan = plan();
        SubscriptionResponse.SubscriptionView subscribed = subscriptions.subscribe("buyer-" + UUID.randomUUID(),
                new SubscriptionRequest.Subscribe(plan.planId(), 1));

        assertThat(subscriptions.pause(subscribed.buyerRef(), subscribed.subscriptionId()).status().name())
                .isEqualTo("PAUSED");
        var resumed = subscriptions.resume(subscribed.buyerRef(), subscribed.subscriptionId());
        assertThat(resumed.status().name()).isEqualTo("ACTIVE");
        var beforeSkip = subscriptions.listBuyerSubscriptions(subscribed.buyerRef()).getFirst().nextBillingAt();
        var afterSkip = subscriptions.skipNext(subscribed.buyerRef(), subscribed.subscriptionId(),
                resumed.currentPeriodStart()).nextBillingAt();
        assertThat(afterSkip).isAfter(beforeSkip);
        assertThat(subscriptions.cancel(subscribed.buyerRef(), subscribed.subscriptionId()).status().name())
                .isEqualTo("CANCELLED");
    }

    private SubscriptionResponse.Plan plan() {
        CatalogResponse.Seller seller = sellers.createSeller();
        String skuId = "subscription-" + UUID.randomUUID();
        CatalogResponse.Product product = products.createProduct(seller.sellerId(),
                new ProductRequest.CreateProduct("subscription product " + UUID.randomUUID(), "description"));
        products.registerSku(seller.sellerId(), product.productId(),
                new ProductRequest.RegisterSellerSku(skuId, 39_000, 10));
        return subscriptions.createPlan(seller.sellerId(),
                new SubscriptionRequest.CreatePlan(skuId, "월간 커피", 39_000, 30));
    }
}
