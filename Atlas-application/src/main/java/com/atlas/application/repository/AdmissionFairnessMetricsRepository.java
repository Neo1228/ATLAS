package com.atlas.application.repository;

import com.atlas.application.persistence.projection.AdmissionFairnessSnapshot;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AdmissionFairnessMetricsRepository {
    private static final String QUERY = """
            WITH per_buyer AS (
                SELECT seller_id, sku_id, buyer_ref, count(*) AS grants
                FROM admission_ticket
                WHERE campaign_id IS NULL
                  AND checkout_slot_acquired_at >= now() - interval '10 minutes'
                GROUP BY seller_id, sku_id, buyer_ref
            ),
            per_sku AS (
                SELECT seller_id, sku_id,
                       power(sum(grants), 2)::numeric / (count(*) * sum(power(grants, 2))) AS jain,
                       count(*) FILTER (WHERE grants >= 2)::numeric / count(*) AS repeat_share
                FROM per_buyer
                GROUP BY seller_id, sku_id
            ),
            expired AS (
                SELECT count(*) FILTER (WHERE status = 'EXPIRED' AND checkout_slot_acquired_at IS NULL)::numeric
                       / nullif(count(*), 0) AS ratio
                FROM admission_ticket
                WHERE campaign_id IS NULL AND created_at >= now() - interval '10 minutes'
            )
            SELECT coalesce(min(jain), 1.0) AS worst_jain,
                   coalesce(max(repeat_share), 0.0) AS max_repeat_share,
                   coalesce((SELECT ratio FROM expired), 0.0) AS waiter_expired_ratio
            FROM per_sku
            """;

    private final JdbcTemplate jdbc;

    public AdmissionFairnessMetricsRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public AdmissionFairnessSnapshot snapshot() {
        return jdbc.queryForObject(QUERY, (result, rowNumber) -> new AdmissionFairnessSnapshot(
                result.getDouble("worst_jain"), result.getDouble("max_repeat_share"),
                result.getDouble("waiter_expired_ratio")));
    }
}
