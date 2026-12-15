package com.atlas.ad.repository;

import com.atlas.ad.persistence.projection.AdProjections.AdStats;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AdStatsRepository {
    private final JdbcTemplate jdbc;

    public AdStatsRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<AdStats> stats(UUID campaignId, LocalDate from, LocalDate to) {
        return jdbc.query("""
                WITH conversion_adjustment AS (
                    SELECT bid_id, sum(delta_value_micros) AS delta_value_micros
                    FROM ad_conversion_adjustment GROUP BY bid_id
                )
                SELECT CAST(event.occurred_at AT TIME ZONE 'UTC' AS date) AS day,
                       count(ledger.entry_id) AS impressions,
                       count(*) FILTER (WHERE event.event_type = 'CLICK') AS clicks,
                       count(*) FILTER (WHERE event.event_type = 'CONVERSION'
                           AND COALESCE(event.value_micros, 0) + COALESCE(adjustment.delta_value_micros, 0) > 0)
                           AS conversions,
                       COALESCE(sum(ledger.amount_micros), 0) AS spend_micros,
                       COALESCE(sum(CASE WHEN event.event_type = 'CONVERSION'
                           THEN COALESCE(event.value_micros, 0) + COALESCE(adjustment.delta_value_micros, 0)
                           ELSE 0 END), 0) AS conversion_value_micros
                FROM ad_event event
                JOIN ad_bid_reservation reservation ON reservation.bid_id = event.bid_id
                LEFT JOIN ad_billing_ledger ledger
                  ON ledger.event_id = event.event_id AND ledger.entry_type = 'CHARGE'
                LEFT JOIN conversion_adjustment adjustment ON adjustment.bid_id = event.bid_id
                WHERE reservation.campaign_id = ?
                  AND event.occurred_at >= ? AND event.occurred_at < ?
                GROUP BY day ORDER BY day
                """, (row, number) -> new AdStats(campaignId.toString(),
                row.getDate("day").toLocalDate().toString(), row.getLong("impressions"),
                row.getLong("clicks"), row.getLong("conversions"), row.getLong("spend_micros"),
                row.getLong("conversion_value_micros")),
                campaignId, Timestamp.from(from.atStartOfDay(ZoneOffset.UTC).toInstant()),
                Timestamp.from(to.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()));
    }
}
