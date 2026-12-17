package com.atlas.order.repository;

import com.atlas.order.persistence.projection.ClaimCompensationRow;
import com.atlas.order.persistence.projection.CompletedPaymentRefund;
import com.atlas.order.persistence.projection.PaymentRefundFactRow;
import com.atlas.order.persistence.projection.RefundHeader;
import com.atlas.order.persistence.projection.RefundPreparationCommand;
import com.atlas.order.persistence.projection.RefundRecord;
import com.atlas.order.model.OrderRefundStatus;
import com.atlas.order.model.OrderRefundPaymentStatus;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Repository;

@Repository
public class OrderRefundRepository {
    private final JdbcTemplate jdbc;

    public OrderRefundRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 한 주문 안의 환불 idempotency key 를 transaction 끝까지 직렬화한다.
     *
     * <p>key 의 유일 범위는 (order_id, idempotency_key) 다. 잠금 키에도 주문 id 를 넣어야
     * 다른 주문이 같은 key 를 쓸 때 서로 기다리지 않는다.
     */
    public void lockIdempotencyKey(UUID orderId, String idempotencyKey) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                (RowCallbackHandler) rs -> { }, "order-refund:" + orderId + ":" + idempotencyKey);
    }

    /**
     * 특정 접두사로 시작하는 환불 요청 수를 센다. 반품 환불의 재시도 회차를 정하는 데 쓴다.
     *
     * <p>반품 환불 키는 호출자가 고르지 못한다. 첫 시도는 {@code "return-<returnId>"},
     * 재시도는 {@code "return-<returnId>-r1"}, {@code "-r2"} 처럼 회차를 붙인다.
     *
     * <p>주의: 접두사 매칭이므로 반드시 회차 구분자까지 포함해 넘겨야 한다. 단순히
     * {@code "return-<returnId>"} 로 LIKE 하면 다른 접미사가 붙은 키까지 걸린다.
     *
     * <p>key 의 유일 범위가 주문이므로 서비스는 주문을 지정한 {@link #countByKeyPrefix(UUID, String)}
     * 를 쓴다. 이 전역 버전은 반품 id 가 들어간 접두사처럼 이미 전역에서 구분되는 값에만 쓴다.
     */
    public int countByKeyPrefix(String prefix) {
        String escaped = prefix
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM order_refund_request WHERE idempotency_key LIKE ? ESCAPE '\\'",
                Integer.class, escaped + "%");
        return count == null ? 0 : count;
    }

    /** 한 주문 안에서 특정 접두사로 시작하는 환불 요청 수를 센다. 접두사 규칙은 위와 같다. */
    public int countByKeyPrefix(UUID orderId, String prefix) {
        String escaped = prefix
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM order_refund_request WHERE order_id = ? AND idempotency_key LIKE ? ESCAPE '\\'",
                Integer.class, orderId, escaped + "%");
        return count == null ? 0 : count;
    }

    public Optional<RefundRecord> findLatestByKeyPrefix(UUID orderId, String prefix) {
        List<UUID> ids = jdbc.query("""
                SELECT refund_id FROM order_refund_request
                WHERE order_id = ? AND idempotency_key LIKE ? ESCAPE '\\'
                ORDER BY created_at DESC, refund_id DESC
                LIMIT 1
                """, (resultSet, rowNum) -> resultSet.getObject("refund_id", UUID.class),
                orderId, prefix.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
        return ids.stream().findFirst().flatMap(this::findByRefundId);
    }

    public Optional<RefundRecord> findByIdempotencyKey(UUID orderId, String idempotencyKey) {
        return findRecord("order_id = ? AND idempotency_key = ?", orderId, idempotencyKey);
    }

    public Optional<RefundRecord> findByRefundId(UUID refundId) {
        return findRecord("refund_id = ?", refundId);
    }

    /** payment 환불 작업 id에 연결된 주문 환불 id를 한 번에 찾는다. 연결이 없으면 결과에서 빠진다. */
    public Map<UUID, UUID> refundIdsByPaymentOperationIds(Collection<UUID> paymentOperationIds) {
        if (paymentOperationIds == null || paymentOperationIds.isEmpty()) return Map.of();
        String placeholders = String.join(",", Collections.nCopies(paymentOperationIds.size(), "?"));
        Map<UUID, UUID> refundIds = new HashMap<>();
        jdbc.query("""
                SELECT payment_refund_operation_id, refund_id
                FROM order_refund_request
                WHERE payment_refund_operation_id IN (%s)
                """.formatted(placeholders), resultSet -> {
            refundIds.put(resultSet.getObject("payment_refund_operation_id", UUID.class),
                    resultSet.getObject("refund_id", UUID.class));
        }, paymentOperationIds.toArray());
        return refundIds;
    }

    /** payment 환불 작업 id에 연결된 주문 환불 결제 상태와 금액을 한 번에 읽는다. */
    public List<PaymentRefundFactRow> findPaymentRefundFactsByOperationIds(Collection<UUID> paymentOperationIds) {
        if (paymentOperationIds == null || paymentOperationIds.isEmpty()) return List.of();
        String placeholders = String.join(",", Collections.nCopies(paymentOperationIds.size(), "?"));
        return jdbc.query("""
                SELECT payment_refund_operation_id, refund_id, amount_won, payment_refund_status
                FROM order_refund_request
                WHERE payment_refund_operation_id IN (%s)
                """.formatted(placeholders), (resultSet, rowNumber) -> new PaymentRefundFactRow(
                resultSet.getObject("payment_refund_operation_id", UUID.class),
                resultSet.getObject("refund_id", UUID.class),
                resultSet.getLong("amount_won"),
                resultSet.getString("payment_refund_status")), paymentOperationIds.toArray());
    }

    /** payment 환불이 완료된 주문 환불 행을 원장 대사용으로 읽는다. */
    public List<CompletedPaymentRefund> findCompletedPaymentRefunds() {
        return jdbc.query("""
                SELECT refund_id, seller_id, amount_won, payment_refund_operation_id
                FROM order_refund_request
                WHERE payment_refund_status = 'COMPLETED'
                """, (resultSet, rowNumber) -> new CompletedPaymentRefund(
                resultSet.getObject("refund_id", UUID.class),
                resultSet.getObject("seller_id", UUID.class),
                resultSet.getLong("amount_won"),
                resultSet.getObject("payment_refund_operation_id", UUID.class)));
    }

    public Optional<UUID> paymentOperationId(UUID refundId) {
        List<UUID> ids = jdbc.query("""
                SELECT payment_refund_operation_id FROM order_refund_request
                WHERE refund_id = ? AND payment_refund_operation_id IS NOT NULL
                """, (resultSet, rowNum) -> resultSet.getObject("payment_refund_operation_id", UUID.class), refundId);
        return ids.stream().findFirst();
    }

    /**
     * payment 계층에 넘길 환불 key 를 돌려준다. 직접 넣은 행처럼 컬럼이 비어 있으므로
     * 원래 idempotency key 를 쓴다(이미 그 key 로 payment 작업이 만들어졌다).
     */
    public String paymentIdempotencyKey(UUID refundId) {
        return jdbc.queryForObject("""
                SELECT COALESCE(payment_idempotency_key, idempotency_key)
                FROM order_refund_request
                WHERE refund_id = ?
                """, String.class, refundId);
    }

    private Optional<RefundRecord> findRecord(String condition, Object... args) {
        List<RefundHeader> rows = jdbc.query("""
                SELECT refund_id, order_id, seller_id, idempotency_key, amount_won, refund_status, created_at
                FROM order_refund_request
                WHERE
                """ + condition, (resultSet, rowNum) -> new RefundHeader(
                resultSet.getObject("refund_id", UUID.class), resultSet.getObject("order_id", UUID.class),
                resultSet.getObject("seller_id", UUID.class), resultSet.getString("idempotency_key"),
                resultSet.getLong("amount_won"), OrderRefundStatus.valueOf(resultSet.getString("refund_status")),
                resultSet.getTimestamp("created_at").toInstant()), args);
        if (rows.isEmpty()) return Optional.empty();
        RefundHeader row = rows.get(0);
        return Optional.of(new RefundRecord(row.refundId(), row.orderId(), row.sellerId(), row.idempotencyKey(),
                row.recordedAmountWon(), row.status(), row.createdAt(), findItems(row.refundId())));
    }

    public Map<UUID, Integer> refundedQuantitiesByOrder(UUID orderId) {
        return jdbc.query("""
                SELECT item.order_item_id, SUM(item.quantity) AS refunded_quantity
                FROM order_refund_request request
                JOIN order_refund_request_item item ON item.refund_id = request.refund_id
                WHERE request.order_id = ? AND request.payment_refund_status <> 'FAILED'
                GROUP BY item.order_item_id
                """, resultSet -> {
            Map<UUID, Integer> quantities = new HashMap<>();
            while (resultSet.next()) {
                quantities.put(resultSet.getObject("order_item_id", UUID.class),
                        Math.toIntExact(resultSet.getLong("refunded_quantity")));
            }
            return quantities;
        }, orderId);
    }
    public Map<UUID, Integer> preShipmentRefundedQuantitiesByOrder(UUID orderId) {
        return jdbc.query("""
                SELECT item.order_item_id, SUM(item.quantity) AS refunded_quantity
                FROM order_refund_request request
                JOIN order_refund_request_item item ON item.refund_id = request.refund_id
                WHERE request.order_id = ? AND request.payment_refund_status <> 'FAILED'
                  AND NOT EXISTS (
                    SELECT 1 FROM order_return_item returned
                    WHERE returned.refund_id = item.refund_id
                      AND returned.order_item_id = item.order_item_id
                  )
                GROUP BY item.order_item_id
                """, resultSet -> {
            Map<UUID, Integer> quantities = new HashMap<>();
            while (resultSet.next()) quantities.put(resultSet.getObject("order_item_id", UUID.class),
                    Math.toIntExact(resultSet.getLong("refunded_quantity")));
            return quantities;
        }, orderId);
    }

    public Map<UUID, Integer> completedRefundedQuantitiesByOrder(UUID orderId) {
        return jdbc.query("""
                SELECT item.order_item_id, SUM(item.quantity) AS refunded_quantity
                FROM order_refund_request request
                JOIN order_refund_request_item item ON item.refund_id = request.refund_id
                WHERE request.order_id = ? AND request.payment_refund_status IN ('NOT_APPLICABLE', 'COMPLETED')
                GROUP BY item.order_item_id
                """, resultSet -> {
            Map<UUID, Integer> quantities = new HashMap<>();
            while (resultSet.next()) quantities.put(resultSet.getObject("order_item_id", UUID.class),
                    Math.toIntExact(resultSet.getLong("refunded_quantity")));
            return quantities;
        }, orderId);
    }

    public OrderRefundPaymentStatus paymentStatus(UUID refundId) {
        return jdbc.queryForObject("""
                SELECT payment_refund_status FROM order_refund_request WHERE refund_id = ?
                """, (resultSet, rowNum) -> OrderRefundPaymentStatus.valueOf(
                resultSet.getString("payment_refund_status")), refundId);
    }

    /**
     * 운영자 환불을 {@code domain_audit_event}에 한 번 남긴다. 같은 환불의 재시도는 행을 더 만들지 않는다
     * (같은 key는 {@link #lockIdempotencyKey}로 직렬화된 같은 트랜잭션에서 부른다).
     *
     * <p>다른 운영자 행위는 원천 표의 INSERT trigger가 이 표를 채운다(V9). 환불 요청 행은 Seller 환불과
     * 같은 표라 trigger를 걸면 Seller 환불까지 운영자 행위로 기록되므로, 운영자 경로에서만 직접 쓴다.
     * payload에는 자유 텍스트와 idempotency key를 넣지 않는다(V9 규약).
     */
    public void recordOperatorRefundAudit(UUID refundId, UUID orderId, UUID sellerId, long amountWon, String actor,
            Instant occurredAt) {
        jdbc.update("""
                INSERT INTO domain_audit_event(occurred_at, source_table, source_id, event_type, aggregate_type,
                                               aggregate_id, actor, payload)
                SELECT ?, 'order_refund_request', ?, 'ORDER_REFUND_BY_OPERATOR', 'order', ?, ?,
                       jsonb_build_object('refund_id', ?::text, 'order_id', ?::text, 'seller_id', ?::text,
                                          'amount_won', ?::bigint)
                WHERE NOT EXISTS (
                    SELECT 1 FROM domain_audit_event
                    WHERE aggregate_type = 'order' AND aggregate_id = ?
                      AND source_table = 'order_refund_request' AND source_id = ?
                      AND event_type = 'ORDER_REFUND_BY_OPERATOR')
                """, Timestamp.from(occurredAt), refundId.toString(), orderId.toString(), actor,
                refundId.toString(), orderId.toString(), sellerId.toString(), amountWon,
                orderId.toString(), refundId.toString());
    }

    public void linkPaymentOperation(UUID refundId, UUID paymentOperationId) {
        int updated = jdbc.update("""
                UPDATE order_refund_request SET payment_refund_operation_id = ?
                WHERE refund_id = ?
                  AND (payment_refund_operation_id IS NULL OR payment_refund_operation_id = ?)
                """, paymentOperationId, refundId, paymentOperationId);
        if (updated != 1) throw new IllegalStateException("Refund request is linked to another payment operation");
    }

    public boolean updatePaymentStatus(UUID refundId, OrderRefundPaymentStatus status) {
        return jdbc.update("""
                UPDATE order_refund_request SET payment_refund_status = ?
                WHERE refund_id = ? AND payment_refund_status <> 'COMPLETED'
                """, status.name(), refundId) == 1;
    }

    public void updateRefundStatus(UUID refundId, OrderRefundStatus status) {
        int updated = jdbc.update("""
                UPDATE order_refund_request SET refund_status = ?
                WHERE refund_id = ?
                """, status.name(), refundId);
        if (updated != 1) throw new IllegalStateException("Refund request disappeared during status update");
    }

    public Optional<RefundRecord> findByPaymentOperationId(UUID paymentOperationId) {
        List<UUID> refundIds = jdbc.query("""
                SELECT refund_id FROM order_refund_request
                WHERE payment_refund_operation_id = ?
                FOR UPDATE
                """, (resultSet, rowNum) -> resultSet.getObject("refund_id", UUID.class), paymentOperationId);
        return refundIds.stream().findFirst().flatMap(this::findByRefundId);
    }
    public Optional<RefundRecord.Summary> findSummary(UUID orderId) {
        return jdbc.query("""
                SELECT seller_id, recorded_amount_won, refund_status, updated_at
                FROM order_refund_summary
                WHERE order_id = ?
                """, resultSet -> resultSet.next()
                ? Optional.of(new RefundRecord.Summary(orderId, resultSet.getObject("seller_id", UUID.class),
                        resultSet.getLong("recorded_amount_won"),
                        OrderRefundStatus.valueOf(resultSet.getString("refund_status")),
                        resultSet.getTimestamp("updated_at").toInstant()))
                : Optional.empty(), orderId);
    }

    public boolean isFullyRefunded(UUID orderId) {
        return findSummary(orderId).map(summary -> summary.status() == OrderRefundStatus.FULLY_RECORDED)
                .orElse(false);
    }

    public UUID insertRequest(UUID orderId, UUID sellerId, String idempotencyKey, String paymentIdempotencyKey,
                              long recordedAmountWon, OrderRefundStatus status, Instant createdAt) {
        return jdbc.queryForObject("""
                INSERT INTO order_refund_request
                (order_id, seller_id, idempotency_key, payment_idempotency_key, amount_won, refund_status,
                 payment_refund_status, created_at)
                VALUES (?, ?, ?, ?, ?, ?, 'PENDING', ?)
                RETURNING refund_id
                """, UUID.class, orderId, sellerId, idempotencyKey, paymentIdempotencyKey, recordedAmountWon,
                status.name(), Timestamp.from(createdAt));
    }

    public void insertRequestItem(UUID refundId, UUID orderItemId, int quantity) {
        insertRequestItem(refundId, orderItemId, quantity, null);
    }

    public void insertRequestItem(UUID refundId, UUID orderItemId, int quantity, UUID fulfillmentLocationId) {
        jdbc.update("""
                INSERT INTO order_refund_request_item
                    (refund_id, order_item_id, quantity, fulfillment_location_id)
                VALUES (?, ?, ?, ?)
                """, refundId, orderItemId, quantity, fulfillmentLocationId);
    }

    /** 완료로 기록된 환불 요청의 합계를 다시 계산해 절대값으로 저장한다. 같은 상태 재적용에도 합계가 늘지 않는다. */
    public void refreshSummary(UUID orderId, UUID sellerId, OrderRefundStatus status, Instant updatedAt) {
        Long recordedAmountWon = jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount_won), 0)
                FROM order_refund_request
                WHERE order_id = ? AND payment_refund_status IN ('NOT_APPLICABLE', 'COMPLETED')
                """, Long.class, orderId);
        jdbc.update("""
                INSERT INTO order_refund_summary (order_id, seller_id, recorded_amount_won, refund_status, updated_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (order_id) DO UPDATE SET
                recorded_amount_won = EXCLUDED.recorded_amount_won,
                refund_status = EXCLUDED.refund_status,
                updated_at = EXCLUDED.updated_at
                """, orderId, sellerId, recordedAmountWon == null ? 0L : recordedAmountWon, status.name(),
                Timestamp.from(updatedAt));
    }

    /**
     * 재고 claim 이 거절돼 보상 환불을 기다리는 checkout 과 그 환불의 결제 상태를 오래된 순으로 읽는다.
     *
     * <p>환불 key 는 {@code claim-rejected:<checkoutId>} 로 시작하지만, 키 접두사만으로 환불을 찾으면
     * {@code LIKE} 패턴이 checkout 마다 달라 index 를 쓰지 못하고 checkout 한 건마다 {@code order_refund_request}
     * 전체를 읽는다. 환불은 그 checkout 의 주문에 걸리므로 {@code purchase_order(checkout_id, seller_id)} 로 주문을
     * 먼저 좁히고 {@code order_refund_request_order_id_idx} 로 찾는다(EXP-178: 환불 약 66,000건에서 1,113 ms → 0.35 ms).
     */
    public List<ClaimCompensationRow> findPendingClaimCompensations(int limit) {
        return jdbc.query("""
                SELECT checkout.checkout_id, checkout.updated_at,
                       COALESCE((SELECT refund.payment_refund_status
                                 FROM purchase_order purchase
                                 JOIN order_refund_request refund
                                   ON refund.order_id = purchase.order_id
                                  AND refund.idempotency_key LIKE 'claim-rejected:' || checkout.checkout_id || '%'
                                 WHERE purchase.checkout_id = checkout.checkout_id
                                 ORDER BY refund.created_at DESC, refund.refund_id DESC
                                 LIMIT 1), 'NOT_STARTED') AS refund_status
                FROM buyer_checkout checkout
                WHERE checkout.state = 'INVENTORY_CLAIM_PENDING'
                ORDER BY checkout.updated_at, checkout.checkout_id
                LIMIT ?
                """, (resultSet, rowNum) -> new ClaimCompensationRow(
                resultSet.getObject("checkout_id", UUID.class),
                resultSet.getTimestamp("updated_at").toInstant(),
                resultSet.getString("refund_status")), limit);
    }

    public long countClaimRejectedByPaymentStatus(String paymentStatus) {
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM order_refund_request
                WHERE idempotency_key LIKE 'claim-rejected:%' AND payment_refund_status = ?
                """, Long.class, paymentStatus);
        return count == null ? 0 : count;
    }

    public Instant oldestClaimRejectedPendingAt() {
        return jdbc.queryForObject("""
                SELECT min(created_at) FROM order_refund_request
                WHERE idempotency_key LIKE 'claim-rejected:%'
                  AND payment_refund_status IN ('PENDING', 'UNKNOWN')
                """, Instant.class);
    }

    /**
     * 진행 중 분쟁(주인 주문 또는 checkout, 보류 원화) 중 이 판매자의 주문에 걸린 것의 원화 합(ADR-0115·0116). 여러
     * 판매자 checkout 의 분쟁은 담긴 판매자 모두에게 센다. 분쟁마다 주문 기본 키나 {@code (checkout_id, seller_id)} 유일
     * 인덱스 한 번을 찾고, 왕복은 분쟁 수와 무관하게 한 번이다.
     */
    public long heldWonOwnedBySeller(UUID sellerId, UUID[] orderIds, UUID[] checkoutIds, long[] amountsWon) {
        if (orderIds.length != checkoutIds.length || orderIds.length != amountsWon.length) {
            throw new IllegalArgumentException("Held dispute columns must have the same length");
        }
        Long[] amounts = Arrays.stream(amountsWon).boxed().toArray(Long[]::new);
        Long held = jdbc.query(connection -> {
            PreparedStatement statement = connection.prepareStatement("""
                    SELECT COALESCE(SUM(held.amount_won), 0)::bigint
                    FROM unnest(?::uuid[], ?::uuid[], ?::bigint[]) AS held(order_id, checkout_id, amount_won)
                    WHERE EXISTS (SELECT 1 FROM purchase_order o
                                  WHERE o.order_id = held.order_id AND o.seller_id = ?)
                       OR EXISTS (SELECT 1 FROM purchase_order o
                                  WHERE o.checkout_id = held.checkout_id AND o.seller_id = ?)
                    """);
            statement.setArray(1, connection.createArrayOf("uuid", orderIds));
            statement.setArray(2, connection.createArrayOf("uuid", checkoutIds));
            statement.setArray(3, connection.createArrayOf("bigint", amounts));
            statement.setObject(4, sellerId);
            statement.setObject(5, sellerId);
            return statement;
        }, resultSet -> resultSet.next() ? resultSet.getLong(1) : 0L);
        return held == null ? 0 : held;
    }

    /** 해당 주문에서 이미 예약·완료된 location별 취소 수량. FAILED 요청은 재시도를 위해 제외한다. */
    public Map<UUID, Map<UUID, Integer>> reservedLocationQuantities(UUID orderId) {
        return jdbc.query("""
                SELECT item.order_item_id, item.fulfillment_location_id, SUM(item.quantity) AS quantity
                FROM order_refund_request request
                JOIN order_refund_request_item item ON item.refund_id = request.refund_id
                WHERE request.order_id = ?
                  AND request.payment_refund_status <> 'FAILED'
                  AND item.fulfillment_location_id IS NOT NULL
                GROUP BY item.order_item_id, item.fulfillment_location_id
                """, resultSet -> {
            Map<UUID, Map<UUID, Integer>> quantities = new HashMap<>();
            while (resultSet.next()) {
                quantities.computeIfAbsent(resultSet.getObject("order_item_id", UUID.class),
                                ignored -> new HashMap<>())
                        .put(resultSet.getObject("fulfillment_location_id", UUID.class),
                                Math.toIntExact(resultSet.getLong("quantity")));
            }
            return quantities;
        }, orderId);
    }

    public List<RefundRecord.ItemLocation> findLocationsByRefundId(UUID refundId) {
        return jdbc.query("""
                SELECT order_item_id, quantity, fulfillment_location_id
                FROM order_refund_request_item
                WHERE refund_id = ? AND fulfillment_location_id IS NOT NULL
                ORDER BY order_item_id
                """, resultSet -> {
            List<RefundRecord.ItemLocation> items = new ArrayList<>();
            while (resultSet.next()) {
                items.add(new RefundRecord.ItemLocation(resultSet.getObject("order_item_id", UUID.class),
                        resultSet.getInt("quantity"),
                        resultSet.getObject("fulfillment_location_id", UUID.class)));
            }
            return List.copyOf(items);
        }, refundId);
    }

    public void insertPreparation(UUID refundId, Instant now) {
        jdbc.update("""
                INSERT INTO refund_payment_preparation(
                    refund_id, status, next_attempt_at, created_at, updated_at)
                VALUES (?, 'PENDING', ?, ?, ?)
                ON CONFLICT (refund_id) DO NOTHING
                """, refundId, Timestamp.from(now), Timestamp.from(now), Timestamp.from(now));
    }

    public Optional<RefundPreparationCommand> findPreparationCommand(UUID refundId) {
        return jdbc.query("""
                SELECT request.refund_id, request.order_id, order_row.checkout_id, request.seller_id,
                    request.amount_won, request.payment_idempotency_key
                FROM order_refund_request request
                JOIN purchase_order order_row ON order_row.order_id = request.order_id
                WHERE request.refund_id = ?
                """, (resultSet, rowNum) -> new RefundPreparationCommand(
                resultSet.getObject("refund_id", UUID.class),
                resultSet.getObject("order_id", UUID.class),
                resultSet.getObject("checkout_id", UUID.class),
                resultSet.getObject("seller_id", UUID.class),
                resultSet.getLong("amount_won"),
                resultSet.getString("payment_idempotency_key")), refundId).stream().findFirst();
    }

    public List<UUID> duePreparationIds(Instant now, int limit) {
        return jdbc.query("""
                SELECT refund_id FROM refund_payment_preparation
                WHERE status = 'PENDING' AND next_attempt_at <= ?
                  AND (lease_until IS NULL OR lease_until < ?)
                ORDER BY next_attempt_at, refund_id
                LIMIT ?
                """, (resultSet, rowNum) -> resultSet.getObject("refund_id", UUID.class),
                Timestamp.from(now), Timestamp.from(now), limit);
    }

    public boolean claimPreparation(UUID refundId, UUID leaseToken, Instant now, Instant leaseUntil) {
        return jdbc.update("""
                UPDATE refund_payment_preparation
                SET lease_token = ?, lease_until = ?, attempts = attempts + 1, updated_at = ?
                WHERE refund_id = ? AND status = 'PENDING' AND next_attempt_at <= ?
                  AND (lease_until IS NULL OR lease_until < ?)
                """, leaseToken, Timestamp.from(leaseUntil), Timestamp.from(now), refundId, Timestamp.from(now),
                Timestamp.from(now)) == 1;
    }

    public boolean markPreparationDone(UUID refundId, UUID leaseToken, Instant now) {
        return jdbc.update("""
                UPDATE refund_payment_preparation
                SET status = 'DONE', lease_token = NULL, lease_until = NULL,
                    last_error_code = NULL, updated_at = ?
                WHERE refund_id = ? AND status = 'PENDING' AND lease_token = ?
                """, Timestamp.from(now), refundId, leaseToken) == 1;
    }

    /** 호출자가 동기 경로에서 준비를 끝냈을 때 lease 없이 준비 행을 DONE 으로 만든다. 이미 끝난 행은 건드리지 않는다. */
    public void completePreparation(UUID refundId, Instant now) {
        jdbc.update("""
                UPDATE refund_payment_preparation
                SET status = 'DONE', lease_token = NULL, lease_until = NULL,
                    last_error_code = NULL, updated_at = ?
                WHERE refund_id = ? AND status = 'PENDING'
                """, Timestamp.from(now), refundId);
    }

    public String failPreparation(UUID refundId, UUID leaseToken, String errorCode, Instant nextAttemptAt,
            Instant now, int maxAttempts) {
        return jdbc.queryForObject("""
                UPDATE refund_payment_preparation
                SET status = CASE WHEN attempts >= ? THEN 'FAILED' ELSE 'PENDING' END,
                    lease_token = NULL, lease_until = NULL, next_attempt_at = ?,
                    last_error_code = ?, updated_at = ?
                WHERE refund_id = ? AND status = 'PENDING' AND lease_token = ?
                RETURNING status
                """, String.class, maxAttempts, Timestamp.from(nextAttemptAt), errorCode, Timestamp.from(now),
                refundId, leaseToken);
    }

    public int preparationAttempts(UUID refundId) {
        Integer attempts = jdbc.queryForObject("""
                SELECT attempts FROM refund_payment_preparation WHERE refund_id = ?
                """, Integer.class, refundId);
        return attempts == null ? 1 : Math.max(1, attempts);
    }

    public Optional<String> preparationStatus(UUID refundId) {
        return jdbc.query("""
                SELECT status FROM refund_payment_preparation WHERE refund_id = ?
                """, (resultSet, rowNum) -> resultSet.getString("status"), refundId).stream().findFirst();
    }

    public long pendingPreparationCount() {
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM refund_payment_preparation WHERE status = 'PENDING'
                """, Long.class);
        return count == null ? 0 : count;
    }

    public double oldestPreparationAgeSeconds() {
        Double seconds = jdbc.queryForObject("""
                SELECT COALESCE(EXTRACT(EPOCH FROM (clock_timestamp() - MIN(created_at))), 0)::float8
                FROM refund_payment_preparation WHERE status = 'PENDING'
                """, Double.class);
        return seconds == null ? 0 : Math.max(0, seconds);
    }

    private List<RefundRecord.Item> findItems(UUID refundId) {
        return jdbc.query("""
                SELECT order_item_id, quantity
                FROM order_refund_request_item
                WHERE refund_id = ?
                ORDER BY order_item_id
                """, resultSet -> {
            List<RefundRecord.Item> items = new ArrayList<>();
            while (resultSet.next()) {
                items.add(new RefundRecord.Item(resultSet.getObject("order_item_id", UUID.class),
                        resultSet.getInt("quantity")));
            }
            return List.copyOf(items);
        }, refundId);
    }
}
