package com.atlas.ad.repository;

import com.atlas.ad.persistence.projection.AdCloseRows.Day;
import com.atlas.ad.persistence.projection.AdCloseRows.Totals;
import com.atlas.ad.persistence.projection.AdProjections.AdStats;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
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

    /** 명세와 독립적으로 재집계한다. 보정이 여러 건이어도 입찰별 원금은 한 번만 센다. */
    public Totals dailyTotals(Day day) {
        return jdbc.queryForObject("""
                SELECT COALESCE(sum(e.value_micros), 0)::bigint AS gross,
                       COALESCE(sum(a.delta), 0)::bigint AS adjustment,
                       count(*) FILTER (WHERE e.value_micros + COALESCE(a.delta, 0) > 0) AS conversion_count
                FROM ad_event e JOIN ad_bid_reservation r ON r.bid_id = e.bid_id
                LEFT JOIN LATERAL (
                    SELECT sum(delta_value_micros) AS delta FROM ad_conversion_adjustment WHERE bid_id = r.bid_id
                ) a ON true
                WHERE r.campaign_id = ? AND e.event_type = 'CONVERSION' AND e.occurred_at >= ? AND e.occurred_at < ?
                """, (row, number) -> new Totals(row.getLong(1), row.getLong(2),
                Math.addExact(row.getLong(1), row.getLong(2)), row.getLong(3)), day.campaignId(),
                Timestamp.from(day.date().atStartOfDay(ZoneOffset.UTC).toInstant()),
                Timestamp.from(day.date().plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()));
    }

    public boolean captureDailySnapshot(Day day, Instant observedAt, Totals verified) {
        return jdbc.update("""
                INSERT INTO ad_conversion_daily_snapshot(campaign_id, snapshot_date, original_value_micros,
                    adjustment_value_micros, net_value_micros, conversion_count, captured_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (campaign_id, snapshot_date) DO NOTHING
                """, day.campaignId(), day.date(), verified.gross(), verified.adjustment(), verified.net(),
                verified.count(), Timestamp.from(observedAt)) == 1;
    }

    public List<AdStats> stats(UUID campaignId, LocalDate from, LocalDate to) {
        return jdbc.query("""
                WITH conversion_adjustment AS (
                    SELECT bid_id, sum(delta_value_micros) AS delta_value_micros
                    FROM ad_conversion_adjustment GROUP BY bid_id
                ),
                live AS (
                    SELECT CAST(event.occurred_at AT TIME ZONE 'UTC' AS date) AS day,
                           count(ledger.entry_id) AS impressions,
                           count(*) FILTER (WHERE event.event_type = 'CLICK') AS clicks,
                           count(*) FILTER (WHERE event.event_type = 'CONVERSION'
                               AND COALESCE(event.value_micros, 0)
                                   + COALESCE(adjustment.delta_value_micros, 0) > 0)
                               AS conversions,
                           COALESCE(sum(ledger.amount_micros), 0) AS spend_micros,
                           COALESCE(sum(CASE WHEN event.event_type = 'CONVERSION'
                               THEN COALESCE(event.value_micros, 0)
                                   + COALESCE(adjustment.delta_value_micros, 0)
                               ELSE 0 END), 0) AS conversion_value_micros
                    FROM ad_event event
                    JOIN ad_bid_reservation reservation ON reservation.bid_id = event.bid_id
                    LEFT JOIN ad_billing_ledger ledger
                      ON ledger.event_id = event.event_id AND ledger.entry_type = 'CHARGE'
                    LEFT JOIN conversion_adjustment adjustment ON adjustment.bid_id = event.bid_id
                    WHERE reservation.campaign_id = ?
                      AND event.occurred_at >= ? AND event.occurred_at < ?
                    GROUP BY day
                ),
                snapshot AS (
                    SELECT snapshot_date AS day, conversion_count, net_value_micros, original_value_micros
                    FROM ad_conversion_daily_snapshot
                    WHERE campaign_id = ? AND snapshot_date >= ? AND snapshot_date <= ?
                )
                SELECT COALESCE(live.day, snapshot.day) AS day,
                       COALESCE(live.impressions, 0) AS impressions,
                       COALESCE(live.clicks, 0) AS clicks,
                       COALESCE(snapshot.conversion_count, live.conversions, 0) AS conversions,
                       COALESCE(live.spend_micros, 0) AS spend_micros,
                       COALESCE(snapshot.net_value_micros, live.conversion_value_micros, 0)
                           AS conversion_value_micros
                FROM live
                FULL OUTER JOIN snapshot ON snapshot.day = live.day
                WHERE live.day IS NOT NULL OR snapshot.original_value_micros > 0 OR snapshot.conversion_count > 0
                ORDER BY day
                """, (row, number) -> new AdStats(campaignId.toString(),
                row.getDate("day").toLocalDate().toString(), row.getLong("impressions"),
                row.getLong("clicks"), row.getLong("conversions"), row.getLong("spend_micros"),
                row.getLong("conversion_value_micros")),
                campaignId, Timestamp.from(from.atStartOfDay(ZoneOffset.UTC).toInstant()),
                Timestamp.from(to.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()),
                campaignId, Date.valueOf(from), Date.valueOf(to));
    }
}
