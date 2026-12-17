package com.atlas.admission;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.admission.dto.request.AdmissionRequest;
import com.atlas.admission.dto.response.AdmissionResponse;
import com.atlas.admission.exception.AdmissionException;
import com.atlas.admission.model.CheckoutSlotReleaseReason;
import com.atlas.admission.model.TicketStatus;
import com.atlas.admission.repository.QueueRepository;
import com.atlas.admission.service.AdmissionService;
import com.atlas.admission.service.CampaignService;
import com.atlas.application.service.AdmissionTombstoneScheduler;
import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.payment.PayPalIntegrationTestSupport;
import com.atlas.support.SharedPostgresContainer;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 대기열 ticket의 수명 규칙을 실제 PostgreSQL에서 확인한다.
 *
 * <ul>
 *   <li>한 구매자의 live ticket은 Seller-SKU당 1개다(ADR-0088). 규칙이 없으면 서로 다른 Idempotency-Key로 동시에
 *       join한 요청이 모두 ticket과 slot을 잡는다(EXP-092 H7).</li>
 *   <li>승격된 ticket의 checkout 창은 join 시점이 아니라 slot 획득 시점부터 Campaign ticket TTL만큼 열린다.
 *       join 시각 기준 만료를 유지하면 TTL 대부분을 대기한 구매자는 승격 직후 slot을 잃는다.</li>
 *   <li>종료된 ticket 정리는 주문 조회가 읽는 ticket을 지우지 않는다.</li>
 * </ul>
 */
