package com.atlas.ad.repository;

import com.atlas.ad.model.AdCloseState;
import com.atlas.ad.model.AdCloseState.Difference;
import com.atlas.ad.model.AdCloseState.Kind;
import com.atlas.ad.persistence.projection.AdCloseRows.Day;
import com.atlas.ad.persistence.projection.AdCloseRows.Fact;
import com.atlas.ad.persistence.projection.AdCloseRows.Observation;
import com.atlas.ad.persistence.projection.AdCloseRows.Pending;
import com.atlas.ad.persistence.projection.AdCloseRows.Totals;
import com.atlas.ad.persistence.projection.AdCloseRows.Work;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 마감 작업 한 건의 잠금, 진행 상태, 최초 근거와 후발 차이. */
@Repository
public class AdCloseRepository {
    private final JdbcTemplate jdbc;

    public AdCloseRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void limitWait() {
        jdbc.execute("SET LOCAL lock_timeout = '500ms'");
        jdbc.execute("SET LOCAL statement_timeout = '5s'");
    }

    /** 캠페인 구간은 끝 제외, 클릭의 귀속 창은 끝 포함. 긴 중단 뒤에도 최신일 이전의 빈 날짜를 찾는다. */
    public List<Day> discover(LocalDate start, LocalDate through, long windowMillis, int limit) {
        return jdbc.query("""
                WITH bounds AS (
                    SELECT ?::date AS lo, ?::date AS hi, ? * interval '1 millisecond' AS attribution
                ), spans AS (
                    SELECT campaign_id, (starts_at AT TIME ZONE 'UTC')::date AS first_day,
                           ((ends_at AT TIME ZONE 'UTC') + attribution - interval '1 microsecond')::date AS last_day
                    FROM ad_campaign CROSS JOIN bounds
                    WHERE starts_at < ((hi + 1)::timestamp AT TIME ZONE 'UTC')
                      AND ends_at + attribution > (lo::timestamp AT TIME ZONE 'UTC')
                    UNION ALL
                    SELECT r.campaign_id, (e.occurred_at AT TIME ZONE 'UTC')::date,
                           max(((e.occurred_at AT TIME ZONE 'UTC')
                               + CASE WHEN e.event_type = 'CLICK' THEN attribution ELSE interval '0' END)::date)
                    FROM ad_event e JOIN ad_bid_reservation r ON r.bid_id = e.bid_id CROSS JOIN bounds
                    WHERE (e.event_type = 'CONVERSION' OR (e.event_type = 'CLICK' AND r.status = 'CHARGED'))
                      AND e.occurred_at >= (lo::timestamp AT TIME ZONE 'UTC') - attribution
                      AND e.occurred_at < ((hi + 1)::timestamp AT TIME ZONE 'UTC')
                    GROUP BY r.campaign_id, (e.occurred_at AT TIME ZONE 'UTC')::date
                    UNION ALL
                    SELECT campaign_id, snapshot_date, snapshot_date FROM ad_conversion_daily_snapshot
                    CROSS JOIN bounds WHERE snapshot_date BETWEEN lo AND hi
                ), days AS (
                    SELECT DISTINCT campaign_id, greatest(lo, first_day) + n AS snapshot_date
                    FROM spans CROSS JOIN bounds CROSS JOIN LATERAL
                        generate_series(0, least(hi, last_day) - greatest(lo, first_day)) AS series(n)
                )
                SELECT campaign_id, snapshot_date FROM days d
                WHERE NOT EXISTS (SELECT 1 FROM ad_close_day p
                    WHERE p.campaign_id = d.campaign_id AND p.snapshot_date = d.snapshot_date)
                ORDER BY snapshot_date, campaign_id LIMIT ?
                """, (row, number) -> new Day(row.getObject(1, UUID.class), row.getObject(2, LocalDate.class)),
                start, through, windowMillis, limit);
    }

