package com.atlas.order.repository;

import com.atlas.order.persistence.projection.OrderAttributionProjection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class OrderAttributionRepository {
    private final JdbcTemplate jdbc;

    public OrderAttributionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** PAID 주문 항목 중 attribution token이 일치하는 것을 주문·항목 순서로 돌려준다. */
    public List<OrderAttributionProjection> findPaidByTokens(Collection<String> attributionTokens) {
        if (attributionTokens == null || attributionTokens.isEmpty()) return List.of();
        List<String> tokens = attributionTokens.stream().filter(token -> token != null && !token.isBlank())
                .distinct().toList();
        if (tokens.isEmpty()) return List.of();
        String placeholders = String.join(",", Collections.nCopies(tokens.size(), "?"));
        List<Object> args = new ArrayList<>(tokens);
        String sql = """
                SELECT o.order_id, i.order_item_id, i.seller_id, i.product_id, i.sku_id,
                       (i.quantity::bigint * i.unit_price_won - i.coupon_discount_won) AS line_total_won,
                       i.attribution_token
                FROM order_item i
                JOIN purchase_order o ON o.order_id = i.order_id
                WHERE o.state = 'PAID' AND i.attribution_token IN (%s)
                ORDER BY o.updated_at, o.order_id, i.order_item_id
                """.formatted(placeholders);
        return jdbc.query(sql, (row, number) -> new OrderAttributionProjection(
                row.getObject("order_id", UUID.class), row.getObject("order_item_id", UUID.class),
                row.getObject("seller_id", UUID.class), row.getObject("product_id", UUID.class),
                row.getString("sku_id"), row.getLong("line_total_won"), row.getString("attribution_token")),
                args.toArray());
    }
}
