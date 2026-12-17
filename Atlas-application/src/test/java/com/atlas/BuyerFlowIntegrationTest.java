package com.atlas;
import com.atlas.order.dto.response.OrderViewResponse;
import com.atlas.order.dto.response.RefundResponse;
import com.atlas.inventory.dto.response.InventoryResponse;
import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.admission.dto.response.AdmissionResponse;
import com.atlas.admission.dto.request.AdmissionRequest;
import com.atlas.account.dto.response.AccountResponse;
import com.atlas.catalog.model.ProductStatus;
import com.atlas.inventory.exception.InventoryException;
import com.atlas.support.SharedPostgresContainer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.atlas.admission.service.AdmissionService;
import com.atlas.admission.exception.AdmissionException;
import com.atlas.admission.model.CheckoutSlotReleaseReason;
import com.atlas.admission.model.TicketStatus;
import com.atlas.order.dto.response.CartResponse;
import com.atlas.order.service.CartService;
import com.atlas.admission.service.CampaignService;
import com.atlas.catalog.service.ProductService;
import com.atlas.account.service.AccountEmailSender;
import com.atlas.catalog.service.SellerService;
import com.atlas.inventory.model.ReservationStatus;
import com.atlas.inventory.service.InventoryService;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.model.FulfillmentStatus;
import com.atlas.order.model.BuyerCheckoutState;
import com.atlas.order.model.OrderState;
import com.atlas.order.service.OrderFulfillmentService;
import com.atlas.order.service.OrderService;
import com.atlas.order.service.CartCheckoutService;
import com.atlas.order.service.impl.OrderServiceImpl;
import com.atlas.order.service.impl.CheckoutPaymentServiceImpl;
import com.atlas.payment.PayPalIntegrationTestSupport;
import com.atlas.payment.dto.response.PaymentResponse;
import com.atlas.payment.service.PaymentService;
import com.atlas.payment.model.PaymentState;
import tools.jackson.databind.ObjectMapper;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.Base64;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.util.UriComponentsBuilder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@AutoConfigureMockMvc(addFilters = false)
@SpringBootTest
class BuyerFlowIntegrationTest extends PayPalIntegrationTestSupport {

    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create()
            .withDatabaseName("atlas")
            .withUsername("atlas")
            .withPassword("atlas");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.account.mfa.encryption-key",
                () -> Base64.getEncoder().encodeToString(new byte[32]));
        // 가입 직후 받은 토큰을 같은 스레드에서 읽는다. 되돌림 경로(outbox 꺼짐)를 고정한다.
        properties.add("atlas.account.notification.outbox.enabled", () -> "false");
    }

    @Autowired private OrderServiceImpl orderServiceImpl;
    @Autowired private CheckoutPaymentServiceImpl checkoutLifecycle;
    @Autowired private PaymentService payments;

    @Autowired private AdmissionService admission;
    @Autowired private CampaignService campaigns;
    @Autowired private SellerService sellers;
    @Autowired private CartService carts;
    @Autowired private ProductService products;
    @Autowired private InventoryService inventory;
    @Autowired private OrderService orders;
    @Autowired private OrderFulfillmentService orderFulfillments;
    @Autowired private CartCheckoutService cartCheckouts;
    @Autowired private AdjustableClock clock;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private MockMvc mockMvc;
