package com.atlas.order.repository;

import com.atlas.order.persistence.projection.OrderAttributionProjection;
import com.atlas.order.persistence.projection.OrderAttributionRefundRow;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class OrderAttributionRepository {
    private static final int TOKEN_CHUNK_SIZE = 200;
    private final JdbcTemplate jdbc;

    public OrderAttributionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** PAID 주문 항목 중 attribution token이 일치하는 것을 일정 크기로 나눠 조회한다. */
    public List<OrderAttributionProjection> findPaidByTokens(Collection<String> attributionTokens) {
        if (attributionTokens == null || attributionTokens.isEmpty()) return List.of();
        List<String> tokens = attributionTokens.stream().filter(token -> token != null && !token.isBlank())
                .distinct().toList();
        if (tokens.isEmpty()) return List.of();
        List<OrderAttributionProjection> rows = new ArrayList<>();
        for (int start = 0; start < tokens.size(); start += TOKEN_CHUNK_SIZE) {
            List<String> chunk = tokens.subList(start, Math.min(tokens.size(), start + TOKEN_CHUNK_SIZE));
            String placeholders = String.join(",", Collections.nCopies(chunk.size(), "?"));
            String sql = """
                    SELECT o.order_id, i.order_item_id, i.seller_id, i.product_id, i.sku_id,
                           (CAST(i.quantity AS bigint) * i.unit_price_won - i.coupon_discount_won) AS line_total_won,
                           i.attribution_token, o.updated_at AS paid_at
                    FROM order_item i
                    JOIN purchase_order o ON o.order_id = i.order_id
                    WHERE o.state = 'PAID' AND i.attribution_token IN (%s)
                    ORDER BY o.updated_at, o.order_id, i.order_item_id
                    """.formatted(placeholders);
            rows.addAll(jdbc.query(sql, (row, number) -> map(row), chunk.toArray()));
        }
        rows.sort(Comparator.comparing(OrderAttributionProjection::paidAt)
                .thenComparing(OrderAttributionProjection::orderId)
                .thenComparing(OrderAttributionProjection::orderItemId));
        return rows;
    }

    public List<OrderAttributionProjection> findPaidByOrderId(UUID orderId) {
        return jdbc.query("""
                SELECT o.order_id, i.order_item_id, i.seller_id, i.product_id, i.sku_id,
                       (CAST(i.quantity AS bigint) * i.unit_price_won - i.coupon_discount_won) AS line_total_won,
                       i.attribution_token, o.updated_at AS paid_at
                FROM order_item i
                JOIN purchase_order o ON o.order_id = i.order_id
                WHERE o.state = 'PAID' AND o.order_id = ?
                ORDER BY i.order_item_id
                """, (row, number) -> map(row), orderId);
    }

    /** 환불 요청 항목을 생성 순서로 읽는다. 이전 환불 수량 계산을 위해 FAILED가 아닌 요청을 모두 포함한다. */
    public List<OrderAttributionRefundRow> findRefundRows(UUID orderId) {
        return jdbc.query("""
                SELECT request.refund_id, request.created_at, request.payment_refund_status, item.order_item_id,
                       item.quantity, oi.quantity AS ordered_quantity, oi.unit_price_won, oi.coupon_discount_won
                FROM order_refund_request request
                JOIN order_refund_request_item item ON item.refund_id = request.refund_id
                JOIN order_item oi ON oi.order_item_id = item.order_item_id
                WHERE request.order_id = ? AND request.payment_refund_status <> 'FAILED'
                ORDER BY request.created_at, request.refund_id, item.order_item_id
                """, (row, number) -> new OrderAttributionRefundRow(
                row.getObject("refund_id", UUID.class), row.getObject("order_item_id", UUID.class),
                row.getInt("quantity"), row.getInt("ordered_quantity"), row.getLong("unit_price_won"),
                row.getLong("coupon_discount_won"), row.getString("payment_refund_status"),
                row.getTimestamp("created_at").toInstant()), orderId);
    }

    private static OrderAttributionProjection map(ResultSet row) throws SQLException {
        Timestamp paidAt = row.getTimestamp("paid_at");
        return new OrderAttributionProjection(row.getObject("order_id", UUID.class),
                row.getObject("order_item_id", UUID.class), row.getObject("seller_id", UUID.class),
                row.getObject("product_id", UUID.class), row.getString("sku_id"),
                row.getLong("line_total_won"), row.getString("attribution_token"),
                paidAt == null ? null : paidAt.toInstant());
    }
}