@Testcontainers
@SpringBootTest
class AdmissionTicketLifecycleIntegrationTest extends PayPalIntegrationTestSupport {
    private static final int CONCURRENT_JOINS = 4;
    private static final Duration TICKET_TTL = Duration.ofMinutes(5);
    private static final Duration REMAINING_JOIN_TTL = Duration.ofSeconds(30);
    private static final Duration RETENTION = Duration.ofDays(30);

    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.admission.tombstone.purge-initial-delay", () -> "PT24H");
    }

    @Autowired private SellerService sellers;
    @Autowired private ProductService products;
    @Autowired private CampaignService campaigns;
    @Autowired private AdmissionService admission;
    @Autowired private QueueRepository queueRepository;
    @Autowired private AdmissionTombstoneScheduler purge;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    @Test
    void concurrentJoinsByOneBuyerCreateExactlyOneLiveTicket() throws Exception {
        Queue queue = openQueue("live", 20, null);
        ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_JOINS);
        List<String> outcomes = new ArrayList<>();
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < CONCURRENT_JOINS; i++) {
                results.add(pool.submit(() -> {
                    go.await();
                    try {
                        join(queue, "racer", "key-" + UUID.randomUUID());
                        return "ok";
                    } catch (AdmissionException rejected) {
                        return rejected.code().name();
                    }
                }));
            }
            go.countDown();
            for (Future<String> result : results) {
                outcomes.add(result.get(60, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(liveTickets(queue, "racer")).isEqualTo(1);
        assertThat(outcomes).containsOnly("ok", "LIVE_TICKET_LIMIT_REACHED");
        assertThat(outcomes.stream().filter("ok"::equals).count()).isEqualTo(1);
    }

    @Test
    void buyerCanJoinAgainOnceTheEarlierTicketIsNoLongerLive() {
        Queue queue = openQueue("rejoin", 20, null);
        AdmissionResponse.QueueTicket first = join(queue, "buyer", "first-key");
        admission.releaseCheckoutSlot(queue.campaignId(), first.ticketId(), CheckoutSlotReleaseReason.BUYER_CANCELLED);

        AdmissionResponse.QueueTicket second = join(queue, "buyer", "second-key");

        assertThat(second.ticketId()).isNotEqualTo(first.ticketId());
        assertThat(liveTickets(queue, "buyer")).isEqualTo(1);
    }

    @Test
    void promotedTicketAfterSlotReleaseGetsFullCheckoutWindowFromAcquisition() {
        Queue queue = openQueue("promotion", 1, TICKET_TTL);
        AdmissionResponse.QueueTicket holder = join(queue, "holder", "promotion-" + UUID.randomUUID());
        AdmissionResponse.QueueTicket waiter = join(queue, "waiter", "promotion-" + UUID.randomUUID());
        assertThat(holder.status()).isEqualTo(TicketStatus.CHECKOUT_ACTIVE);
        assertThat(waiter.status()).isEqualTo(TicketStatus.WAITING);
        // join 즉시 slot을 얻은 ticket의 창은 획득 시점부터 TTL이다. 승격 ticket도 같은 기준이어야 한다.
        AdmissionResponse.QueueTicket storedHolder = admission.find(queue.campaignId(), holder.ticketId());
        assertThat(Duration.between(acquiredAt(storedHolder), storedHolder.expiresAt())).isEqualTo(TICKET_TTL);
        Instant joinExpiry = simulateWaitedMostOfTicketTtl(waiter);

        admission.releaseCheckoutSlot(queue.campaignId(), holder.ticketId(), CheckoutSlotReleaseReason.BUYER_CANCELLED);

        assertThat(admission.find(queue.campaignId(), holder.ticketId()).status()).isEqualTo(TicketStatus.CHECKOUT_FAILED);
        AdmissionResponse.QueueTicket promoted = admission.find(queue.campaignId(), waiter.ticketId());
        assertThat(promoted.status()).isEqualTo(TicketStatus.CHECKOUT_ACTIVE);
        assertThat(promoted.checkoutSlotHeld()).isTrue();
        Instant acquiredAt = acquiredAt(promoted);
        assertThat(promoted.expiresAt()).isAfter(joinExpiry);
        assertThat(Duration.between(acquiredAt, promoted.expiresAt())).isEqualTo(TICKET_TTL);

        // join 시각 기준 만료는 지났지만 획득 후 TTL 이내인 시점의 만료 처리는 승격 ticket을 유지해야 한다.
        assertThat(expireAtWithoutCommit(queue, joinExpiry.plus(Duration.ofMinutes(1)))).isZero();
        assertThat(expireAtWithoutCommit(queue, acquiredAt.plus(TICKET_TTL).minusSeconds(1))).isZero();
        assertThat(expireAtWithoutCommit(queue, acquiredAt.plus(TICKET_TTL))).isEqualTo(1);
    }

    @Test
    void purgeDeletesOnlyOldTerminalTicketsThatNoOrderPointsTo() {
        // purge는 전역이라 앞선 테스트가 남긴 후보가 개수 단정을 흔들지 않게 한다.
        jdbc.update("DELETE FROM purchase_order");
        jdbc.update("DELETE FROM admission_ticket");
        Queue queue = closedQueue();
        UUID orphanExpired = insertTicket(queue, "EXPIRED", 40);
        UUID orphanFailed = insertTicket(queue, "CHECKOUT_FAILED", 40);
        UUID referencedByOrder = insertTicket(queue, "EXPIRED", 40);
        insertOrderFor(queue, referencedByOrder);
        UUID checkoutStarted = insertTicket(queue, "CHECKOUT_FAILED", 40);
        jdbc.update("UPDATE admission_ticket SET checkout_started_at = created_at WHERE ticket_id = ?", checkoutStarted);
        UUID recent = insertTicket(queue, "EXPIRED", 5);
        UUID submitted = insertTicket(queue, "CHECKOUT_SUBMITTED", 40);
        UUID waiting = insertLiveTicket(queue, 40);

        int deleted = purge.purge(Instant.now().minus(RETENTION), 100);

        // referencedByOrder는 checkout_started_at이 비어 있어도(이 열이 생기기 전 주문) 주문이 가리키면 남는다.
        assertThat(deleted).isEqualTo(2);
        assertThat(existing(orphanExpired, orphanFailed, referencedByOrder, checkoutStarted, recent, submitted, waiting))
                .containsExactlyInAnyOrder(referencedByOrder, checkoutStarted, recent, submitted, waiting);
    }

    private long liveTickets(Queue queue, String buyer) {
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM admission_ticket WHERE seller_id = ? AND sku_id = ? AND buyer_ref = ?
                  AND status IN ('WAITING', 'CHECKOUT_ACTIVE', 'CHECKOUT_STARTED')
                """, Long.class, queue.sellerId(), queue.skuId(), buyer);
        return count == null ? 0 : count;
    }

    private AdmissionResponse.QueueTicket join(Queue queue, String buyer, String idempotencyKey) {
        return admission.join(new AdmissionRequest.JoinQueue(queue.campaignId(), queue.skuId(), buyer, idempotencyKey));
    }

    private Queue openQueue(String label, int slots, Duration ticketTtl) {
        CatalogResponse.Seller seller = sellers.createSeller();
        CatalogResponse.Product product = products.createProduct(seller.sellerId(),
                new ProductRequest.CreateProduct("admission ticket " + label + " " + UUID.randomUUID(), "description"));
        String skuId = "admission-ticket-" + label + "-" + UUID.randomUUID();
        products.registerSku(seller.sellerId(), product.productId(), new ProductRequest.RegisterSellerSku(skuId, 100, 5));
        admission.configureSellerSkuPolicy(new AdmissionRequest.ConfigureSellerSkuPolicy(seller.sellerId(), skuId, slots));
        AdmissionResponse.Campaign campaign = campaigns.create(
                new AdmissionRequest.CreateCampaign(seller.sellerId(), skuId, ticketTtl));
        campaigns.open(campaign.campaignId());
        return new Queue(seller.sellerId(), skuId, campaign.campaignId());
    }

    /** policy도 open도 없는 Campaign. ticket 행을 직접 넣는 정리 시험용이다. */
    private Queue closedQueue() {
        CatalogResponse.Seller seller = sellers.createSeller();
        CatalogResponse.Product product = products.createProduct(seller.sellerId(),
                new ProductRequest.CreateProduct("tombstone purge " + UUID.randomUUID(), "description"));
        String skuId = "purge-" + UUID.randomUUID();
        products.registerSku(seller.sellerId(), product.productId(), new ProductRequest.RegisterSellerSku(skuId, 100, 5));
        AdmissionResponse.Campaign campaign = campaigns.create(
                new AdmissionRequest.CreateCampaign(seller.sellerId(), skuId, null));
        return new Queue(seller.sellerId(), skuId, campaign.campaignId());
    }

    /** TTL 대부분을 대기한 상태를 만들기 위해 join 시각과 join 기준 만료 시각을 과거로 옮긴다. */
    private Instant simulateWaitedMostOfTicketTtl(AdmissionResponse.QueueTicket waiter) {
        Instant now = Instant.now();
        Instant joinExpiry = now.plus(REMAINING_JOIN_TTL);
        assertThat(jdbc.update(
                "UPDATE admission_ticket SET created_at = ?, expires_at = ? WHERE ticket_id = ? AND status = 'WAITING'",
                Timestamp.from(joinExpiry.minus(TICKET_TTL)), Timestamp.from(joinExpiry), waiter.ticketId())).isEqualTo(1);
        return joinExpiry;
    }

    /** 지정 시각의 만료 처리 결과만 확인하고 rollback하여 이후 단계에 영향을 주지 않는다. */
    private int expireAtWithoutCommit(Queue queue, Instant at) {
        Integer changed = new TransactionTemplate(transactionManager).execute(status -> {
            status.setRollbackOnly();
            return queueRepository.expireDueTicketsForSellerSku(queue.sellerId(), queue.skuId(), at);
        });
        return Objects.requireNonNull(changed);
    }

    private Instant acquiredAt(AdmissionResponse.QueueTicket ticket) {
        Timestamp acquiredAt = jdbc.queryForObject(
                "SELECT checkout_slot_acquired_at FROM admission_ticket WHERE ticket_id = ?",
                Timestamp.class, ticket.ticketId());
        return Objects.requireNonNull(acquiredAt).toInstant();
    }

    private UUID insertTicket(Queue queue, String status, int ageDays) {
        UUID ticketId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO admission_ticket (ticket_id, campaign_id, seller_id, sku_id, buyer_ref, idempotency_key,
                    sequence, status, expires_at, created_at, checkout_slot_acquired_at, checkout_slot_held)
                VALUES (?, ?, ?, ?, ?, ?, (SELECT coalesce(max(sequence), 0) + 1 FROM admission_ticket),
                    ?, NULL, now() - make_interval(days => ?), NULL, false)
                """, ticketId, queue.campaignId(), queue.sellerId(), queue.skuId(), "t-" + ticketId, "key-" + ticketId,
                status, ageDays);
        return ticketId;
    }

    private UUID insertLiveTicket(Queue queue, int ageDays) {
        UUID ticketId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO admission_ticket (ticket_id, campaign_id, seller_id, sku_id, buyer_ref, idempotency_key,
                    sequence, status, expires_at, created_at, checkout_slot_acquired_at, checkout_slot_held)
                VALUES (?, ?, ?, ?, ?, ?, (SELECT coalesce(max(sequence), 0) + 1 FROM admission_ticket),
                    'WAITING', now() + interval '1 hour', now() - make_interval(days => ?), NULL, false)
                """, ticketId, queue.campaignId(), queue.sellerId(), queue.skuId(), "live-" + ticketId, "key-" + ticketId,
                ageDays);
        return ticketId;
    }

    private void insertOrderFor(Queue queue, UUID ticketId) {
        jdbc.update("""
                INSERT INTO purchase_order (order_id, seller_id, campaign_id, ticket_id, buyer_ref, state,
                    checkout_expires_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'order-buyer', 'EXPIRED', now(), now(), now())
                """, UUID.randomUUID(), queue.sellerId(), queue.campaignId(), ticketId);
    }

    private List<UUID> existing(UUID... ticketIds) {
        String placeholders = String.join(", ", Collections.nCopies(ticketIds.length, "?"));
        return jdbc.queryForList("SELECT ticket_id FROM admission_ticket WHERE ticket_id IN (" + placeholders + ")",
                UUID.class, (Object[]) ticketIds);
    }

    private record Queue(UUID sellerId, String skuId, UUID campaignId) {}
}