@Autowired private JdbcTemplate jdbc;
    private static final TestAccountEmailSender TEST_ACCOUNT_EMAIL_SENDER = new TestAccountEmailSender();

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }


    private CheckoutResponse completePayPalCheckout(CheckoutResponse pending) {
        return checkoutLifecycle.completeApproval(pending.checkoutId(), approvalToken(pending.paymentApprovalUrl()));
    }

    private CheckoutResponse completePayPalCheckout(UUID checkoutId) {
        return completePayPalCheckout(checkoutLifecycle.submit(checkoutId));
    }
    private AccountResponse.Token createBuyerAccount(String email) throws Exception {
        String body = "{\"email\":\"" + email + "\",\"password\":\"long-enough-password\"}";
        mockMvc.perform(post("/api/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isAccepted());
        String verificationToken = TEST_ACCOUNT_EMAIL_SENDER.verificationTokens.remove();
        mockMvc.perform(post("/api/auth/verify-email")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("token", verificationToken))))
                .andExpect(status().isNoContent());
        String loginResponse = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readValue(loginResponse, AccountResponse.Login.class).tokens();
    }

    private void authenticateBuyer(AccountResponse.Token account) {
        Instant now = clock.instant();
        Jwt jwt = Jwt.withTokenValue("order-history-" + account.accountId())
                .header("alg", "none")
                .subject(account.accountId().toString())
                .issuedAt(now)
                .expiresAt(now.plusSeconds(600))
                .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    }

    @BeforeEach
    void resetClock() {
        clock.set(Instant.parse("2026-11-02T00:00:00Z"));
    }

    @Test
    void cartAndCampaignCheckoutRaceForTheSameSingleUnitPool() throws Exception {
        UUID sellerId = sellers.createSeller().sellerId();
        String skuId = "mixed-channel-" + UUID.randomUUID();
        registerProductSku(sellerId, skuId, 100, 1);
        admission.configureSellerSkuPolicy(new AdmissionRequest.ConfigureSellerSkuPolicy(sellerId, skuId, 1));
        AdmissionResponse.Campaign campaign = openCampaign(sellerId, skuId, Duration.ofMinutes(5));
        AdmissionResponse.QueueTicket ticket = join(campaign, "mixed-channel-" + UUID.randomUUID(),
                "mixed-channel-" + UUID.randomUUID());
        String buyerRef = "mixed-channel-cart-" + UUID.randomUUID();
        carts.setItemQuantity(sellerId, buyerRef, skuId, 1);

        CyclicBarrier start = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<CheckoutResponse> cartAttempt = executor.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                try {
                    return cartCheckouts.checkout(buyerRef, "mixed-channel-" + UUID.randomUUID());
                } catch (InventoryException exception) {
                    assertThat(exception.code()).isEqualTo(InventoryException.Code.INSUFFICIENT_STOCK);
                    return null;
                }
            });
            Future<OrderViewResponse.Order> campaignAttempt = executor.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return orders.startCheckout(campaign.campaignId(), ticket.ticketId());
            });

            CheckoutResponse cartResult = cartAttempt.get(20, TimeUnit.SECONDS);
            OrderViewResponse.Order campaignResult = campaignAttempt.get(20, TimeUnit.SECONDS);
            long successfulReservations = (cartResult == null ? 0 : cartResult.orders().stream()
                    .filter(order -> order.inventoryState() == ReservationStatus.RESERVED).count())
                    + (campaignResult.inventoryState() == ReservationStatus.RESERVED ? 1 : 0);
            assertThat(successfulReservations).isEqualTo(1);
            if (campaignResult.state() == OrderState.RESERVED) {
                assertThat(campaignResult.inventoryState()).isEqualTo(ReservationStatus.RESERVED);
            } else {
                assertThat(campaignResult.inventoryState()).isNull();
                assertThat(campaignResult.ticketState()).isEqualTo(TicketStatus.CHECKOUT_FAILED);
                assertThat(admission.find(campaign.campaignId(), ticket.ticketId()).checkoutSlotHeld()).isFalse();
            }

            InventoryResponse.Pool stock = inventory.find(sellerId, skuId);
            assertConserved(stock);
            assertThat(stock.available() + stock.reserved() + stock.claimed()).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_reservation WHERE seller_id = ? AND sku_id = ? AND status = 'RESERVED'",
                    Integer.class, sellerId, skuId)).isEqualTo((int) successfulReservations);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_reservation WHERE seller_id = ? AND sku_id = ? AND status = 'CLAIMED'",
                    Integer.class, sellerId, skuId)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_reservation WHERE seller_id = ? AND sku_id = ?",
                    Integer.class, sellerId, skuId)).isLessThanOrEqualTo(2);

            if (cartResult == null) {
                assertThat(campaignResult.state()).isEqualTo(OrderState.RESERVED);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM buyer_checkout WHERE buyer_ref = ?",
                        Integer.class, buyerRef)).isZero();
                assertThat(jdbc.queryForObject("SELECT count(*) FROM purchase_order WHERE buyer_ref = ?",
                        Integer.class, buyerRef)).isZero();
                assertThat(carts.find(buyerRef).items()).hasSize(1);
            } else {
                assertThat(cartResult.orders()).singleElement().satisfies(order -> {
                    assertThat(order.state()).isEqualTo(OrderState.RESERVED);
                    assertThat(order.inventoryState()).isEqualTo(ReservationStatus.RESERVED);
                });
                assertThat(campaignResult.state()).isEqualTo(OrderState.FAILED);
            }
            if (campaignResult.state() == OrderState.FAILED) {
                assertThat(campaignResult.ticketState()).isEqualTo(TicketStatus.CHECKOUT_FAILED);
                assertThat(admission.find(campaign.campaignId(), ticket.ticketId()).checkoutSlotHeld()).isFalse();
            }
        }
    }

    @Test
    void reservedCartOrderCanCompleteAfterProductDeactivation() throws Exception {
        UUID sellerId = sellers.createSeller().sellerId();
        String skuId = "deactivate-cart-" + UUID.randomUUID();
        CatalogResponse.Product product = registerProductSku(sellerId, skuId, 100, 2);
        String buyerRef = "deactivate-cart-buyer-" + UUID.randomUUID();
        mockMvc.perform(put("/api/buyers/{buyerRef}/cart/items/{sellerId}/{skuId}",
                        buyerRef, sellerId, skuId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quantity\":1}"))
                .andExpect(status().isOk());
        CheckoutResponse checkout = objectMapper.readValue(mockMvc.perform(
                        post("/api/buyers/{buyerRef}/cart/checkout", buyerRef)
                                .header("Idempotency-Key", "deactivate-cart-" + UUID.randomUUID()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(),
                CheckoutResponse.class);
        OrderViewResponse.Order order = checkout.orders().getFirst();
        assertThat(order.state()).isEqualTo(OrderState.RESERVED);
        assertThat(order.inventoryState()).isEqualTo(ReservationStatus.RESERVED);
        products.updateStatus(sellerId, product.productId(), ProductStatus.INACTIVE);

        CheckoutResponse paid = completePayPalCheckout(checkout.checkoutId());
        assertThat(paid.paymentState()).isEqualTo(PaymentState.CAPTURED);
        assertThat(paid.orders()).singleElement().satisfies(paidOrder -> {
            assertThat(paidOrder.state()).isEqualTo(OrderState.PAID);
            assertThat(paidOrder.inventoryState()).isEqualTo(ReservationStatus.CLAIMED);
        });
        InventoryResponse.Pool stock = inventory.find(sellerId, skuId);
        assertThat(stock.available()).isEqualTo(1);
        assertThat(stock.reserved()).isZero();
        assertThat(stock.claimed()).isEqualTo(1);
    }

    @Test
    void FIFOAdmissionAndIdempotencyReleaseWindowAtInitialPaymentSubmission() throws Exception {
        AdmissionResponse.Campaign campaign = openCampaign(2, 1, Duration.ofMinutes(5));
        AdmissionResponse.QueueTicket first = join(campaign, "buyer-a", "key-a");
        AdmissionResponse.QueueTicket second = join(campaign, "buyer-b", "key-b");
        AdmissionResponse.QueueTicket replay = join(campaign, "buyer-a", "key-a");

        assertThat(first.sequence()).isEqualTo(1);
        assertThat(second.sequence()).isEqualTo(2);
        assertThat(replay.ticketId()).isEqualTo(first.ticketId());
        assertThat(second.status()).isEqualTo(TicketStatus.WAITING);
        assertThatThrownBy(() -> join(campaign, "different-buyer", "key-a"))
                .isInstanceOfSatisfying(AdmissionException.class, exception ->
                        assertThat(exception.code()).isEqualTo(AdmissionException.Code.IDEMPOTENCY_PAYLOAD_MISMATCH));

        OrderViewResponse.Order order = orders.startCheckout(campaign.campaignId(), first.ticketId());
        OrderViewResponse.Order checkoutReplay = orders.startCheckout(campaign.campaignId(), first.ticketId());
        assertThat(checkoutReplay.orderId()).isEqualTo(order.orderId());
assertUuidV7(campaign.sellerId());
assertUuidV7(campaign.campaignId());
assertUuidV7(first.ticketId());
assertUuidV7(order.orderId());
        assertThat(order.state()).isEqualTo(OrderState.RESERVED);
        assertThat(order.inventoryState()).isEqualTo(ReservationStatus.RESERVED);
        OrderViewResponse.Order paymentPending = orders.submitPayment(order.orderId());
        OrderViewResponse.Order paid = orders.completePaymentApproval(order.orderId(),
                approvalToken(paymentPending.paymentApprovalUrl()));
        assertThat(paid.state()).isEqualTo(OrderState.PAID);

        OrderViewResponse.Fulfillment fulfillment = objectMapper.readValue(
                mockMvc.perform(get("/api/orders/{orderId}/fulfillment", order.orderId()))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString(),
                OrderViewResponse.Fulfillment.class);
        assertThat(fulfillment.status()).isEqualTo(FulfillmentStatus.UNFULFILLED);

        OrderViewResponse.Order reconciled = orders.reconcilePayment(order.orderId(), "initial-recovery-" + order.orderId());
        assertThat(reconciled.state()).isEqualTo(OrderState.PAID);
        OrderViewResponse.Fulfillment repeatedFulfillment = orderFulfillments.find(order.orderId());
        assertThat(repeatedFulfillment.status()).isEqualTo(FulfillmentStatus.UNFULFILLED);
        assertThat(repeatedFulfillment.createdAt()).isEqualTo(fulfillment.createdAt());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM order_fulfillment WHERE order_id = ?",
                Integer.class, order.orderId())).isEqualTo(1);
UUID paymentOrderId = jdbc.queryForObject("SELECT order_id FROM payment_attempt WHERE order_id = ?",
UUID.class, order.orderId());
assertUuidV7(paymentOrderId);
        assertThat(admission.find(campaign.campaignId(), first.ticketId()).status())
                .isEqualTo(TicketStatus.CHECKOUT_SUBMITTED);
        assertThat(admission.find(campaign.campaignId(), second.ticketId()).status())
                .isEqualTo(TicketStatus.CHECKOUT_ACTIVE);

        InventoryResponse.Pool stock = inventory.find(campaign.sellerId(), campaign.skuId());
        assertThat(stock.available()).isEqualTo(1);
        assertThat(stock.reserved()).isZero();
        assertThat(stock.claimed()).isEqualTo(1);
        assertConserved(stock);
    }

    @Test
    void concurrentJoinsAllocateUniqueSequencesAndPromoteWaitingTicketsInFifoOrder() throws Exception {
        AdmissionResponse.Campaign campaign = openCampaign(2, 1, Duration.ofMinutes(5));
        CyclicBarrier start = new CyclicBarrier(3);

        try (var executor = Executors.newFixedThreadPool(3)) {
            Future<AdmissionResponse.QueueTicket> first = executor.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return join(campaign, "buyer-race-a", "race-key-a");
            });
            Future<AdmissionResponse.QueueTicket> second = executor.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return join(campaign, "buyer-race-b", "race-key-b");
            });
            Future<AdmissionResponse.QueueTicket> third = executor.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return join(campaign, "buyer-race-c", "race-key-c");
            });

            List<AdmissionResponse.QueueTicket> tickets = new ArrayList<>(
                    List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS),
                            third.get(10, TimeUnit.SECONDS)));
            tickets.sort(Comparator.comparingLong(AdmissionResponse.QueueTicket::sequence));

            assertThat(tickets.get(0).sequence()).isEqualTo(1);
            assertThat(tickets.get(1).sequence()).isEqualTo(2);
            assertThat(tickets.get(2).sequence()).isEqualTo(3);
            assertThat(tickets.get(0).status()).isEqualTo(TicketStatus.CHECKOUT_ACTIVE);
            assertThat(tickets.get(1).status()).isEqualTo(TicketStatus.WAITING);
            assertThat(tickets.get(2).status()).isEqualTo(TicketStatus.WAITING);
            assertThat(tickets).extracting(AdmissionResponse.QueueTicket::checkoutSlotHeld)
                    .containsExactly(true, false, false);

            admission.releaseCheckoutSlot(campaign.campaignId(), tickets.get(0).ticketId(),
                    CheckoutSlotReleaseReason.BUYER_CANCELLED);
            assertThat(admission.find(campaign.campaignId(), tickets.get(0).ticketId()).status())
                    .isEqualTo(TicketStatus.CHECKOUT_FAILED);
            assertThat(admission.find(campaign.campaignId(), tickets.get(1).ticketId()).status())
                    .isEqualTo(TicketStatus.CHECKOUT_ACTIVE);
            assertThat(admission.find(campaign.campaignId(), tickets.get(2).ticketId()).status())
                    .isEqualTo(TicketStatus.WAITING);

            admission.releaseCheckoutSlot(campaign.campaignId(), tickets.get(1).ticketId(),
                    CheckoutSlotReleaseReason.BUYER_CANCELLED);
            assertThat(admission.find(campaign.campaignId(), tickets.get(2).ticketId()).status())
                    .isEqualTo(TicketStatus.CHECKOUT_ACTIVE);
        }
    }



    @Test
    void unsubmittedCheckoutExpiryReleasesHoldAndExpiresTicket() {
        AdmissionResponse.Campaign campaign = openCampaign(1, 1, Duration.ofMinutes(5));
        AdmissionResponse.QueueTicket ticket = join(campaign, "buyer-expiry", "expiry-key");
        OrderViewResponse.Order order = orders.startCheckout(campaign.campaignId(), ticket.ticketId());
        clock.advance(Duration.ofMinutes(10));
        orderServiceImpl.expireDueOrders();

        OrderViewResponse.Order expired = orders.find(order.orderId());
        assertThat(expired.state()).isEqualTo(OrderState.EXPIRED);
        assertThat(expired.paymentAttemptId()).isNull();
        assertThat(expired.paymentState()).isEqualTo(PaymentState.NOT_STARTED);
        assertThat(expired.inventoryState()).isEqualTo(ReservationStatus.RELEASED);
        assertThat(expired.ticketState()).isEqualTo(TicketStatus.EXPIRED);
        InventoryResponse.Pool stock = inventory.find(campaign.sellerId(), campaign.skuId());
        assertThat(stock.available()).isEqualTo(1);
        assertThat(stock.reserved()).isZero();
        assertConserved(stock);
    }

    @Test
    void buyerCannotStartAnotherPaymentWhileAnEarlierCampaignAttemptIsUnresolved() throws Exception {
        AdmissionResponse.Campaign campaign = openCampaign(2, 2, Duration.ofMinutes(5));
        AdmissionResponse.QueueTicket firstTicket = join(campaign, "same-buyer", "first-key");
        OrderViewResponse.Order first = orders.startCheckout(campaign.campaignId(), firstTicket.ticketId());
        OrderViewResponse.Order firstPending = objectMapper.readValue(mockMvc.perform(post("/api/orders/{orderId}/payment", first.orderId()))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString(), OrderViewResponse.Order.class);
        assertThat(firstPending.state()).isEqualTo(OrderState.PAYMENT_PENDING);
        assertThat(firstPending.paymentState()).isEqualTo(PaymentState.AUTHORIZATION_PENDING);

        // 한 구매자는 같은 Seller-SKU에 live ticket을 하나만 가질 수 있다(ADR-0088). 첫 ticket은 결제를 제출하면
        // CHECKOUT_SUBMITTED로 live가 아니게 되므로 그 뒤에 두 번째 ticket을 받아 "앞선 시도가 미해결인 동안의 두 번째 결제"를 만든다.
        AdmissionResponse.QueueTicket secondTicket = join(campaign, "same-buyer", "second-key");
        OrderViewResponse.Order second = orders.startCheckout(campaign.campaignId(), secondTicket.ticketId());

        mockMvc.perform(post("/api/orders/{orderId}/payment", second.orderId()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        String firstProviderOrderId = firstPending.paymentApprovalUrl()
                .substring(firstPending.paymentApprovalUrl().lastIndexOf('/') + 1);
        OrderViewResponse.Order firstPaid = orders.completePaymentApproval(first.orderId(), firstProviderOrderId);
        assertThat(firstPaid.state()).isEqualTo(OrderState.PAID);
        assertThat(firstPaid.paymentState()).isEqualTo(PaymentState.CAPTURED);
        assertThat(orders.find(first.orderId()).state()).isEqualTo(OrderState.PAID);

        OrderViewResponse.Order secondPending = orders.submitPayment(second.orderId());
        String secondProviderOrderId = secondPending.paymentApprovalUrl()
                .substring(secondPending.paymentApprovalUrl().lastIndexOf('/') + 1);
        OrderViewResponse.Order secondPaid = orders.completePaymentApproval(second.orderId(), secondProviderOrderId);
        assertThat(secondPaid.state()).isEqualTo(OrderState.PAID);
        assertThat(secondPaid.paymentState()).isEqualTo(PaymentState.CAPTURED);
        assertThat(orders.find(second.orderId()).state()).isEqualTo(OrderState.PAID);
        InventoryResponse.Pool stock = inventory.find(campaign.sellerId(), campaign.skuId());
        assertThat(stock.claimed()).isEqualTo(2);
        assertConserved(stock);
    }

    @Test
    void salePriceSnapshotFlowsThroughCheckoutCaptureAndRefundAfterWindowCloses() throws Exception {
        UUID sellerId = sellers.createSeller().sellerId();
        String skuId = "sale-" + UUID.randomUUID();
        CatalogResponse.Product product = registerProductSku(sellerId, skuId, 1000, 1);
        Instant startsAt = clock.instant().plus(Duration.ofMinutes(5));
        Instant endsAt = startsAt.plus(Duration.ofMinutes(5));
        products.setSkuSalePrice(sellerId, product.productId(), skuId, 800, startsAt, endsAt);
        String buyerRef = "buyer-sale-" + UUID.randomUUID();
        carts.setItemQuantity(sellerId, buyerRef, skuId, 1);
        assertThat(carts.find(buyerRef).items()).singleElement()
                .satisfies(item -> assertThat(item.priceWon()).isEqualTo(1000));

        clock.set(startsAt);
        assertThat(carts.find(buyerRef).items()).singleElement()
                .satisfies(item -> assertThat(item.priceWon()).isEqualTo(800));
        CheckoutResponse checkout = cartCheckouts.checkout(buyerRef, "sale-checkout-" + UUID.randomUUID());
        OrderViewResponse.Order reserved = checkout.orders().getFirst();
        assertThat(checkout.totalWon()).isEqualTo(800);
        UUID orderItemId = jdbc.queryForObject(
                "SELECT order_item_id FROM order_item WHERE order_id = ?", UUID.class, reserved.orderId());
        assertThat(jdbc.queryForObject(
                "SELECT unit_price_won FROM order_item WHERE order_item_id = ?", Long.class, orderItemId))
                .isEqualTo(800L);

        CheckoutResponse paid = completePayPalCheckout(checkout.checkoutId());
        OrderViewResponse.Order paidOrder = paid.orders().getFirst();
        assertThat(paidOrder.state()).isEqualTo(OrderState.PAID);
        assertThat(jdbc.queryForObject(
                "SELECT gross_amount_won FROM settlement_journal WHERE checkout_id = ?",
                Long.class, checkout.checkoutId())).isEqualTo(800L);

        clock.set(endsAt);
        assertThat(products.findProduct(product.productId()).variants().getFirst().effectivePriceWon())
                .isEqualTo(1000);
        assertThat(jdbc.queryForObject(
                "SELECT unit_price_won FROM order_item WHERE order_item_id = ?", Long.class, orderItemId))
                .isEqualTo(800L);

        String refundBody = mockMvc.perform(post("/api/sellers/{sellerId}/orders/{orderId}/refund-records",
                        sellerId, paidOrder.orderId())
                        .header("Idempotency-Key", "sale-refund-" + paidOrder.orderId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"items":[{"orderItemId":"%s","quantity":1}]}
                                """.formatted(orderItemId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.refundAmountWon").value(800))
                .andReturn().getResponse().getContentAsString();
        RefundResponse.Refund refund = objectMapper.readValue(refundBody, RefundResponse.Refund.class);
        assertThat(jdbc.queryForObject(
                "SELECT gross_amount_won FROM settlement_journal WHERE source_refund_id = ?",
                Long.class, refund.refundId())).isEqualTo(800L);
        InventoryResponse.Pool restored = inventory.find(sellerId, skuId);
        assertThat(restored.available()).isEqualTo(1);
        assertThat(restored.reserved()).isZero();
        assertThat(restored.claimed()).isZero();
        assertConserved(restored);
    }





    @Test
    void concurrentFirstCartUpdatesAcrossSellersCreateOneBuyerCart() throws Exception {
        UUID firstSeller = sellers.createSeller().sellerId();
        UUID secondSeller = sellers.createSeller().sellerId();
        CatalogResponse.Product firstProduct = products.createProduct(firstSeller,
                new ProductRequest.CreateProduct("first-cart-race-a", null));
        CatalogResponse.Product secondProduct = products.createProduct(secondSeller,
                new ProductRequest.CreateProduct("first-cart-race-b", null));
        String skuId = "first-cart-race-" + UUID.randomUUID();
        products.registerSku(firstSeller, firstProduct.productId(),
                new ProductRequest.RegisterSellerSku(skuId, 100, 2));
        products.registerSku(secondSeller, secondProduct.productId(),
                new ProductRequest.RegisterSellerSku(skuId, 200, 2));
        String buyerRef = "first-cart-race-buyer-" + UUID.randomUUID();
        CyclicBarrier start = new CyclicBarrier(3);
        var workers = Executors.newFixedThreadPool(2);
        try {
            Future<CartResponse> firstUpdate = workers.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return carts.setItemQuantity(firstSeller, buyerRef, skuId, 1);
            });
            Future<CartResponse> secondUpdate = workers.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return carts.setItemQuantity(secondSeller, buyerRef, skuId, 1);
            });
            start.await(10, TimeUnit.SECONDS);
            firstUpdate.get(10, TimeUnit.SECONDS);
            secondUpdate.get(10, TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
        }

        CartResponse cart = carts.find(buyerRef);
        assertThat(cart.items()).hasSize(2);
        assertThat(cart.items()).extracting(item -> item.sellerId())
                .containsExactlyInAnyOrder(firstSeller, secondSeller);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM shopping_cart WHERE buyer_ref = ?", Integer.class, buyerRef)).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT count(*)
                FROM shopping_cart_item item
                JOIN shopping_cart cart ON cart.cart_id = item.cart_id
                WHERE cart.buyer_ref = ?
                """, Integer.class, buyerRef)).isEqualTo(2);
    }

    @Test
    void sellerCartCheckoutSnapshotsCurrentPriceAndReservesAllSkuLines() throws Exception {
        UUID sellerId = sellers.createSeller().sellerId();
        CatalogResponse.Product product = products.createProduct(sellerId, new ProductRequest.CreateProduct("cart-product", null));
        String firstSku = "cart-a-" + UUID.randomUUID();
        String secondSku = "cart-b-" + UUID.randomUUID();
        products.registerSku(sellerId, product.productId(), new ProductRequest.RegisterSellerSku(firstSku, 100, 4));
        products.registerSku(sellerId, product.productId(), new ProductRequest.RegisterSellerSku(secondSku, 200, 3));
        String buyerRef = "cart-buyer-" + UUID.randomUUID();

        mockMvc.perform(put("/api/buyers/{buyerRef}/cart/items/{sellerId}/{skuId}",
                        buyerRef, sellerId, firstSku)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"quantity":2}
                                """))
                .andExpect(status().isOk());
        mockMvc.perform(put("/api/buyers/{buyerRef}/cart/items/{sellerId}/{skuId}",
                        buyerRef, sellerId, secondSku)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"quantity":1}
                                """))
                .andExpect(status().isOk());

        products.updateSkuPrice(sellerId, product.productId(), firstSku, 125);
        String idempotencyKey = "cart-checkout-" + UUID.randomUUID();
        String checkoutJson = mockMvc.perform(post("/api/buyers/{buyerRef}/cart/checkout",
                        buyerRef)
                        .header("Idempotency-Key", idempotencyKey))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        CheckoutResponse checkout = objectMapper.readValue(checkoutJson, CheckoutResponse.class);
        OrderViewResponse.Order order = checkout.orders().getFirst();

        assertThat(order.source().name()).isEqualTo("CART");
        assertThat(order.campaignId()).isNull();
        assertThat(order.ticketId()).isNull();
        assertThat(order.totalPriceWon()).isEqualTo(450);
        assertThat(order.items()).extracting(item -> item.skuId()).containsExactly(firstSku, secondSku);
        assertThat(order.items()).extracting(item -> item.unitPriceWon()).containsExactly(125L, 200L);
        assertThat(order.items()).extracting(item -> item.quantity()).containsExactly(2, 1);
        assertThat(order.inventoryState()).isEqualTo(ReservationStatus.RESERVED);

        InventoryResponse.Pool firstStock = inventory.find(sellerId, firstSku);
        assertThat(firstStock.available()).isEqualTo(2);
        assertThat(firstStock.reserved()).isEqualTo(2);
        assertConserved(firstStock);
        InventoryResponse.Pool secondStock = inventory.find(sellerId, secondSku);
        assertThat(secondStock.available()).isEqualTo(2);
        assertThat(secondStock.reserved()).isEqualTo(1);
        assertConserved(secondStock);

        mockMvc.perform(get("/api/buyers/{buyerRef}/cart", buyerRef))
                .andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .contains("\"items\":[]"));
        mockMvc.perform(post("/api/buyers/{buyerRef}/cart/checkout", buyerRef)
                        .header("Idempotency-Key", idempotencyKey))
                .andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .contains(checkout.checkoutId().toString()));
        clock.advance(Duration.ofMinutes(11));
        orderServiceImpl.expireDueOrders();
    }

    @Test
    void cartCheckoutRollsBackEveryReservationWhenOneSkuIsUnavailable() throws Exception {
        UUID sellerId = sellers.createSeller().sellerId();
        CatalogResponse.Product product = products.createProduct(sellerId, new ProductRequest.CreateProduct("limited-cart", null));
        String availableSku = "available-" + UUID.randomUUID();
        String scarceSku = "scarce-" + UUID.randomUUID();
        products.registerSku(sellerId, product.productId(), new ProductRequest.RegisterSellerSku(availableSku, 100, 1));
        products.registerSku(sellerId, product.productId(), new ProductRequest.RegisterSellerSku(scarceSku, 200, 1));
        String buyerRef = "rollback-buyer-" + UUID.randomUUID();

        mockMvc.perform(put("/api/buyers/{buyerRef}/cart/items/{sellerId}/{skuId}",
                        buyerRef, sellerId, availableSku)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"quantity":1}
                                """))
                .andExpect(status().isOk());
        mockMvc.perform(put("/api/buyers/{buyerRef}/cart/items/{sellerId}/{skuId}",
                        buyerRef, sellerId, scarceSku)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"quantity":2}
                                """))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/buyers/{buyerRef}/cart/checkout", buyerRef)
                        .header("Idempotency-Key", "failed-checkout-" + UUID.randomUUID()))
                .andExpect(status().isConflict())
                .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .contains("\"code\":\"INSUFFICIENT_STOCK\""));

        assertThat(inventory.find(sellerId, availableSku).available()).isEqualTo(1);
        assertThat(inventory.find(sellerId, availableSku).reserved()).isZero();
        assertThat(inventory.find(sellerId, scarceSku).available()).isEqualTo(1);
        assertThat(inventory.find(sellerId, scarceSku).reserved()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM purchase_order WHERE buyer_ref = ?",
                Integer.class, buyerRef)).isZero();
        mockMvc.perform(get("/api/buyers/{buyerRef}/cart", buyerRef))
                .andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .contains(availableSku, scarceSku));
    }

    @Test
    void buyerWideCheckoutAllocatesSameSkuAcrossSellersAndClearsBuyerCart() throws Exception {
        UUID firstSeller = sellers.createSeller().sellerId();
        UUID secondSeller = sellers.createSeller().sellerId();
        CatalogResponse.Product firstProduct = products.createProduct(firstSeller, new ProductRequest.CreateProduct("same-sku-a", null));
        CatalogResponse.Product secondProduct = products.createProduct(secondSeller, new ProductRequest.CreateProduct("same-sku-b", null));
        String sku = "shared-" + UUID.randomUUID();
        products.registerSku(firstSeller, firstProduct.productId(), new ProductRequest.RegisterSellerSku(sku, 100, 2));
        products.registerSku(secondSeller, secondProduct.productId(), new ProductRequest.RegisterSellerSku(sku, 250, 3));
        String buyerRef = "multi-seller-" + UUID.randomUUID();
        for (UUID sellerId : List.of(firstSeller, secondSeller)) {
            mockMvc.perform(put("/api/buyers/{buyerRef}/cart/items/{sellerId}/{skuId}", buyerRef, sellerId, sku)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"quantity\":1}"))
                    .andExpect(status().isOk());
        }
        String json = mockMvc.perform(post("/api/buyers/{buyerRef}/cart/checkout", buyerRef)
                        .header("Idempotency-Key", "multi-" + UUID.randomUUID()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        CheckoutResponse checkout = objectMapper.readValue(json, CheckoutResponse.class);
        assertThat(checkout.orders()).hasSize(2);
        assertThat(checkout.orders()).extracting(OrderViewResponse.Order::items).hasSize(2);
        assertThat(jdbc.queryForList("SELECT seller_id FROM purchase_order WHERE checkout_id = ?", UUID.class,
                checkout.checkoutId())).containsExactlyInAnyOrder(firstSeller, secondSeller);
        assertThat(inventory.find(firstSeller, sku).reserved()).isEqualTo(1);
        assertThat(inventory.find(secondSeller, sku).reserved()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM purchase_order WHERE checkout_id = ?",
                Integer.class, checkout.checkoutId())).isEqualTo(2);
        assertThat(objectMapper.readTree(mockMvc.perform(get("/api/buyers/{buyerRef}/cart", buyerRef))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString())
                .path("items").size()).isZero();

        CheckoutResponse paid = completePayPalCheckout(checkout.checkoutId());
        assertThat(paid.paymentState()).isEqualTo(PaymentState.CAPTURED);
        assertThat(paid.orders()).allSatisfy(order -> {
            assertThat(order.state()).isEqualTo(OrderState.PAID);
            assertThat(order.paymentState()).isEqualTo(PaymentState.CAPTURED);
            assertThat(order.inventoryState()).isEqualTo(ReservationStatus.CLAIMED);
        });
        assertThat(inventory.find(firstSeller, sku).available()).isEqualTo(1);
        assertThat(inventory.find(secondSeller, sku).available()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_journal WHERE checkout_id = ?",
                Integer.class, checkout.checkoutId())).isEqualTo(1);
        UUID journalId = jdbc.queryForObject("SELECT journal_id FROM settlement_journal WHERE checkout_id = ?",
                UUID.class, checkout.checkoutId());
        // checkout 은 seller 별로 분개한다(수수료·보류율 기본 0 이므로 seller 몫 = gross).
        // journal 전체 합계는 여전히 총액 350 이고, 차변 합 = 대변 합이다.
        List<String> entries = jdbc.queryForList(
                "SELECT entry_side || ':' || amount_won FROM settlement_entry WHERE journal_id = ?",
                String.class, journalId);
        long debitTotal = jdbc.queryForObject(
                "SELECT COALESCE(SUM(amount_won),0) FROM settlement_entry "
                        + "WHERE journal_id = ? AND entry_side = 'DEBIT'", Long.class, journalId);
        long creditTotal = jdbc.queryForObject(
                "SELECT COALESCE(SUM(amount_won),0) FROM settlement_entry "
                        + "WHERE journal_id = ? AND entry_side = 'CREDIT'", Long.class, journalId);
        assertThat(entries).hasSize(4);
        assertThat(debitTotal).isEqualTo(350L);
        assertThat(creditTotal).isEqualTo(350L);
        List<Map<String, Object>> allocations = jdbc.queryForList(
                "SELECT seller_id, amount_won FROM settlement_seller_allocation " +
                        "WHERE journal_id = ? ORDER BY allocation_ordinal", journalId);
        assertThat(allocations).hasSize(2);
        List<UUID> sellerOrder = Stream.of(firstSeller, secondSeller).sorted().toList();
        assertThat(allocations).extracting(row -> row.get("seller_id")).containsExactlyElementsOf(sellerOrder);
        assertThat(allocations.stream().mapToLong(row -> ((Number) row.get("amount_won")).longValue()).sum())
                .isEqualTo(checkout.totalWon());
        assertThat(allocations.stream().map(row -> ((Number) row.get("amount_won")).longValue()).toList())
                .containsExactly(sellerOrder.getFirst().equals(firstSeller) ? 100L : 250L,
                        sellerOrder.getLast().equals(firstSeller) ? 100L : 250L);
    }

    @Test
    void unknownMultiSellerCheckoutHoldsEveryReservationAndReconcilesSameAttempt() throws Exception {
        UUID firstSeller = sellers.createSeller().sellerId();
        UUID secondSeller = sellers.createSeller().sellerId();
        CatalogResponse.Product firstProduct = products.createProduct(firstSeller,
                new ProductRequest.CreateProduct("unknown-multi-a", null));
        CatalogResponse.Product secondProduct = products.createProduct(secondSeller,
                new ProductRequest.CreateProduct("unknown-multi-b", null));
        String sku = "unknown-multi-" + UUID.randomUUID();
        products.registerSku(firstSeller, firstProduct.productId(),
                new ProductRequest.RegisterSellerSku(sku, 100, 2));
        products.registerSku(secondSeller, secondProduct.productId(),
                new ProductRequest.RegisterSellerSku(sku, 250, 3));
        String buyerRef = "unknown-multi-buyer-" + UUID.randomUUID();
        for (UUID sellerId : List.of(firstSeller, secondSeller)) {
            mockMvc.perform(put("/api/buyers/{buyerRef}/cart/items/{sellerId}/{skuId}",
                    buyerRef, sellerId, sku)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"quantity\":1}"))
                    .andExpect(status().isOk());
        }
        CheckoutResponse checkout = objectMapper.readValue(mockMvc.perform(
                post("/api/buyers/{buyerRef}/cart/checkout", buyerRef)
                        .header("Idempotency-Key", "unknown-multi-" + UUID.randomUUID()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(),
                CheckoutResponse.class);
        assertThat(checkout.orders()).hasSize(2);

        CheckoutResponse unknown = objectMapper.readValue(mockMvc.perform(
                post("/api/checkouts/{checkoutId}/payment", checkout.checkoutId()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(),
                CheckoutResponse.class);
        assertThat(unknown.state().name()).isEqualTo("PAYMENT_PENDING");
        assertThat(unknown.paymentState()).isEqualTo(PaymentState.AUTHORIZATION_PENDING);
        assertThat(unknown.paymentAttemptId()).isNotNull();
        List<OrderViewResponse.Order> unknownOrders = unknown.orders();
        assertThat(unknownOrders).hasSize(2);
        assertThat(unknownOrders).allSatisfy(order -> {
            assertThat(order.state()).isEqualTo(OrderState.PAYMENT_PENDING);
            assertThat(order.paymentAttemptId()).isEqualTo(unknown.paymentAttemptId());
            assertThat(order.inventoryState()).isEqualTo(ReservationStatus.RESERVED);
        });
        for (UUID sellerId : List.of(firstSeller, secondSeller)) {
            InventoryResponse.Pool held = inventory.find(sellerId, sku);
            assertThat(held.reserved()).isEqualTo(1);
            assertThat(held.claimed()).isZero();
            assertConserved(held);
        }
        clock.advance(Duration.ofMinutes(11));
        checkoutLifecycle.expireDueCheckouts();
        CheckoutResponse heldCheckout = checkoutLifecycle.find(checkout.checkoutId());
        assertThat(heldCheckout.state()).isEqualTo(BuyerCheckoutState.PAYMENT_PENDING);
        for (UUID sellerId : List.of(firstSeller, secondSeller)) {
            assertThat(inventory.find(sellerId, sku).reserved()).isEqualTo(1);
        }


        String providerOrderId = unknown.paymentApprovalUrl()
                .substring(unknown.paymentApprovalUrl().lastIndexOf('/') + 1);
        CheckoutResponse recovered = checkoutLifecycle.completeApproval(checkout.checkoutId(), providerOrderId);
        assertThat(recovered.state().name()).isEqualTo("PAID");
        assertThat(recovered.paymentState()).isEqualTo(PaymentState.CAPTURED);
        assertThat(recovered.paymentAttemptId()).isEqualTo(unknown.paymentAttemptId());
        assertThat(recovered.orders()).hasSize(2);
        assertThat(recovered.orders()).allSatisfy(order -> {
            assertThat(order.state()).isEqualTo(OrderState.PAID);
            assertThat(order.paymentAttemptId()).isEqualTo(unknown.paymentAttemptId());
            assertThat(order.inventoryState()).isEqualTo(ReservationStatus.CLAIMED);
        });
        for (UUID sellerId : List.of(firstSeller, secondSeller)) {
            InventoryResponse.Pool claimed = inventory.find(sellerId, sku);
            assertThat(claimed.available()).isEqualTo(sellerId.equals(firstSeller) ? 1 : 2);
            assertThat(claimed.reserved()).isZero();
            assertThat(claimed.claimed()).isEqualTo(1);
            assertConserved(claimed);
        }
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM settlement_journal WHERE checkout_id = ?",
                Integer.class, checkout.checkoutId())).isEqualTo(1);
        for (OrderViewResponse.Order order : recovered.orders()) {
            assertThat(jdbc.queryForObject(
                    "SELECT COUNT(*) FROM settlement_seller_allocation WHERE order_id = ?",
                    Integer.class, order.orderId())).isEqualTo(1);
        }
    }
    @Test
    void concurrentSameKeyCartCheckoutCreatesOneCheckoutAndReservation() throws Exception {
        UUID sellerId = sellers.createSeller().sellerId();
        String skuId = "same-key-checkout-" + UUID.randomUUID();
        registerProductSku(sellerId, skuId, 100, 2);
        String buyerRef = "same-key-checkout-buyer-" + UUID.randomUUID();
        carts.setItemQuantity(sellerId, buyerRef, skuId, 1);
        String idempotencyKey = "same-key-checkout-" + UUID.randomUUID();
        CyclicBarrier start = new CyclicBarrier(2);

        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<CheckoutResponse> firstAttempt = executor.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return cartCheckouts.checkout(buyerRef, idempotencyKey);
            });
            Future<CheckoutResponse> secondAttempt = executor.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return cartCheckouts.checkout(buyerRef, idempotencyKey);
            });

            CheckoutResponse first = firstAttempt.get(20, TimeUnit.SECONDS);
            CheckoutResponse second = secondAttempt.get(20, TimeUnit.SECONDS);
            assertThat(second.checkoutId()).isEqualTo(first.checkoutId());
            assertThat(second.orders()).extracting(OrderViewResponse.Order::orderId)
                    .containsExactlyElementsOf(first.orders().stream().map(OrderViewResponse.Order::orderId).toList());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM buyer_checkout WHERE buyer_ref = ?",
                    Integer.class, buyerRef)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM purchase_order WHERE checkout_id = ?",
                    Integer.class, first.checkoutId())).isEqualTo(1);
            OrderViewResponse.Order order = first.orders().getFirst();
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM inventory_reservation WHERE order_id = ? AND status = 'RESERVED'",
                    Integer.class, order.orderId())).isEqualTo(1);
            assertThat(carts.find(buyerRef).items()).isEmpty();

            InventoryResponse.Pool stock = inventory.find(sellerId, skuId);
            assertThat(stock.available()).isEqualTo(1);
            assertThat(stock.reserved()).isEqualTo(1);
            assertThat(stock.claimed()).isZero();
            assertConserved(stock);
        }
    }

    @Test
    void buyerCheckoutReplayRequiresUnchangedCartFacts() throws Exception {
        UUID sellerId = sellers.createSeller().sellerId();
        CatalogResponse.Product product = products.createProduct(sellerId, new ProductRequest.CreateProduct("checkout-idempotency", null));
        String skuId = "idempotent-" + UUID.randomUUID();
        products.registerSku(sellerId, product.productId(), new ProductRequest.RegisterSellerSku(skuId, 150, 4));
        String buyerRef = "checkout-idempotency-" + UUID.randomUUID();
        String idempotencyKey = "buyer-checkout-" + UUID.randomUUID();
        mockMvc.perform(put("/api/buyers/{buyerRef}/cart/items/{sellerId}/{skuId}", buyerRef, sellerId, skuId)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"quantity\":1}"))
                .andExpect(status().isOk());

        CheckoutResponse first = objectMapper.readValue(mockMvc.perform(
                post("/api/buyers/{buyerRef}/cart/checkout", buyerRef).header("Idempotency-Key", idempotencyKey))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), CheckoutResponse.class);
        mockMvc.perform(put("/api/buyers/{buyerRef}/cart/items/{sellerId}/{skuId}", buyerRef, sellerId, skuId)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"quantity\":1}"))
                .andExpect(status().isOk());
        CheckoutResponse replay = objectMapper.readValue(mockMvc.perform(
                post("/api/buyers/{buyerRef}/cart/checkout", buyerRef).header("Idempotency-Key", idempotencyKey))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), CheckoutResponse.class);
        assertThat(replay.checkoutId()).isEqualTo(first.checkoutId());
        assertThat(replay.orders()).extracting(OrderViewResponse.Order::orderId)
                .containsExactlyElementsOf(first.orders().stream().map(OrderViewResponse.Order::orderId).toList());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM purchase_order WHERE checkout_id = ?",
                Integer.class, first.checkoutId())).isEqualTo(1);

        mockMvc.perform(put("/api/buyers/{buyerRef}/cart/items/{sellerId}/{skuId}", buyerRef, sellerId, skuId)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"quantity\":2}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/buyers/{buyerRef}/cart/checkout", buyerRef)
                        .header("Idempotency-Key", idempotencyKey))
                .andExpect(status().isConflict());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM buyer_checkout WHERE buyer_ref = ?",
                Integer.class, buyerRef)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM purchase_order WHERE buyer_ref = ?",
                Integer.class, buyerRef)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_attempt WHERE order_id = ?",
                Integer.class, first.orders().getFirst().orderId())).isZero();
        assertThat(inventory.find(sellerId, skuId).reserved()).isEqualTo(1);
        assertThat(inventory.find(sellerId, skuId).available()).isEqualTo(3);
    }

    @Test
    void cartCancellationIsIdempotentAndReleasesEverySkuOnce() throws Exception {
        UUID sellerId = sellers.createSeller().sellerId();
        CatalogResponse.Product product = products.createProduct(sellerId, new ProductRequest.CreateProduct("cancel-cart", null));
        String firstSku = "cancel-a-" + UUID.randomUUID();
        String secondSku = "cancel-b-" + UUID.randomUUID();
        products.registerSku(sellerId, product.productId(), new ProductRequest.RegisterSellerSku(firstSku, 100, 4));
        products.registerSku(sellerId, product.productId(), new ProductRequest.RegisterSellerSku(secondSku, 200, 3));
        String buyerRef = "cancel-buyer-" + UUID.randomUUID();

        mockMvc.perform(put("/api/buyers/{buyerRef}/cart/items/{sellerId}/{skuId}",
                        buyerRef, sellerId, firstSku)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"quantity":2}
                                """))
                .andExpect(status().isOk());
        mockMvc.perform(put("/api/buyers/{buyerRef}/cart/items/{sellerId}/{skuId}",
                        buyerRef, sellerId, secondSku)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"quantity":1}
                                """))
                .andExpect(status().isOk());
        String checkoutJson = mockMvc.perform(post("/api/buyers/{buyerRef}/cart/checkout",
                        buyerRef)
                        .header("Idempotency-Key", "cancel-checkout-" + UUID.randomUUID()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        CheckoutResponse checkout = objectMapper.readValue(checkoutJson, CheckoutResponse.class);
        OrderViewResponse.Order order = checkout.orders().getFirst();
        CheckoutResponse pending = objectMapper.readValue(mockMvc.perform(
                post("/api/checkouts/{checkoutId}/payment", checkout.checkoutId()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), CheckoutResponse.class);
        assertThat(pending.paymentState()).isEqualTo(PaymentState.AUTHORIZATION_PENDING);
        assertThat(pending.paymentAttemptId()).isNotNull();

        for (int attempt = 0; attempt < 2; attempt++) {
            mockMvc.perform(post("/api/checkouts/{checkoutId}/cancel", checkout.checkoutId())
                            .header("Idempotency-Key", "cart-cancel-" + checkout.checkoutId()))
                    .andExpect(status().isOk())
                    .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                            .contains("\"state\":\"CANCELLED\"", "\"paymentState\":\"VOIDED\""));
        }

        CheckoutResponse cancelled = objectMapper.readValue(mockMvc.perform(
                get("/api/checkouts/{checkoutId}", checkout.checkoutId()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), CheckoutResponse.class);
        assertThat(cancelled.state().name()).isEqualTo("CANCELLED");
        assertThat(cancelled.paymentAttemptId()).isEqualTo(pending.paymentAttemptId());
        assertThat(cancelled.paymentState()).isEqualTo(PaymentState.VOIDED);
        assertThat(inventory.findReservations(order.orderId()))
                .extracting(InventoryResponse.Reservation::status)
                .containsExactly(ReservationStatus.RELEASED, ReservationStatus.RELEASED);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_attempt WHERE checkout_id = ?",
                Integer.class, checkout.checkoutId())).isEqualTo(1);
        assertThat(orders.find(order.orderId()).state()).isEqualTo(OrderState.CANCELLED);
        assertInventoryRestored(sellerId, firstSku, 4);
        assertInventoryRestored(sellerId, secondSku, 3);
    }

    @Test
    void percentEncodedRouteLiteralsStillRequireSellerOwnership() throws Exception {
        UUID sellerId = sellers.createSeller().sellerId();
        String skuId = "encoded-owner-" + UUID.randomUUID();
        registerProductSku(sellerId, skuId, 100, 1);
        AdmissionResponse.Campaign campaign = campaigns.create(new AdmissionRequest.CreateCampaign(sellerId, skuId, Duration.ofMinutes(5)));
        authenticateBuyer(createBuyerAccount("encoded-owner-" + UUID.randomUUID() + "@example.com"));

        mockMvc.perform(get("/api/sellers/{sellerId}/products", sellerId))
                .andExpect(status().isForbidden());
        mockMvc.perform(get(URI.create("/api/%73ellers/" + sellerId + "/products")))
                .andExpect(status().isForbidden());
        mockMvc.perform(post(URI.create("/api/campaigns/" + campaign.campaignId() + "/%6Fpen")))
                .andExpect(status().isForbidden());
        assertThat(campaigns.find(campaign.campaignId()).status()).isEqualTo(campaign.status());
    }

    @Test
    void anonymousPayPalCancellationRequiresMatchingPersistedState() throws Exception {
        UUID sellerId = sellers.createSeller().sellerId();
        CatalogResponse.Product product = products.createProduct(sellerId, new ProductRequest.CreateProduct("cancel-callback", null));
        String sku = "cancel-callback-" + UUID.randomUUID();
        products.registerSku(sellerId, product.productId(), new ProductRequest.RegisterSellerSku(sku, 100, 2));
        String buyerRef = "cancel-callback-buyer-" + UUID.randomUUID();
        mockMvc.perform(put("/api/buyers/{buyerRef}/cart/items/{sellerId}/{skuId}", buyerRef, sellerId, sku)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"quantity\":1}"))
                .andExpect(status().isOk());

        CheckoutResponse checkout = objectMapper.readValue(mockMvc.perform(
                post("/api/buyers/{buyerRef}/cart/checkout", buyerRef)
                        .header("Idempotency-Key", "cancel-callback-" + UUID.randomUUID()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), CheckoutResponse.class);
        assertThat(checkout.state()).isEqualTo(BuyerCheckoutState.RESERVED);
        OrderViewResponse.Order order = checkout.orders().getFirst();
        assertThat(inventory.find(sellerId, sku).reserved()).isEqualTo(1);

        CheckoutResponse pending = objectMapper.readValue(mockMvc.perform(
                post("/api/checkouts/{checkoutId}/payment", checkout.checkoutId()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), CheckoutResponse.class);
        String callbackState = paypalCheckoutCancelStateFromCreateOrderRequest();
        PaymentResponse persistedPayment = payments.findCheckout(checkout.checkoutId());
        assertThat(persistedPayment.providerOrderId()).isNotBlank();
        assertThat(persistedPayment.checkoutId()).isEqualTo(checkout.checkoutId());
        assertThat(pending.state()).isEqualTo(BuyerCheckoutState.PAYMENT_PENDING);
        assertThat(pending.paymentState()).isEqualTo(PaymentState.AUTHORIZATION_PENDING);

        mockMvc.perform(get("/api/checkouts/{checkoutId}/payment/cancel", checkout.checkoutId())
                        .param("state", callbackState + "-mismatch"))
                .andExpect(status().isBadRequest());
        assertCancellationCallbackDidNotChangeState(checkout.checkoutId(), pending, order, sellerId, sku,
                persistedPayment);

        mockMvc.perform(get("/api/checkouts/{checkoutId}/payment/cancel", checkout.checkoutId()))
                .andExpect(status().isBadRequest());
        assertCancellationCallbackDidNotChangeState(checkout.checkoutId(), pending, order, sellerId, sku,
                persistedPayment);

        CheckoutResponse cancelled = objectMapper.readValue(mockMvc.perform(
                get("/api/checkouts/{checkoutId}/payment/cancel", checkout.checkoutId())
                        .param("state", callbackState))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), CheckoutResponse.class);
        assertThat(cancelled.state()).isEqualTo(BuyerCheckoutState.CANCELLED);
        assertThat(cancelled.paymentAttemptId()).isEqualTo(pending.paymentAttemptId());
        assertThat(inventory.findReservations(order.orderId()))
                .extracting(InventoryResponse.Reservation::status).containsOnly(ReservationStatus.RELEASED);
        assertThat(inventory.find(sellerId, sku).reserved()).isZero();

        CheckoutResponse replay = objectMapper.readValue(mockMvc.perform(
                get("/api/checkouts/{checkoutId}/payment/cancel", checkout.checkoutId())
                        .param("state", callbackState))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), CheckoutResponse.class);
        assertThat(replay.state()).isEqualTo(BuyerCheckoutState.CANCELLED);
        assertThat(inventory.find(sellerId, sku).reserved()).isZero();
    }

    private String paypalCheckoutCancelStateFromCreateOrderRequest() throws Exception {
        String createOrderRequestBody = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            var request = takePayPalRequest();
            assertThat(request).isNotNull();
            if ("/v2/checkout/orders".equals(request.getPath())) {
                createOrderRequestBody = request.getBody().readUtf8();
                break;
            }
        }
        assertThat(createOrderRequestBody).isNotNull();
        String cancelUrl = objectMapper.readTree(createOrderRequestBody)
                .path("payment_source").path("paypal").path("experience_context").path("cancel_url").asString();
        String state = UriComponentsBuilder.fromUriString(cancelUrl).build()
                .getQueryParams().getFirst("state");
        assertThat(state).isNotBlank();
        return state;
    }

    private void assertCancellationCallbackDidNotChangeState(UUID checkoutId, CheckoutResponse pending,
            OrderViewResponse.Order order, UUID sellerId, String sku, PaymentResponse persistedPayment) {
        CheckoutResponse unchanged = checkoutLifecycle.find(checkoutId);
        assertThat(unchanged.state()).isEqualTo(BuyerCheckoutState.PAYMENT_PENDING);
        assertThat(unchanged.paymentState()).isEqualTo(PaymentState.AUTHORIZATION_PENDING);
        assertThat(unchanged.paymentAttemptId()).isEqualTo(pending.paymentAttemptId());
        assertThat(unchanged.orders()).extracting(OrderViewResponse.Order::state).containsOnly(OrderState.PAYMENT_PENDING);
        assertThat(unchanged.orders()).extracting(OrderViewResponse.Order::inventoryState)
                .containsOnly(ReservationStatus.RESERVED);
        assertThat(inventory.findReservations(order.orderId()))
                .extracting(InventoryResponse.Reservation::status).containsOnly(ReservationStatus.RESERVED);
        assertThat(inventory.find(sellerId, sku).reserved()).isEqualTo(1);
        PaymentResponse currentPayment = payments.findCheckout(checkoutId);
        assertThat(currentPayment.state()).isEqualTo(PaymentState.AUTHORIZATION_PENDING);
        assertThat(currentPayment.attemptId()).isEqualTo(persistedPayment.attemptId());
        assertThat(currentPayment.providerOrderId()).isEqualTo(persistedPayment.providerOrderId());
    }




    private AdmissionResponse.Campaign openCampaign(int initialStock, int maxActiveCheckouts, Duration ticketTtl) {
        UUID sellerId = sellers.createSeller().sellerId();
        String skuId = "sku-" + UUID.randomUUID();
        registerProductSku(sellerId, skuId, 100, initialStock);
        admission.configureSellerSkuPolicy(new AdmissionRequest.ConfigureSellerSkuPolicy(sellerId, skuId, maxActiveCheckouts));
        return openCampaign(sellerId, skuId, ticketTtl);
    }

    private AdmissionResponse.Campaign openCampaign(UUID sellerId, String skuId, Duration ticketTtl) {
        AdmissionResponse.Campaign campaign = campaigns.create(new AdmissionRequest.CreateCampaign(sellerId, skuId, ticketTtl));
        return campaigns.open(campaign.campaignId());
    }
    private CatalogResponse.Product registerProductSku(UUID sellerId, String skuId, long priceWon, int initialStock) {
        CatalogResponse.Product product = products.createProduct(sellerId, new ProductRequest.CreateProduct("Product " + skuId, null));
        products.registerSku(sellerId, product.productId(), new ProductRequest.RegisterSellerSku(skuId, priceWon, initialStock));
        return product;
    }

    private AdmissionResponse.QueueTicket join(AdmissionResponse.Campaign campaign, String buyerRef, String key) {
        return admission.join(new AdmissionRequest.JoinQueue(campaign.campaignId(), campaign.skuId(), buyerRef, key));
    }

    private static void assertUuidV7(UUID id) {
        assertThat(id).isNotNull();
        assertThat(id.version()).isEqualTo(7);
    }

    private static void assertConserved(InventoryResponse.Pool stock) {
        assertThat(stock.available() + stock.reserved() + stock.claimed()).isEqualTo(stock.initialCapacity());
    }
    private void assertInventoryRestored(UUID sellerId, String skuId, int initialStock) {
        InventoryResponse.Pool stock = inventory.find(sellerId, skuId);
        assertThat(stock.available()).isEqualTo(initialStock);
        assertThat(stock.reserved()).isZero();
        assertThat(stock.claimed()).isZero();
        assertConserved(stock);
    }

    @TestConfiguration
    static class ClockConfiguration {
        @Bean
        @Primary
        AdjustableClock adjustableClock() {
            return new AdjustableClock();
        }

        @Bean
        @Primary
        AccountEmailSender testAccountEmailSender() {
            return TEST_ACCOUNT_EMAIL_SENDER;
        }
    }

    static final class TestAccountEmailSender implements AccountEmailSender {
        private final ConcurrentLinkedQueue<String> verificationTokens = new ConcurrentLinkedQueue<>();
        private final ConcurrentLinkedQueue<String> passwordResetTokens = new ConcurrentLinkedQueue<>();

        @Override
        public void sendVerification(String email, String token) {
            verificationTokens.add(token);
        }

        @Override
        public void sendPasswordReset(String email, String token) {
            passwordResetTokens.add(token);
        }
    }

    static final class AdjustableClock extends Clock {
        private final AtomicReference<Instant> current = new AtomicReference<>(Instant.parse("2026-11-02T00:00:00Z"));

        void set(Instant instant) { current.set(instant); }
        void advance(Duration duration) { current.updateAndGet(instant -> instant.plus(duration)); }
        @Override public Instant instant() { return current.get(); }
        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
    }
}