    public void register(List<Day> days, Instant now) {
        if (days.isEmpty()) return;
        jdbc.batchUpdate("""
                INSERT INTO ad_close_day(campaign_id, snapshot_date, state, first_due_at, next_attempt_at, last_reason)
                VALUES (?, ?, 'PENDING', (?::date + 1)::timestamp AT TIME ZONE 'UTC', ?, 'DISCOVERED')
                ON CONFLICT (campaign_id, snapshot_date) DO NOTHING
                """, days, 100, (statement, day) -> {
                    statement.setObject(1, day.campaignId());
                    statement.setObject(2, day.date());
                    statement.setObject(3, day.date());
                    statement.setTimestamp(4, Timestamp.from(now));
                });
    }

    public List<Work> due(LocalDate start, LocalDate through, Instant now, int limit, boolean audit) {
        String filter = audit
                ? "state = 'SEALED' AND next_audit_at <= ? ORDER BY next_audit_at, snapshot_date, campaign_id"
                : "state IN ('PENDING','WAITING') AND next_attempt_at <= ? ORDER BY snapshot_date, campaign_id";
        return jdbc.query("""
                SELECT campaign_id, snapshot_date, generation, attempts, state FROM ad_close_day
                WHERE snapshot_date BETWEEN ? AND ? AND
                """ + filter + " LIMIT ?", (row, number) -> new Work(
                new Day(row.getObject(1, UUID.class), row.getObject(2, LocalDate.class)),
                row.getLong(3), row.getInt(4), AdCloseState.valueOf(row.getString(5))),
                start, through, Timestamp.from(now), limit);
    }

    public Optional<Observation> claim(Work work, Instant now) {
        return jdbc.query("""
                SELECT clock_timestamp(), pg_current_snapshot()::text, pg_backend_pid()
                FROM ad_close_day WHERE campaign_id = ? AND snapshot_date = ? AND generation = ? AND state = ?
                  AND (state <> 'SEALED' OR next_audit_at <= ?)
                FOR UPDATE SKIP LOCKED
                """, (row, number) -> new Observation(row.getTimestamp(1).toInstant(), row.getString(2),
                row.getInt(3)), work.day().campaignId(), work.day().date(), work.generation(), work.state().name(),
                Timestamp.from(now)).stream().findFirst();
    }

    public Observation observe() {
        return jdbc.queryForObject("SELECT clock_timestamp(), pg_current_snapshot()::text, pg_backend_pid()",
                (row, number) -> new Observation(row.getTimestamp(1).toInstant(), row.getString(2), row.getInt(3)));
    }

