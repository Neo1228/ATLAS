package com.atlas.application.repository;

import com.atlas.application.model.EventInboxClaim;
import com.atlas.application.model.EventInboxStatus;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Kafka 소비자의 중복 제거 inbox(V42 {@code event_inbox}). {@code (consumer, event_id)} 유일 제약이 근거다(ADR-0169).
 *
 * <p>청구는 한 문장이다. 행이 없으면 넣고, 있으면 {@code CLAIMED}이면서 임대가 끝난 경우에만 이어받는다. 이미 {@code DONE}이거나
 * 임대가 살아 있으면 0행이라 호출자가 상태를 읽어 {@link EventInboxClaim}을 정한다. 완료·반납은 청구한 소비자
 * ({@code claimed_by})일 때만 반영된다.
 */
@Repository
public class EventInboxRepository {
    private final JdbcTemplate jdbc;

    public EventInboxRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public EventInboxClaim claim(String consumer, String eventId, UUID claimedBy, Duration lease) {
        if (consumer == null || consumer.isBlank() || eventId == null || eventId.isBlank()
                || claimedBy == null || lease == null || lease.isZero() || lease.isNegative()) {
            throw new IllegalArgumentException("Invalid inbox claim arguments");
        }
        // INSERT ON CONFLICT DO UPDATE가 0행이고 곧바로 SELECT가 빈 결과인 경합(다른 소비자의 release DELETE)은
        // 완료로 오인하지 않는다. 짧게 재시도하고, 끝내 상태가 없으면 재시도 가능한 IN_FLIGHT로 돌려준다.
        for (int attempt = 0; attempt < 3; attempt++) {
            int changed = jdbc.update("""
                    INSERT INTO event_inbox (consumer, event_id, claimed_by)
                    VALUES (?, ?, ?)
                    ON CONFLICT (consumer, event_id) DO UPDATE
                    SET claimed_by = EXCLUDED.claimed_by, claimed_at = clock_timestamp(),
                        attempts = event_inbox.attempts + 1
                    WHERE event_inbox.status = 'CLAIMED'
                      AND event_inbox.claimed_at < clock_timestamp() - make_interval(secs => ?)
                    """, consumer, eventId, claimedBy, lease.toMillis() / 1000.0);
            if (changed == 1) return EventInboxClaim.CLAIMED;
            List<String> status = jdbc.queryForList(
                    "SELECT status FROM event_inbox WHERE consumer = ? AND event_id = ?",
                    String.class, consumer, eventId);
            if (!status.isEmpty()) {
                return EventInboxStatus.DONE.name().equals(status.getFirst())
                        ? EventInboxClaim.DUPLICATE : EventInboxClaim.IN_FLIGHT;
            }
        }
        return EventInboxClaim.IN_FLIGHT;
    }

    /** 외부 효과가 없는 소비자용. 청구와 완료를 한 문장으로 한다. 이미 있으면 false(중복)다. */
    public boolean recordDone(String consumer, String eventId, String outcome) {
        return jdbc.update("""
                INSERT INTO event_inbox (consumer, event_id, status, outcome, claimed_by, done_at)
                VALUES (?, ?, 'DONE', ?, ?, clock_timestamp())
                ON CONFLICT (consumer, event_id) DO NOTHING
                """, consumer, eventId, outcome, UUID.randomUUID()) == 1;
    }

    /** 효과가 끝났음을 기록한다. 임대를 잃어 다른 소비자가 이어받았다면 false다(효과는 이미 났다). */
    public boolean complete(String consumer, String eventId, UUID claimedBy, String outcome) {
        return jdbc.update("""
                UPDATE event_inbox SET status = 'DONE', outcome = ?, done_at = clock_timestamp()
                WHERE consumer = ? AND event_id = ? AND claimed_by = ? AND status = 'CLAIMED'
                """, outcome, consumer, eventId, claimedBy) == 1;
    }

    /** 효과가 실패했을 때 청구를 반납해 재시도가 바로 다시 청구하게 한다. */
    public void release(String consumer, String eventId, UUID claimedBy) {
        jdbc.update("DELETE FROM event_inbox WHERE consumer = ? AND event_id = ? AND claimed_by = ? AND status = 'CLAIMED'",
                consumer, eventId, claimedBy);
    }

    public long claimedCount() {
        return count("SELECT count(*) FROM event_inbox WHERE status = 'CLAIMED'");
    }

    public long doneCount() {
        return count("SELECT count(*) FROM event_inbox WHERE status = 'DONE'");
    }

    /** 임대가 끝났는데 아직 CLAIMED로 남은 행 수. 소비자 중단이나 처리 지연의 신호다. */
    public long expiredLeaseCount(Duration lease) {
        if (lease == null || lease.isZero() || lease.isNegative()) {
            throw new IllegalArgumentException("Invalid inbox lease");
        }
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM event_inbox
                WHERE status = 'CLAIMED'
                  AND claimed_at < clock_timestamp() - make_interval(secs => ?)
                """, Long.class, lease.toMillis() / 1000.0);
        return count == null ? 0L : count;
    }

    /** 현재 CLAIMED 행 중 가장 오래 기다린 청구의 나이(초). 없으면 0. */
    public double oldestClaimedAgeSeconds() {
        return ageSeconds("status = 'CLAIMED'", "claimed_at");
    }

    /** DONE 행 중 가장 오래된 처리 완료의 나이(초). 없으면 0. */
    public double oldestDoneAgeSeconds() {
        return ageSeconds("status = 'DONE'", "done_at");
    }

    private long count(String sql) {
        Long value = jdbc.queryForObject(sql, Long.class);
        return value == null ? 0L : value;
    }

    private double ageSeconds(String statusCondition, String timestampColumn) {
        Double seconds = jdbc.queryForObject("""
                SELECT COALESCE(GREATEST(0, EXTRACT(EPOCH FROM (clock_timestamp() - MIN(%s)))), 0)::float8
                FROM event_inbox WHERE %s
                """.formatted(timestampColumn, statusCondition), Double.class);
        return seconds == null ? 0.0 : seconds;
    }
}
