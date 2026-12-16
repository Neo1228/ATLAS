package com.atlas.ad.repository;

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

    /**
     * UTC 날짜 하루의 캠페인별 전환 스냅숏을 멱등 저장한다.
     * 이미 캡처한 (campaign_id, snapshot_date)는 ON CONFLICT DO NOTHING으로 건드리지 않는다.
     */
    public int captureDailySnapshot(LocalDate day, Instant capturedAt) {
        return jdbc.update("""
                INSERT INTO ad_conversion_daily_snapshot(campaign_id, snapshot_date, original_value_micros,
                    adjustment_value_micros, net_value_micros, conversion_count, captured_at)
                SELECT daily.campaign_id, ?, daily.original_value_micros, daily.adjustment_value_micros,
                       daily.original_value_micros + daily.adjustment_value_micros,
                       daily.conversion_count, ?
                FROM (
                    SELECT reservation.campaign_id,
                           COALESCE(sum(COALESCE(event.value_micros, 0)), 0)::bigint AS original_value_micros,
                           COALESCE(sum(COALESCE(adjustment.delta_value_micros, 0)), 0)::bigint
                               AS adjustment_value_micros,
                           count(*) FILTER (WHERE COALESCE(event.value_micros, 0)
                               + COALESCE(adjustment.delta_value_micros, 0) > 0) AS conversion_count
                    FROM ad_event event
                    JOIN ad_bid_reservation reservation ON reservation.bid_id = event.bid_id
                    LEFT JOIN (
                        SELECT bid_id, sum(delta_value_micros) AS delta_value_micros
                        FROM ad_conversion_adjustment GROUP BY bid_id
                    ) adjustment ON adjustment.bid_id = event.bid_id
                    WHERE event.event_type = 'CONVERSION'
                      AND event.occurred_at >= ? AND event.occurred_at < ?
                    GROUP BY reservation.campaign_id
                ) daily
                ON CONFLICT (campaign_id, snapshot_date) DO NOTHING
                """, Date.valueOf(day), Timestamp.from(capturedAt),
                Timestamp.from(day.atStartOfDay(ZoneOffset.UTC).toInstant()),
                Timestamp.from(day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()));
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
                    SELECT snapshot_date AS day, conversion_count, net_value_micros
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