    public boolean hasSnapshot(Day day) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM ad_conversion_daily_snapshot WHERE campaign_id = ? AND snapshot_date = ?)
                """, Boolean.class, day.campaignId(), day.date()));
    }

    public boolean matchesSeal(Day day, Totals totals, String digest, int count) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM ad_close_day d JOIN ad_conversion_daily_snapshot s
                    USING (campaign_id, snapshot_date)
                    WHERE d.campaign_id = ? AND d.snapshot_date = ? AND d.state = 'SEALED'
                      AND s.original_value_micros = ? AND s.adjustment_value_micros = ? AND s.net_value_micros = ?
                      AND s.conversion_count = ? AND d.input_digest = ? AND d.input_count = ?)
                """, Boolean.class, day.campaignId(), day.date(), totals.gross(), totals.adjustment(), totals.net(),
                totals.count(), digest, count));
    }

    public boolean hold(Work work, AdCloseState state, String reason, Instant retryAt) {
        return jdbc.update("""
                UPDATE ad_close_day SET state = ?, last_reason = ?, generation = generation + 1,
                    attempts = attempts + 1, next_attempt_at = ?
                WHERE campaign_id = ? AND snapshot_date = ? AND generation = ? AND state IN ('PENDING','WAITING')
                """, state.name(), reason, Timestamp.from(retryAt), work.day().campaignId(), work.day().date(),
                work.generation()) == 1;
    }

    public boolean resume(Day day, long generation, Instant now) {
        return jdbc.update("""
                UPDATE ad_close_day SET state = 'PENDING', generation = generation + 1, attempts = 0,
                    next_attempt_at = ?, resumed_at = ?, resume_reason = 'SOURCE_REVIEWED', last_reason = 'SOURCE_REVIEWED'
                WHERE campaign_id = ? AND snapshot_date = ? AND generation = ? AND state = 'REVIEW'
                """, Timestamp.from(now), Timestamp.from(now), day.campaignId(), day.date(), generation) == 1;
    }

    public void saveFacts(Day day, Map<Fact, Long> facts) {
        if (facts.isEmpty()) return;
        jdbc.batchUpdate("""
                INSERT INTO ad_close_fact(campaign_id, snapshot_date, event_id, kind, source_key, amount_micros)
                VALUES (?, ?, ?, ?, ?, ?)
                """, new ArrayList<>(facts.entrySet()), 200, (statement, entry) -> {
                    statement.setObject(1, day.campaignId());
                    statement.setObject(2, day.date());
                    statement.setString(3, entry.getKey().eventId());
                    statement.setString(4, entry.getKey().kind().name());
                    statement.setString(5, entry.getKey().sourceKey());
                    statement.setLong(6, entry.getValue());
                });
    }

    public void seal(Work work, Observation observation, int count, String digest, UUID runId, Instant now) {
        int updated = jdbc.update("""
                UPDATE ad_close_day SET state = 'SEALED', last_reason = 'MATCHED', generation = generation + 1,
                    observed_at = ?, input_snapshot = ?, input_count = ?, input_digest = ?, run_id = ?,
                    sealed_at = clock_timestamp(), next_audit_at = ?
                WHERE campaign_id = ? AND snapshot_date = ? AND generation = ? AND state IN ('PENDING','WAITING')
                """, Timestamp.from(observation.observedAt()), observation.snapshot(), count, digest, runId,
                Timestamp.from(now), work.day().campaignId(), work.day().date(), work.generation());
        if (updated != 1) throw new IllegalStateException("Ad close claim lost");
    }

    public Map<Fact, Long> facts(Day day) {
        Map<Fact, Long> facts = new HashMap<>();
        jdbc.query("""
                SELECT event_id, kind, source_key, amount_micros FROM ad_close_fact
                WHERE campaign_id = ? AND snapshot_date = ?
                """, row -> {
                    facts.put(new Fact(row.getString(1), Kind.valueOf(row.getString(2)), row.getString(3)),
                            row.getLong(4));
                }, day.campaignId(), day.date());
        return facts;
    }

    public boolean appendDifference(Day day, Fact fact, Difference difference, String version, Long previous,
            Long current, Instant now, UUID runId) {
        return jdbc.update("""
                INSERT INTO ad_close_difference(campaign_id, snapshot_date, event_id, kind, source_key,
                    difference_kind, source_version, previous_micros, current_micros, first_seen_at, run_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                """, day.campaignId(), day.date(), fact.eventId(), fact.kind().name(), fact.sourceKey(),
                difference.name(), version, previous, current, Timestamp.from(now), runId) == 1;
    }

    public void scheduleAudit(Day day, Instant next) {
        jdbc.update("""
                UPDATE ad_close_day SET next_audit_at = ?
                WHERE campaign_id = ? AND snapshot_date = ? AND state = 'SEALED'
                """, Timestamp.from(next), day.campaignId(), day.date());
    }

    public void requestAudit(List<String> conversionEventIds, Instant now) {
        List<Object> args = new ArrayList<>();
        args.add(Timestamp.from(now));
        args.addAll(conversionEventIds);
        String placeholders = String.join(",", Collections.nCopies(conversionEventIds.size(), "?"));
        jdbc.update("""
                UPDATE ad_close_day d SET next_audit_at = least(d.next_audit_at, ?)
                FROM ad_event e JOIN ad_bid_reservation r ON r.bid_id = e.bid_id
                WHERE e.event_id IN (%s) AND e.event_type = 'CONVERSION' AND d.state = 'SEALED'
                  AND d.campaign_id = r.campaign_id AND d.snapshot_date = (e.occurred_at AT TIME ZONE 'UTC')::date
                """.formatted(placeholders), args.toArray());
    }

    public List<Pending> pending(LocalDate start, LocalDate through) {
        return jdbc.query("""
                SELECT state, count(*), min(first_due_at) FROM ad_close_day
                WHERE state <> 'SEALED' AND snapshot_date BETWEEN ? AND ? GROUP BY state
                """, (row, number) -> new Pending(AdCloseState.valueOf(row.getString(1)), row.getLong(2),
                row.getTimestamp(3).toInstant()), start, through);
    }
}
