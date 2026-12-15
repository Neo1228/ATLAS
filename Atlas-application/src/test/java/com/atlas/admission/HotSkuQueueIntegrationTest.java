package com.atlas.admission;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.atlas.admission.dto.request.AdmissionRequest;
import com.atlas.admission.dto.response.AdmissionResponse;
import com.atlas.admission.exception.AdmissionException;
import com.atlas.admission.model.TicketStatus;
import com.atlas.admission.config.AdmissionLimits;
import com.atlas.admission.service.AdmissionService;
import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.inventory.exception.InventoryException;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.service.CartCheckoutService;
import com.atlas.order.service.CartService;
import com.atlas.support.SharedPostgresContainer;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 재고가 적은 핫 SKU를 Campaign 없이 admission queue로 보내는 경로(ADR-0124, EXP-138).
 *
 * <p>gate가 없으면 장바구니 checkout이 바로 주문·예약 행을 만들고 재고 경합을 한다. hot으로 표시된 SKU는
 * ticket이 없거나 대기 중이면 429로 거절하고, slot을 쥔 ticket만 checkout을 진행한다. 실패한 checkout은
 * ticket을 소모하지 않아 같은 ticket으로 다시 시도할 수 있다.
 */
@Testcontainers
@AutoConfigureMockMvc(addFilters = false)
@SpringBootTest
class HotSkuQueueIntegrationTest {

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
        properties.add("atlas.admission.default-ticket-ttl", () -> "PT1H");
        properties.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.account.mfa.encryption-key",
                () -> Base64.getEncoder().encodeToString(new byte[32]));
        properties.add("atlas.account.notification.outbox.enabled", () -> "false");
    }

    @Autowired private SellerService sellers;
    @Autowired private ProductService products;
    @Autowired private CartService carts;
    @Autowired private CartCheckoutService checkouts;
    @Autowired private AdmissionService admission;
    @Autowired private AdmissionLimits admissionLimits;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mockMvc;

    @Test
    void hotSkuCheckoutWithoutTicketLeavesNoCheckoutRows() {
        HotSku hot = hotSku(100, 10);
        String buyer = "hot-no-ticket-" + UUID.randomUUID();
        carts.setItemQuantity(hot.sellerId(), buyer, hot.skuId(), 1);

        assertThatThrownBy(() -> checkouts.checkout(buyer, key()))
                .isInstanceOfSatisfying(AdmissionException.class,
                        exception -> assertThat(exception.code()).isEqualTo(AdmissionException.Code.QUEUE_REQUIRED));
        assertThat(buyerCheckoutCount(buyer)).isZero();
        assertThat(orderCount(buyer)).isZero();
        assertThat(reservationCount(hot.sellerId(), hot.skuId())).isZero();
    }

    @Test
    void activeTicketCheckoutPromotesTheNextWaiter() {
        HotSku hot = hotSku(100, 1);
        String firstBuyer = "hot-active-" + UUID.randomUUID();
        AdmissionResponse.SellerSkuQueueTicket first = join(hot, firstBuyer);
        String waitingBuyer = "hot-waiting-" + UUID.randomUUID();
        AdmissionResponse.SellerSkuQueueTicket second = join(hot, waitingBuyer);
        assertThat(first.status()).isEqualTo(TicketStatus.CHECKOUT_ACTIVE);
        assertThat(second.status()).isEqualTo(TicketStatus.WAITING);
        assertThat(second.position()).isEqualTo(1);
        assertThat(second.estimatedWaitSeconds()).isEqualTo(hot.ticketTtl().toSeconds());

        carts.setItemQuantity(hot.sellerId(), waitingBuyer, hot.skuId(), 1);
        assertThatThrownBy(() -> checkouts.checkout(waitingBuyer, key(), List.of(),
                second.ticketId().toString()))
                .isInstanceOfSatisfying(AdmissionException.class, exception -> {
                    assertThat(exception.code()).isEqualTo(AdmissionException.Code.QUEUE_WAITING);
                    assertThat(exception.retryAfterSeconds()).isPositive();
                });
        assertThat(buyerCheckoutCount(waitingBuyer)).isZero();

        carts.setItemQuantity(hot.sellerId(), firstBuyer, hot.skuId(), 1);
        CheckoutResponse checkout = checkouts.checkout(firstBuyer, key(), List.of(),
                first.ticketId().toString());
        assertThat(checkout.orders()).hasSize(1);
        assertThat(admission.findSellerSkuTicket(hot.sellerId(), hot.skuId(), first.ticketId()).status())
                .isEqualTo(TicketStatus.CHECKOUT_SUBMITTED);
        AdmissionResponse.SellerSkuQueueTicket promoted =
                admission.findSellerSkuTicket(hot.sellerId(), hot.skuId(), second.ticketId());
        assertThat(promoted.status()).isEqualTo(TicketStatus.CHECKOUT_ACTIVE);

        CheckoutResponse secondCheckout = checkouts.checkout(waitingBuyer, key(), List.of(),
                second.ticketId().toString());
        assertThat(secondCheckout.orders()).hasSize(1);
    }

    @Test
    void anotherBuyerCannotUseTheTicket() {
        HotSku hot = hotSku(100, 1);
        String ticketOwner = "hot-owner-" + UUID.randomUUID();
        AdmissionResponse.SellerSkuQueueTicket ticket = join(hot, ticketOwner);
        String otherBuyer = "hot-thief-" + UUID.randomUUID();
        carts.setItemQuantity(hot.sellerId(), otherBuyer, hot.skuId(), 1);

        assertThatThrownBy(() -> checkouts.checkout(otherBuyer, key(), List.of(),
                ticket.ticketId().toString()))
                .isInstanceOfSatisfying(AdmissionException.class,
                        exception -> assertThat(exception.code())
                                .isEqualTo(AdmissionException.Code.TICKET_NOT_FOUND));
        assertThat(buyerCheckoutCount(otherBuyer)).isZero();
        assertThat(admission.findSellerSkuTicket(hot.sellerId(), hot.skuId(), ticket.ticketId()).status())
                .isEqualTo(TicketStatus.CHECKOUT_ACTIVE);
    }

    @Test
    void joinRejectsTicketsThatCannotBeServedWithinTheTicketTtl() {
        HotSku hot = hotSku(100, 2);
        for (int index = 0; index < 4; index++) {
            join(hot, "hot-bounded-" + index + "-" + UUID.randomUUID());
        }
        long before = ticketCount(hot);
        assertThatThrownBy(() -> join(hot, "hot-overflow-" + UUID.randomUUID()))
                .isInstanceOfSatisfying(AdmissionException.class, exception -> {
                    assertThat(exception.code()).isEqualTo(AdmissionException.Code.QUEUE_FULL);
                    assertThat(exception.retryAfterSeconds()).isEqualTo(hot.ticketTtl().toSeconds());
                });
        assertThat(ticketCount(hot)).isEqualTo(before);
    }

    @Test
    void failedInventoryCheckoutKeepsTheTicketSlot() {
        HotSku hot = hotSku(0, 1);
        String buyer = "hot-empty-" + UUID.randomUUID();
        AdmissionResponse.SellerSkuQueueTicket ticket = join(hot, buyer);
        carts.setItemQuantity(hot.sellerId(), buyer, hot.skuId(), 1);

        assertThatThrownBy(() -> checkouts.checkout(buyer, key(), List.of(),
                ticket.ticketId().toString()))
                .isInstanceOfSatisfying(InventoryException.class,
                        exception -> assertThat(exception.code())
                                .isEqualTo(InventoryException.Code.INSUFFICIENT_STOCK));
        AdmissionResponse.SellerSkuQueueTicket after =
                admission.findSellerSkuTicket(hot.sellerId(), hot.skuId(), ticket.ticketId());
        assertThat(after.status()).isEqualTo(TicketStatus.CHECKOUT_ACTIVE);
        assertThat(after.checkoutSlotHeld()).isTrue();
    }

    @Test
    void httpCheckoutUsesTheQueueContract() throws Exception {
        HotSku hot = hotSku(100, 1);
        String activeBuyer = "http-ok-" + UUID.randomUUID();
        AdmissionResponse.SellerSkuQueueTicket active = join(hot, activeBuyer);
        String waitingBuyer = "http-waiting-" + UUID.randomUUID();
        AdmissionResponse.SellerSkuQueueTicket waiting = join(hot, waitingBuyer);

        String noTicketBuyer = "http-no-ticket-" + UUID.randomUUID();
        carts.setItemQuantity(hot.sellerId(), noTicketBuyer, hot.skuId(), 1);
        carts.setItemQuantity(hot.sellerId(), waitingBuyer, hot.skuId(), 1);
        mockMvc.perform(post("/api/buyers/{buyerRef}/cart/checkout", noTicketBuyer)
                        .header("Idempotency-Key", key()))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "5"))
                .andExpect(jsonPath("$.code").value("QUEUE_REQUIRED"));

        mockMvc.perform(post("/api/buyers/{buyerRef}/cart/checkout", waitingBuyer)
                        .header("Idempotency-Key", key())
                        .header("X-Atlas-Queue-Ticket", waiting.ticketId().toString()))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("QUEUE_WAITING"));

        carts.setItemQuantity(hot.sellerId(), activeBuyer, hot.skuId(), 1);
        mockMvc.perform(post("/api/buyers/{buyerRef}/cart/checkout", activeBuyer)
                        .header("Idempotency-Key", key())
                        .header("X-Atlas-Queue-Ticket", active.ticketId().toString())
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orders.length()").value(1));
    }

    @Test
    void repeatBuyerWaitsBehindFirstTurnBuyerInTheSameWave() {
        HotSku hot = hotSku(100, 2);
        String firstBuyer = "hot-repeat-a-" + UUID.randomUUID();
        AdmissionResponse.SellerSkuQueueTicket first = join(hot, firstBuyer);
        String secondBuyer = "hot-repeat-b-" + UUID.randomUUID();
        AdmissionResponse.SellerSkuQueueTicket second = join(hot, secondBuyer);
        join(hot, "hot-repeat-c-" + UUID.randomUUID());

        carts.setItemQuantity(hot.sellerId(), firstBuyer, hot.skuId(), 1);
        checkouts.checkout(firstBuyer, key(), List.of(), first.ticketId().toString());

        AdmissionResponse.SellerSkuQueueTicket repeat = join(hot, firstBuyer);
        String newBuyer = "hot-repeat-d-" + UUID.randomUUID();
        AdmissionResponse.SellerSkuQueueTicket firstTurn = join(hot, newBuyer);
        AdmissionResponse.SellerSkuQueueTicket repeatAfterJoin =
                admission.findSellerSkuTicket(hot.sellerId(), hot.skuId(), repeat.ticketId());
        assertThat(repeatAfterJoin.status()).isEqualTo(TicketStatus.WAITING);
        assertThat(firstTurn.status()).isEqualTo(TicketStatus.WAITING);
        assertThat(firstTurn.position()).isEqualTo(1);
        assertThat(repeatAfterJoin.position()).isEqualTo(2);

        carts.setItemQuantity(hot.sellerId(), secondBuyer, hot.skuId(), 1);
        checkouts.checkout(secondBuyer, key(), List.of(), second.ticketId().toString());
        assertThat(admission.findSellerSkuTicket(hot.sellerId(), hot.skuId(), firstTurn.ticketId()).status())
                .isEqualTo(TicketStatus.CHECKOUT_ACTIVE);
        assertThat(admission.findSellerSkuTicket(hot.sellerId(), hot.skuId(), repeat.ticketId()).status())
                .isEqualTo(TicketStatus.WAITING);
    }

    @Test
    void idempotentReplayStillReturnsTheTicketAfterTheSkuIsNoLongerHot() {
        HotSku hot = hotSku(100, 1);
        String buyer = "hot-replay-" + UUID.randomUUID();
        String key = key();
        AdmissionResponse.SellerSkuQueueTicket first = admission.joinSellerSkuQueue(
                new AdmissionRequest.JoinSellerSkuQueue(hot.sellerId(), hot.skuId(), buyer, key));
        admission.markHotSku(hot.sellerId(), hot.skuId(), false);

        AdmissionResponse.SellerSkuQueueTicket replay = admission.joinSellerSkuQueue(
                new AdmissionRequest.JoinSellerSkuQueue(hot.sellerId(), hot.skuId(), buyer, key));

        assertThat(replay.ticketId()).isEqualTo(first.ticketId());
        assertThat(replay.sequence()).isEqualTo(first.sequence());
    }

    @Test
    void joinPromotesAnExistingWaiterBeforeTakingTheFreeSlot() {
        HotSku hot = hotSku(100, 1);
        String activeBuyer = "hot-promote-a-" + UUID.randomUUID();
        AdmissionResponse.SellerSkuQueueTicket active = join(hot, activeBuyer);
        String waitingBuyer = "hot-promote-b-" + UUID.randomUUID();
        AdmissionResponse.SellerSkuQueueTicket waiting = join(hot, waitingBuyer);
        jdbc.update("UPDATE admission_ticket SET status = 'CHECKOUT_FAILED', checkout_slot_held = false WHERE ticket_id = ?",
                active.ticketId());

        AdmissionResponse.SellerSkuQueueTicket newcomer = join(hot, "hot-promote-c-" + UUID.randomUUID());

        assertThat(admission.findSellerSkuTicket(hot.sellerId(), hot.skuId(), waiting.ticketId()).status())
                .isEqualTo(TicketStatus.CHECKOUT_ACTIVE);
        assertThat(newcomer.status()).isEqualTo(TicketStatus.WAITING);
    }

    private HotSku hotSku(int stock, int maxActiveCheckouts) {
        UUID sellerId = sellers.createSeller().sellerId();
        CatalogResponse.Product product = products.createProduct(sellerId,
                new ProductRequest.CreateProduct("hot-sku-" + UUID.randomUUID(), null));
        String skuId = "hot-sku-" + UUID.randomUUID();
        products.registerSku(sellerId, product.productId(),
                new ProductRequest.RegisterSellerSku(skuId, 10_000, stock));
        admission.configureSellerSkuPolicy(
                new AdmissionRequest.ConfigureSellerSkuPolicy(sellerId, skuId, maxActiveCheckouts));
        admission.markHotSku(sellerId, skuId, true);
        return new HotSku(sellerId, skuId, admissionLimits.defaultTicketTtl());
    }

    private AdmissionResponse.SellerSkuQueueTicket join(HotSku hot, String buyerRef) {
        return admission.joinSellerSkuQueue(new AdmissionRequest.JoinSellerSkuQueue(
                hot.sellerId(), hot.skuId(), buyerRef, key()));
    }

    private long buyerCheckoutCount(String buyerRef) {
        return jdbc.queryForObject("SELECT count(*) FROM buyer_checkout WHERE buyer_ref = ?", Long.class, buyerRef);
    }

    private long orderCount(String buyerRef) {
        return jdbc.queryForObject("SELECT count(*) FROM purchase_order WHERE buyer_ref = ?", Long.class, buyerRef);
    }

    private long reservationCount(UUID sellerId, String skuId) {
        return jdbc.queryForObject("SELECT count(*) FROM inventory_reservation WHERE seller_id = ? AND sku_id = ?",
                Long.class, sellerId, skuId);
    }

    private long ticketCount(HotSku hot) {
        return jdbc.queryForObject("SELECT count(*) FROM admission_ticket WHERE seller_id = ? AND sku_id = ?",
                Long.class, hot.sellerId(), hot.skuId());
    }

    private static String key() {
        return "key-" + UUID.randomUUID();
    }

    private record HotSku(UUID sellerId, String skuId, Duration ticketTtl) { }
}
